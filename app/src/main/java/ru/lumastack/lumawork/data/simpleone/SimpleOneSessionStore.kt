package ru.lumastack.lumawork.data.simpleone

import android.content.Context
import androidx.core.content.edit
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import ru.lumastack.lumawork.data.session.EncryptedValueStore
import ru.lumastack.lumawork.domain.simpleone.ActiveRequestsStatusFilter

@Serializable
data class StoredSimpleOneSession(
    val ownerUserId: String,
    val authKey: String,
    val username: String,
    val simpleOneUserId: String? = null,
    val generation: String = "",
)

interface SimpleOneSessionStore {
    fun read(ownerUserId: String): StoredSimpleOneSession?
    fun save(session: StoredSimpleOneSession)
    fun clear(ownerUserId: String)
    fun readUsername(ownerUserId: String): String
    fun saveUsername(ownerUserId: String, username: String)
    fun readStatusFilter(ownerUserId: String): ActiveRequestsStatusFilter = ActiveRequestsStatusFilter.All
    fun saveStatusFilter(ownerUserId: String, filter: ActiveRequestsStatusFilter) {}
}

class EncryptedSimpleOneSessionStore(
    context: Context,
    private val json: Json,
    private val onSessionChanged: () -> Unit = {},
) : SimpleOneSessionStore {
    private val encryptedStore = EncryptedValueStore(
        context = context,
        preferencesName = SECURE_PREFERENCES,
        valueKey = SESSION_KEY,
        keyAlias = KEY_ALIAS,
    )
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    override fun read(ownerUserId: String): StoredSimpleOneSession? = encryptedStore.read()?.let { raw ->
        runCatching { json.decodeFromString<StoredSimpleOneSession>(raw) }
            .getOrNull()
            ?.takeIf { it.ownerUserId == ownerUserId && it.authKey.isNotBlank() }
    }

    override fun save(session: StoredSimpleOneSession) {
        encryptedStore.save(json.encodeToString(session))
        saveUsername(session.ownerUserId, session.username)
        onSessionChanged()
    }

    override fun clear(ownerUserId: String) {
        if (read(ownerUserId) != null) { encryptedStore.clear(); onSessionChanged() }
    }

    fun forget(ownerUserId: String) {
        clear(ownerUserId)
        preferences.edit {
            remove(usernameKey(ownerUserId))
            remove("status_filter_${ownerUserId.sha256()}")
        }
    }

    override fun readUsername(ownerUserId: String): String =
        preferences.getString(usernameKey(ownerUserId), "").orEmpty()

    override fun saveUsername(ownerUserId: String, username: String) {
        preferences.edit { putString(usernameKey(ownerUserId), username.trim()) }
    }

    override fun readStatusFilter(ownerUserId: String): ActiveRequestsStatusFilter {
        val saved = preferences.getString("status_filter_${ownerUserId.sha256()}", null)
        return ActiveRequestsStatusFilter.entries.firstOrNull { it.name == saved } ?: ActiveRequestsStatusFilter.All
    }

    override fun saveStatusFilter(ownerUserId: String, filter: ActiveRequestsStatusFilter) {
        preferences.edit { putString("status_filter_${ownerUserId.sha256()}", filter.name) }
    }

    private fun usernameKey(ownerUserId: String): String = "username_${ownerUserId.sha256()}"

    private fun String.sha256(): String = MessageDigest.getInstance("SHA-256")
        .digest(toByteArray())
        .joinToString("") { "%02x".format(it) }

    companion object {
        private const val SECURE_PREFERENCES = "LumaWork.secure.simpleone"
        private const val PREFERENCES = "LumaWork.simpleone"
        private const val SESSION_KEY = "auth"
        private const val KEY_ALIAS = "LumaWork.SimpleOneSession"
    }
}
