package com.fastvpn.app

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Calendar

// Data carried through the VPN this calendar month, kept on the phone
// only. The VPN service adds each session's growth; the counts start
// again on the first of the month or when the user resets them.
object Usage {
    data class Month(val key: String = "", val down: Long = 0, val up: Long = 0)

    private const val PREFS = "usage"
    private var prefs: SharedPreferences? = null
    private val _state = MutableStateFlow(Month())
    val state: StateFlow<Month> = _state

    // The session's totals as last seen, to add only what grew.
    private var lastDown = 0L
    private var lastUp = 0L
    private var unsaved = 0

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        _state.value = current(Month(p.getString("month", "").orEmpty(), p.getLong("down", 0), p.getLong("up", 0)))
    }

    private fun monthKey(): String {
        val c = Calendar.getInstance()
        return "%04d-%02d".format(java.util.Locale.US, c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1)
    }

    private fun current(m: Month): Month {
        val k = monthKey()
        return if (m.key == k) m else Month(k)
    }

    // A new session: its totals start from zero.
    @Synchronized
    fun sessionStarted() {
        lastDown = 0
        lastUp = 0
    }

    // The running session's totals; saved every few calls and by flush.
    @Synchronized
    fun sample(totalDown: Long, totalUp: Long) {
        // Totals that went down belong to a new session.
        if (totalDown < lastDown || totalUp < lastUp) {
            lastDown = 0
            lastUp = 0
        }
        val dd = totalDown - lastDown
        val du = totalUp - lastUp
        lastDown = totalDown
        lastUp = totalUp
        if (dd <= 0 && du <= 0) return
        val m = current(_state.value)
        _state.value = m.copy(down = m.down + dd.coerceAtLeast(0), up = m.up + du.coerceAtLeast(0))
        if (++unsaved >= 30) flush()
    }

    @Synchronized
    fun flush() {
        unsaved = 0
        val m = _state.value
        prefs?.edit()?.putString("month", m.key)?.putLong("down", m.down)?.putLong("up", m.up)?.apply()
    }

    @Synchronized
    fun reset() {
        _state.value = Month(monthKey())
        flush()
    }
}
