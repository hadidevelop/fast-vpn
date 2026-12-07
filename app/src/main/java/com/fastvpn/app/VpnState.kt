package com.fastvpn.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class Status { DISCONNECTED, FETCHING, TESTING, CONNECTING, CONNECTED, DISCONNECTING }

data class UiState(
    val status: Status = Status.DISCONNECTED,
    val pingMs: Long = -1,
    val server: String = "",
    val serverKey: String = "",
    val connectedSince: Long = 0,
    val upSpeed: Long = -1,
    val downSpeed: Long = -1,
    val upTotal: Long = 0,
    val downTotal: Long = 0,
    val errorRes: Int = 0,
    val errorDetail: String = "",
    val mode: ConnectionMode = ConnectionMode.VLESS,
)

object VpnState {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    fun set(status: Status) = _state.update { it.copy(status = status, errorRes = 0, errorDetail = "") }

    fun start(mode: ConnectionMode) = _state.update { UiState(status = Status.FETCHING, mode = mode) }

    fun clearError() = _state.update { it.copy(errorRes = 0, errorDetail = "") }

    fun connected(server: String, key: String, ping: Long, since: Long) =
        _state.update {
            it.copy(
                status = Status.CONNECTED, pingMs = ping, server = server, serverKey = key,
                connectedSince = since, errorRes = 0, errorDetail = "",
            )
        }

    fun ping(ping: Long) = _state.update { it.copy(pingMs = ping) }

    fun traffic(upSpeed: Long, downSpeed: Long, upTotal: Long, downTotal: Long) =
        _state.update { it.copy(upSpeed = upSpeed, downSpeed = downSpeed, upTotal = upTotal, downTotal = downTotal) }

    fun disconnected(errorRes: Int = 0, detail: String = "") =
        _state.update { UiState(status = Status.DISCONNECTED, errorRes = errorRes, errorDetail = detail, mode = it.mode) }
}

data class ServerItem(val server: VlessServer, val ping: Long = 0)

object ServerList {
    const val PING_UNTESTED = 0L
    const val PING_FAILED = -1L
    const val PING_TESTING = -2L

    private val _items = MutableStateFlow<List<ServerItem>>(emptyList())
    val items: StateFlow<List<ServerItem>> = _items

    fun setServers(servers: List<VlessServer>) = _items.update { old ->
        val known = old.associate { it.server.key to it.ping }
        servers.map { ServerItem(it, known[it.key]?.takeIf { p -> p != PING_TESTING } ?: PING_UNTESTED) }
    }

    fun setPing(key: String, ping: Long) = _items.update { list ->
        list.map { if (it.server.key == key) it.copy(ping = ping) else it }
    }

    val isTesting: Boolean get() = _items.value.any { it.ping == PING_TESTING }
}
