package com.hark.vpn

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class Status { DISCONNECTED, FETCHING, TESTING, CONNECTING, CONNECTED, DISCONNECTING }

data class UiState(
    val status: Status = Status.DISCONNECTED,
    val pingMs: Long = -1,
    val server: String = "",
    /** VlessServer.key of the server in use ("" when none). */
    val serverKey: String = "",
    /** SystemClock.elapsedRealtime() when this VPN session first connected, 0 when not connected. */
    val connectedSince: Long = 0,
    /** Bytes per second, from the core's outbound traffic counters (-1 = stats not available). */
    val upSpeed: Long = -1,
    val downSpeed: Long = -1,
    /** Bytes in this session. */
    val upTotal: Long = 0,
    val downTotal: Long = 0,
    /** String resource id of the last error, 0 when none. */
    val errorRes: Int = 0,
    /** Extra detail for the error (e.g. Arman core's own message), "" when none. */
    val errorDetail: String = "",
    /** Engine of the current/last session. */
    val mode: ConnectionMode = ConnectionMode.VLESS,
)

/** Shared between the service and the activity (same process). */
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

/** One row of the server picker. ping: >0 ms, -1 failed, 0 not tested yet, -2 testing now. */
data class ServerItem(val server: VlessServer, val ping: Long = 0)

/** Server list + last measured delays, shared by the service (connect flow) and the picker sheet. */
object ServerList {
    const val PING_UNTESTED = 0L
    const val PING_FAILED = -1L
    const val PING_TESTING = -2L

    private val _items = MutableStateFlow<List<ServerItem>>(emptyList())
    val items: StateFlow<List<ServerItem>> = _items

    /** Replaces the list, keeping already known pings of servers that are still present. */
    fun setServers(servers: List<VlessServer>) = _items.update { old ->
        val known = old.associate { it.server.key to it.ping }
        servers.map { ServerItem(it, known[it.key]?.takeIf { p -> p != PING_TESTING } ?: PING_UNTESTED) }
    }

    fun setPing(key: String, ping: Long) = _items.update { list ->
        list.map { if (it.server.key == key) it.copy(ping = ping) else it }
    }

    val isTesting: Boolean get() = _items.value.any { it.ping == PING_TESTING }
}
