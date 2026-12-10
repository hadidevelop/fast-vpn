package com.fastvpn.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class Status { DISCONNECTED, STARTING, CONNECTING, CONNECTED, RECONNECTING, DISCONNECTING }

data class UiState(
    val status: Status = Status.DISCONNECTED,
    val mode: ConnectionMode = ConnectionMode.FIREFOX,
    val pingMs: Long = -1,
    val server: String = "",
    val serverCode: String = "",
    val connectedSince: Long = 0,
    val upSpeed: Long = 0,
    val downSpeed: Long = 0,
    val upTotal: Long = 0,
    val downTotal: Long = 0,
    // The tunnel is down but the VPN keeps the internet blocked.
    val blocked: Boolean = false,
    val errorRes: Int = 0,
    val errorDetail: String = "",
    // Bumped when the way out may have changed while connected (another
    // network, another location): Home asks for the exit address again.
    val exitEpoch: Int = 0,
    // The mode that last failed to connect and on which network
    // (NetOperator.key): Home offers the next method to try.
    val failedMode: ConnectionMode? = null,
    val failedNet: String = "",
    // Every mode that failed on failedNet since the last connection.
    val failedModes: Set<ConnectionMode> = emptySet(),
)

object VpnState {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    val isActive: Boolean
        get() = _state.value.status != Status.DISCONNECTED

    fun start(mode: ConnectionMode) = _state.update {
        UiState(status = Status.STARTING, mode = mode, failedNet = it.failedNet, failedModes = it.failedModes)
    }

    fun set(status: Status, blocked: Boolean = false) =
        _state.update { it.copy(status = status, blocked = blocked, errorRes = 0, errorDetail = "") }

    fun clearError() = _state.update { it.copy(errorRes = 0, errorDetail = "") }

    fun connected(server: String, code: String, since: Long) = _state.update {
        it.copy(
            status = Status.CONNECTED, server = server, serverCode = code, connectedSince = since, blocked = false, errorRes = 0, errorDetail = "",
            failedMode = null, failedModes = emptySet(),
        )
    }

    fun stats(ping: Long, down: Long, up: Long, downTotal: Long, upTotal: Long) = _state.update {
        it.copy(pingMs = ping, downSpeed = down, upSpeed = up, downTotal = downTotal, upTotal = upTotal)
    }

    fun exitChanged() = _state.update { it.copy(exitEpoch = it.exitEpoch + 1) }

    fun disconnected(errorRes: Int = 0, detail: String = "") =
        _state.update {
            UiState(
                status = Status.DISCONNECTED, mode = it.mode, errorRes = errorRes, errorDetail = detail,
                failedMode = it.failedMode.takeIf { errorRes != 0 }, failedNet = it.failedNet, failedModes = it.failedModes,
            )
        }

    // A session of mode failed to connect on network.
    fun failedOn(mode: ConnectionMode, network: String) = _state.update {
        val before = if (it.failedNet == network) it.failedModes else emptySet()
        it.copy(failedMode = mode, failedNet = network, failedModes = before + mode)
    }

    // ACTION_RESTART (another server, config or setting while connected):
    // Connecting at once, in the new mode, until the new session is up.
    fun restarting(mode: ConnectionMode) = _state.update {
        it.copy(status = Status.CONNECTING, mode = mode, server = "", serverCode = "", blocked = false, errorRes = 0, errorDetail = "")
    }

    // Moving to another location without a restart (Firefox mode): Home
    // shows Connecting until switchDone, at most SWITCH_MAX_MS.
    @Volatile
    private var switchSince = 0L

    fun switching() {
        switchSince = android.os.SystemClock.elapsedRealtime()
        _state.update { it.copy(status = Status.CONNECTING, server = "", serverCode = "") }
    }

    fun switchDone() {
        switchSince = 0L
    }

    fun isSwitching(): Boolean {
        val t = switchSince
        if (t == 0L) return false
        if (android.os.SystemClock.elapsedRealtime() - t > SWITCH_MAX_MS) {
            switchSince = 0L
            return false
        }
        return true
    }

    fun holdConnecting() = _state.update { it.copy(status = Status.CONNECTING) }

    private const val SWITCH_MAX_MS = 25_000L
}
