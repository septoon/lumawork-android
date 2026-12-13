package ru.lumastack.lumawork.data.auth

import ru.lumastack.lumawork.data.gsm.GsmProfile
import ru.lumastack.lumawork.data.session.RememberedEmailStore
import ru.lumastack.lumawork.data.session.SessionStore
import ru.lumastack.lumawork.domain.model.AppSession
import ru.lumastack.lumawork.domain.model.AppUser
import ru.lumastack.lumawork.domain.model.UserProfile
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AuthRepository(
    private val api: AuthApi,
    private val sessionStore: SessionStore,
    private val emailStore: RememberedEmailStore,
    private val forgetSimpleOneAccount: (String) -> Unit = {},
    private val clearSimpleOneSession: (String) -> Unit = {},
) {
    private val mutableSession = MutableStateFlow(sessionStore.read())
    val sessionChanges = mutableSession.asStateFlow()
    val session: AppSession? get() = mutableSession.value
    private val userUpdateMutex = Mutex()
    private val sessionLock = Any()
    private var sessionGeneration = 0L

    val rememberedEmail: String
        get() = session?.user?.email ?: emailStore.read()

    suspend fun requestCode(rawEmail: String): String {
        val email = normalizeEmail(rawEmail)
        api.requestCode(email)
        emailStore.save(email)
        return email
    }

    suspend fun verifyCode(rawEmail: String, rawCode: String): AppSession {
        val email = normalizeEmail(rawEmail)
        val code = rawCode.trim()
        val generation = synchronized(sessionLock) { ++sessionGeneration }
        val verified = api.verifyCode(email, code)
        currentCoroutineContext().ensureActive()
        synchronized(sessionLock) {
            if (sessionGeneration != generation) throw CancellationException("App session changed")
            saveSession(verified)
        }
        return verified
    }

    suspend fun restoreSession(): RestoreResult = userUpdateMutex.withLock {
        val cached = session ?: return@withLock RestoreResult.SignedOut
        try {
            val freshUser = api.currentUser(cached.token)
            if (session?.token != cached.token) return@withLock RestoreResult.SignedOut
            val freshSession = cached.copy(user = freshUser)
            saveSession(freshSession)
            RestoreResult.Active(freshSession)
        } catch (error: CancellationException) {
            throw error
        } catch (_: AuthFailure.AccessRevoked) {
            if (session?.token != cached.token) return@withLock RestoreResult.SignedOut
            clearSession()
            RestoreResult.AccessRevoked
        } catch (error: AuthFailure.Http) {
            if (session?.token != cached.token) return@withLock RestoreResult.SignedOut
            if (error.status == 401 || error.status == 403) {
                clearSession()
                RestoreResult.SignedOut
            } else {
                RestoreResult.Offline(cached)
            }
        } catch (_: Exception) {
            if (session?.token == cached.token) RestoreResult.Offline(cached) else RestoreResult.SignedOut
        }
    }

    suspend fun updateProfile(profile: UserProfile, routeMileage: RouteMileageUpdate = RouteMileageUpdate()) = updateUser {
        api.updateProfile(it, routeMileage.applyTo(profile))
    }
    suspend fun syncRouteAddresses(simpleOneAuth: String? = null) = updateUser { api.syncRouteAddresses(it, simpleOneAuth) }
    /** Runs only from the explicit Save of an imported GSM draft. */
    suspend fun fillProfileFromGsm(profile: GsmProfile, owner: String) = updateUser { token ->
        val current = api.currentUser(token)
        check(current.id == owner && session?.user?.id == owner && session?.token == token) {
            "Аккаунт изменился. Откройте ГСМ профиль заново."
        }
        val existing = current.profile ?: UserProfile()
        val filled = profile.fillingUserProfile(existing)
        if (filled == existing) current else api.updateProfile(token, RouteMileageUpdate().applyTo(filled))
    }

    suspend fun uploadAvatar(bytes: ByteArray) = updateUser { api.uploadAvatar(it, bytes) }
    suspend fun deleteAvatar() = updateUser { api.deleteAvatar(it) }

    private suspend fun updateUser(action: suspend (String) -> AppUser): AppSession = userUpdateMutex.withLock {
        val cached = session ?: throw AuthFailure.Http(401, "Войдите в аккаунт заново.")
        val user = try {
            action(cached.token)
        } catch (error: AuthFailure) {
            if (session?.token == cached.token &&
                (error is AuthFailure.AccessRevoked || error is AuthFailure.Http && error.status in listOf(401, 403))) clearSession()
            throw error
        }
        // A late response must never restore a session after logout or a different sign-in.
        if (session?.token != cached.token || user.id != cached.user.id) throw AuthFailure.Http(401, "Сессия изменилась. Войдите заново.")
        cached.copy(user = user).also(::saveSession)
    }

    suspend fun deleteAccount(confirmationEmail: String): Unit = userUpdateMutex.withLock {
        val cached = session ?: throw AuthFailure.Http(401, "Войдите в аккаунт заново.")
        val email = normalizeEmail(confirmationEmail)
        if (email.isEmpty() || email != normalizeEmail(cached.user.email)) {
            throw AuthFailure.Http(400, "Почта подтверждения не совпадает с почтой аккаунта.")
        }
        // Once confirmed, keep the server response and local sign-out together across UI disposal.
        withContext(NonCancellable) {
            api.deleteAccount(cached.token, email)
            forgetSimpleOneAccount(cached.user.id)
            val current = session
            if (current == null || current.user.id == cached.user.id) {
                emailStore.save("")
                clearSession()
            }
        }
    }

    suspend fun logout() {
        val token = session?.token
        clearSession()
        if (token != null) runCatching { api.logout(token) }
    }

    fun clearSession() = synchronized(sessionLock) {
        sessionGeneration++
        val previousOwner = session?.user?.id
        mutableSession.value = null
        previousOwner?.let(clearSimpleOneSession)
        sessionStore.clear()
    }

    private fun saveSession(value: AppSession) {
        session?.user?.id?.takeIf { it != value.user.id }?.let(clearSimpleOneSession)
        sessionStore.save(value)
        emailStore.save(value.user.email)
        mutableSession.value = value
    }
}

data class RouteMileageUpdate(
    val roundTripKm: String? = null,
    val homeToWarehouseKm: String? = null,
    val warehouseToHomeKm: String? = null,
    val estimateNonWorkingMileage: Boolean? = null,
) {
    internal fun applyTo(profile: UserProfile): UserProfile = profile.copy(
        routeWarehouseHomeRoundTripKm = roundTripKm,
        routeHomeToWarehouseKm = homeToWarehouseKm,
        routeWarehouseToHomeKm = warehouseToHomeKm,
        routeEstimateNonWorkingMileage = estimateNonWorkingMileage,
    )
}

sealed interface RestoreResult {
    data class Active(val session: AppSession) : RestoreResult
    data class Offline(val session: AppSession) : RestoreResult
    data object SignedOut : RestoreResult
    data object AccessRevoked : RestoreResult
}

fun normalizeEmail(value: String): String = value.trim().lowercase()

