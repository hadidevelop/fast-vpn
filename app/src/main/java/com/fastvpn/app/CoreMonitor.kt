package com.fastvpn.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// The core's status (GET /api/mobile/status), asked in one place for
// everyone. The VPN service used to ask every second and the screen every
// two seconds, each on its own; now each says how often it needs it (want)
// and one loop asks at the shortest of those, while anyone needs it at all.
object CoreMonitor {
    // One answer. failed: the core could not be asked this time (status
    // then keeps the last good one).
    data class Sample(val seq: Long, val status: CoreStatus?, val failed: Boolean)

    private val _samples = MutableStateFlow(Sample(0, null, false))
    val samples: StateFlow<Sample> = _samples

    // The last good status, for the screen.
    private val _status = MutableStateFlow<CoreStatus?>(null)
    val status: StateFlow<CoreStatus?> = _status

    private val wants = HashMap<String, Long>()
    private val changed = MutableStateFlow(0)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null

    // holder needs a fresh status every intervalMs (or more often).
    fun want(holder: String, intervalMs: Long) {
        synchronized(wants) {
            if (wants[holder] == intervalMs && loop?.isActive == true) return
            wants[holder] = intervalMs
            if (loop?.isActive != true) loop = scope.launch { run() }
        }
        changed.update { it + 1 }
    }

    fun drop(holder: String) {
        synchronized(wants) { if (wants.remove(holder) == null) return }
        changed.update { it + 1 }
    }

    private fun interval(): Long? = synchronized(wants) { wants.values.minOrNull() }

    // A status the app learned another way (it changed sharing itself).
    fun put(status: CoreStatus) {
        _status.value = status
    }

    // Waits for an answer newer than seq.
    suspend fun next(seq: Long): Sample = _samples.first { it.seq > seq }

    private suspend fun run() {
        while (true) {
            val every = interval() ?: synchronized(wants) {
                // Nobody needs it: the loop ends (under the lock, so a want
                // that comes now starts a new one).
                if (wants.isEmpty()) {
                    loop = null
                    return
                }
                null
            } ?: continue
            val st = try {
                EngineCore.mobileStatus()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (st != null && st != _status.value) _status.value = st
            _samples.update { Sample(it.seq + 1, st ?: _status.value, st == null) }
            // A holder that came with a shorter interval is not kept waiting
            // for the longer one.
            val mark = changed.value
            withTimeoutOrNull(every) {
                changed.first { it != mark && (interval() ?: Long.MAX_VALUE) < every }
            }
        }
    }
}
