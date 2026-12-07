package ru.lumastack.lumawork.ui.network

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import ru.lumastack.lumawork.data.network.ActiveNetworkRoute
import ru.lumastack.lumawork.data.network.EthernetTethering
import ru.lumastack.lumawork.data.network.LatencyRequestBudget
import ru.lumastack.lumawork.data.network.LatencyTarget
import ru.lumastack.lumawork.data.network.LatencyWindowMillis
import ru.lumastack.lumawork.data.network.NetworkLatencyHistory
import ru.lumastack.lumawork.data.network.NetworkMonitor
import ru.lumastack.lumawork.data.network.NetworkSnapshot
import ru.lumastack.lumawork.data.network.NetworkSpeedTest
import ru.lumastack.lumawork.data.network.SpeedFailure
import ru.lumastack.lumawork.data.network.SpeedPhase
import ru.lumastack.lumawork.data.network.SpeedProgress
import ru.lumastack.lumawork.data.network.SpeedTestException

internal data class NetworkUiState(
    val snapshot: NetworkSnapshot = NetworkSnapshot(),
    val checking: Boolean = false,
)

internal class NetworkViewModel(application: Application) : AndroidViewModel(application) {
    private val tethering = EthernetTethering(application)
    private val monitor = NetworkMonitor(application, tethering)
    private val refreshes = Channel<Unit>(Channel.CONFLATED)
    private val mutableState = MutableStateFlow(NetworkUiState())
    val state = mutableState.asStateFlow()
    private val speedTest = NetworkSpeedTest(application.getSystemService(ConnectivityManager::class.java))
    private val probeBudget = LatencyRequestBudget()
    private val latencyHistory = NetworkLatencyHistory(application.getSystemService(ConnectivityManager::class.java), speedTest, probeBudget)
    private val mutableSpeed = MutableStateFlow(SpeedProgress())
    val speed = mutableSpeed.asStateFlow()
    private var speedJob: Job? = null

    fun latencyReadings(target: LatencyTarget, endpoint: HttpUrl, token: String) = latencyHistory.readings(target, endpoint, token)

    suspend fun observe() {
        try {
            monitor.observe(refreshes.receiveAsFlow()).collect {
                mutableState.value = NetworkUiState(snapshot = it)
            }
        } finally {
            // Returning to the route starts a fresh system subscription and a fresh snapshot.
            mutableState.value = NetworkUiState()
            cancelSpeed()
        }
    }

    fun checkConnection() {
        mutableState.update { it.copy(checking = true) }
        refreshes.trySend(Unit)
    }

    fun startSpeed(endpoint: HttpUrl, token: String, route: ActiveNetworkRoute) {
        if (speedJob?.isActive == true || token.isBlank()) return
        probeBudget.pauseUntil(SystemClock.elapsedRealtime() + LatencyWindowMillis)
        mutableSpeed.value = SpeedProgress(phase = SpeedPhase.Latency, transport = route.transport)
        speedJob = viewModelScope.launch {
            try {
                val measured = speedTest.measure(route, endpoint, token) { progress ->
                    mutableSpeed.update { current ->
                        if (isActive && current.phase != null &&
                            (progress.liveMbps == null || progress.phase == current.phase)) {
                            progress.copy(transport = route.transport)
                        } else current
                    }
                }
                mutableSpeed.value = measured.copy(transport = route.transport)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: SpeedTestException) {
                mutableSpeed.update { current ->
                    if (failure.reason == SpeedFailure.RouteChanged) SpeedProgress(failure = failure.reason)
                    else current.copy(phase = null, liveMbps = null, failure = failure.reason)
                }
            } catch (error: Exception) {
                Log.w("NetworkSpeedTest", "phase=${mutableSpeed.value.phase} unexpected=${error.javaClass.name}")
                mutableSpeed.update { it.copy(phase = null, liveMbps = null, failure = SpeedFailure.NoConnection) }
            } finally {
                probeBudget.pauseUntil(SystemClock.elapsedRealtime() + LatencyWindowMillis)
            }
        }
    }

    fun cancelSpeed() {
        val job = speedJob ?: return
        if (!job.isActive) return
        job.cancel()
        mutableSpeed.update { it.copy(phase = null, liveMbps = null, cancelled = true) }
    }

    fun openSettings(context: Context) = tethering.openSettings(context)
}
