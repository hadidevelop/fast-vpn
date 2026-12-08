package com.fastvpn.app

// "Fastest location": the core measures every Mozilla location (its streamed
// real-delay test) and the one with the lowest ping that answered is used.
object Fastest {
    // Measures the locations; onEvent sees each answer as it comes. An HTTP
    // error before the test began falls back to the plain call, which reports
    // the same refusal if there is one.
    suspend fun measure(onEvent: (PingEvent) -> Unit = {}): List<MozLocation> = try {
        EngineCore.pingLocationsStream(onEvent = onEvent)
    } catch (e: EngineException) {
        if (e.httpCode <= 0) throw e
        EngineCore.pingLocations()
    }

    fun best(list: List<MozLocation>): MozLocation? = list.filter { it.ping > 0 }.minByOrNull { it.ping }

    // Moves the core to loc, remembered as the last location used; the
    // Fastest choice stays on.
    suspend fun use(loc: MozLocation) {
        EngineCore.setLocation(loc.code)
        AppSettings.setMozLocation(loc.code, loc.name)
    }

    // After a connection to the chosen location failed: measure again and
    // move to the fastest, unless it is the one that just failed and another
    // answered. Returns whether the location changed.
    suspend fun repick(): Boolean {
        val list = measure()
        val current = AppSettings.value.mozLocation
        val ranked = list.filter { it.ping > 0 }.sortedBy { it.ping }
        val pick = ranked.firstOrNull { !it.code.equals(current, ignoreCase = true) } ?: ranked.firstOrNull() ?: return false
        if (pick.code.equals(current, ignoreCase = true)) return false
        use(pick)
        return true
    }
}
