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
)

object VpnState {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    val isActive: Boolean
        get() = _state.value.status != Status.DISCONNECTED

    fun start(mode: ConnectionMode) = _state.update { UiState(status = Status.STARTING, mode = mode) }

    fun set(status: Status, blocked: Boolean = false) =
        _state.update { it.copy(status = status, blocked = blocked, errorRes = 0, errorDetail = "") }

    fun clearError() = _state.update { it.copy(errorRes = 0, errorDetail = "") }

    fun connected(server: String, code: String, since: Long) = _state.update {
        it.copy(status = Status.CONNECTED, server = server, serverCode = code, connectedSince = since, blocked = false, errorRes = 0, errorDetail = "")
    }

    fun stats(ping: Long, down: Long, up: Long, downTotal: Long, upTotal: Long) = _state.update {
        it.copy(pingMs = ping, downSpeed = down, upSpeed = up, downTotal = downTotal, upTotal = upTotal)
    }

    fun exitChanged() = _state.update { it.copy(exitEpoch = it.exitEpoch + 1) }

    fun disconnected(errorRes: Int = 0, detail: String = "") =
        _state.update { UiState(status = Status.DISCONNECTED, mode = it.mode, errorRes = errorRes, errorDetail = detail) }
}
