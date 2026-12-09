package com.fastvpn.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// The history of connections, kept on the phone only (never sent): when
// each began, how long it lasted, the data it carried and the mode (with
// Auto, the mode Auto ended up on). Settings shows it and can clear it.
object ConnectionHistory {
    private const val PREFS = "history"
    private const val MAX = 200

    data class Entry(
        val start: Long, // ms since the epoch
        val seconds: Long,
        val mode: String, // the core's mode name ("warp", "xray", ...)
        val auto: Boolean,
        val down: Long,
        val up: Long,
    )

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries
    @Volatile private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        _entries.value = decode(prefs(context).getString("entries", null))
    }

    fun add(context: Context, e: Entry) {
        if (e.seconds <= 0 || e.mode.isEmpty()) return
        load(context)
        val list = (listOf(e) + _entries.value).take(MAX)
        _entries.value = list
        prefs(context).edit().putString("entries", encode(list)).apply()
    }

    fun clear(context: Context) {
        _entries.value = emptyList()
        prefs(context).edit().clear().apply()
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // One line per entry: start|seconds|mode|auto|down|up.
    internal fun encode(list: List<Entry>): String =
        list.joinToString("\n") { "${it.start}|${it.seconds}|${it.mode}|${if (it.auto) 1 else 0}|${it.down}|${it.up}" }

    internal fun decode(s: String?): List<Entry> = s.orEmpty().lines().mapNotNull { line ->
        val f = line.split('|')
        if (f.size != 6) return@mapNotNull null
        val mode = f[2].filter { it.isLetterOrDigit() || it == '-' }.take(16)
        Entry(
            f[0].toLongOrNull() ?: return@mapNotNull null,
            f[1].toLongOrNull() ?: return@mapNotNull null,
            mode.ifEmpty { return@mapNotNull null },
            f[3] == "1",
            f[4].toLongOrNull() ?: 0,
            f[5].toLongOrNull() ?: 0,
        )
    }.take(MAX)

    // Follows one VPN session from the status samples: begins at the first
    // "connected", keeps the mode and the session's totals, and is written
    // when the session ends.
    class Recorder(private val now: () -> Long = System::currentTimeMillis) {
        private var start = 0L
        private var mode = ""
        private var auto = false
        private var down = 0L
        private var up = 0L

        @Synchronized
        fun connected(mode: String, auto: Boolean, totalDown: Long, totalUp: Long) {
            if (start == 0L) start = now()
            if (mode.isNotEmpty()) this.mode = mode
            this.auto = auto
            down = maxOf(down, totalDown)
            up = maxOf(up, totalUp)
        }

        // The finished session, or null when it never connected.
        @Synchronized
        fun end(): Entry? {
            if (start == 0L) return null
            val e = Entry(start, (now() - start) / 1000, mode, auto, down, up)
            start = 0L; mode = ""; auto = false; down = 0L; up = 0L
            return e
        }
    }
}
