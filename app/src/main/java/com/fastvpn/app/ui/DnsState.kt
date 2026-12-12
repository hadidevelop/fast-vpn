package com.fastvpn.app.ui

import androidx.lifecycle.viewModelScope
import com.fastvpn.app.AppSettings
import com.fastvpn.app.ChainRules
import com.fastvpn.app.ConnectionMode
import com.fastvpn.app.DnsProgress
import com.fastvpn.app.DnsResolver
import com.fastvpn.app.DnsScanEvent
import com.fastvpn.app.DnsTunnel
import com.fastvpn.app.EngineCore
import com.fastvpn.app.R
import com.fastvpn.app.Status
import com.fastvpn.app.TunnelCheck
import com.fastvpn.app.TunnelProfile
import com.fastvpn.app.VpnControl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// The resolver scan as the DNS screen shows it. It lives as long as the
// app, so leaving the screen does not lose a running scan.
object DnsScan {
    internal val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running
    internal val _progress = MutableStateFlow(DnsProgress())
    val progress: StateFlow<DnsProgress> = _progress
    internal val _found = MutableStateFlow<List<DnsResolver>>(emptyList())
    val found: StateFlow<List<DnsResolver>> = _found

    // Whether the scan that filled found ran the tunnel test.
    internal val _tunnel = MutableStateFlow(false)
    val tunnel: StateFlow<Boolean> = _tunnel

    // The saved list being measured again.
    internal val _testing = MutableStateFlow(false)
    val testing: StateFlow<Boolean> = _testing
    internal var job: Job? = null

    // How many results the screen keeps.
    const val SHOWN = 200

    // Built-in groups the core knows (dnsscan.Seeds).
    const val IRAN = "iran"
    const val IRAN_RANGES = "iran_ranges"
    const val PUBLIC = "public"
}

// Server links (dnstt://, slipnet://, dnst://) pasted or read from a QR code.
fun MainViewModel.importTunnelText(text: String) {
    val (found, why) = DnsTunnel.parseLinks(text)
    if (found.isEmpty()) {
        say(if (why.isNotEmpty()) R.string.dns_link_unsupported else R.string.dns_link_none)
        return
    }
    val hadDefault = settings.value.defaultProfile
    AppSettings.addProfiles(found, makeDefault = false)
    if (hadDefault == null) resetTunnelFigures()
    val withResolver = found.mapNotNull { p -> p.resolver.takeIf { it.isNotEmpty() } }
    if (withResolver.isNotEmpty()) {
        AppSettings.setResolvers(DnsTunnel.merge(settings.value.dnsResolvers, withResolver.map { DnsResolver(it) }))
    }
    say(R.string.dns_profiles_added, found.size)
    restartIfDns()
}

fun MainViewModel.importTunnelQr(uri: android.net.Uri, fromCamera: Boolean) {
    readQr(uri, { if (fromCamera) QrCamera.clear(application) }) { importTunnelText(it) }
}

// A server typed in by hand. Returns whether it was saved.
fun MainViewModel.saveTunnelProfile(name: String, domain: String, key: String, user: String, pass: String): Boolean {
    val d = domain.trim().trimEnd('.').lowercase()
    val k = key.trim().lowercase()
    if (!DnsTunnel.validDomain(d)) {
        say(R.string.dnstt_bad_domain)
        return false
    }
    if (!DnsTunnel.validKey(k)) {
        say(R.string.dnstt_bad_key)
        return false
    }
    val p = TunnelProfile((d + k.take(8)).hashCode().toUInt().toString(16), name.trim().ifEmpty { d }, d, k, user, pass)
    val hadDefault = settings.value.defaultProfile
    AppSettings.addProfiles(listOf(p), makeDefault = hadDefault == null)
    if (hadDefault == null) resetTunnelFigures()
    say(R.string.saved)
    restartIfDns()
    return true
}

fun MainViewModel.setDefaultTunnel(id: String) {
    if (settings.value.tunnelDefault == id) return
    AppSettings.setDefaultProfile(id)
    resetTunnelFigures()
    restartIfDns()
}

fun MainViewModel.removeTunnel(id: String) {
    val wasDefault = settings.value.defaultProfile?.id == id
    AppSettings.removeProfile(id)
    if (wasDefault) resetTunnelFigures()
    restartIfDns()
}

// The tunnel figures belong to one server: a new default clears them.
private fun MainViewModel.resetTunnelFigures() {
    val s = settings.value
    AppSettings.setResolvers(s.dnsResolvers.map { it.copy(tunnel = TunnelCheck.UNTESTED, tunnelMs = 0) }, testedFor = "")
    DnsScan._found.value = emptyList()
}

// Resolvers typed or pasted (any number, any separator). Returns how many
// were new, or -1 when none was a resolver.
fun MainViewModel.addResolvers(text: String): Int {
    val list = DnsTunnel.parseMany(text)
    if (list.isEmpty()) {
        say(R.string.dns_resolver_bad)
        return -1
    }
    val cur = settings.value.dnsResolvers
    val fresh = list.filter { a -> cur.none { it.address == a } }
    AppSettings.setResolvers(DnsTunnel.merge(cur, list.map { DnsResolver(it) }))
    say(R.string.dns_resolvers_added, fresh.size)
    return fresh.size
}

fun MainViewModel.removeResolver(address: String) {
    AppSettings.setResolvers(settings.value.dnsResolvers.filter { it.address != address })
    if (settings.value.dnsttResolver == address) AppSettings.pickResolver("")
}

// Drops the resolvers that did not answer (or failed the tunnel test).
fun MainViewModel.dropDeadResolvers() {
    val s = settings.value
    AppSettings.setResolvers(s.dnsResolvers.filter { it.ms >= 0 && !(s.dnsTunnelTested && it.tunnel == TunnelCheck.FAIL) })
}

fun MainViewModel.setDnsParallel(on: Boolean) {
    AppSettings.setDnsParallel(on)
    restartIfDns()
}

// Connects dnstt through this resolver with the default server. The other
// working resolvers of the list follow it as fallbacks (ModeRequest).
fun MainViewModel.connectResolver(address: String) {
    val s = settings.value
    if (s.defaultProfile == null) {
        say(R.string.dns_need_server)
        return
    }
    if (s.dnsResolvers.none { it.address == address }) {
        val hit = DnsScan.found.value.firstOrNull { it.address == address } ?: DnsResolver(address)
        AppSettings.setResolvers(DnsTunnel.merge(s.dnsResolvers, listOf(hit)))
    }
    AppSettings.pickResolver(address)
    // A chain with dnstt in it stays on when this resolver can serve it
    // (first hop, or DoH/DoT after another); otherwise dnstt runs alone.
    val inChain = s.chainOn && ConnectionMode.DNSTT in s.chainHops && ChainRules.valid(s.chainHops, address)
    val st = vpn.value.status
    if (st != Status.DISCONNECTED) {
        if (inChain || (vpn.value.mode == ConnectionMode.DNSTT && !s.chainActive)) {
            VpnControl.restartIfRunning(application)
        } else {
            say(R.string.mode_locked_while_on)
        }
        return
    }
    if (!inChain) {
        if (s.chainOn) AppSettings.setChain(false, s.chainHops)
        AppSettings.setMode(ConnectionMode.DNSTT)
    }
    connect()
}

// The best of the list: tunnel-capable first, then by time.
fun MainViewModel.connectBestResolver() {
    val s = settings.value
    val best = DnsTunnel.sorted(s.dnsResolvers).firstOrNull { r ->
        if (s.dnsTunnelTested) r.tunnel == TunnelCheck.OK else r.ms > 0 && r.tunnel != TunnelCheck.FAIL
    } ?: DnsTunnel.sorted(DnsScan.found.value).firstOrNull { it.tunnel == TunnelCheck.OK || (!DnsScan.tunnel.value && it.ms > 0) }
    if (best == null) {
        say(R.string.dns_no_best)
        return
    }
    connectResolver(best.address)
}

// Scans the chosen built-in groups and the user's own ranges. With a
// server, each answering resolver also gets the tunnel test, and the ones
// that pass join the list.
fun MainViewModel.scanResolvers(seeds: List<String>, extra: String) {
    if (DnsScan.running.value) return
    val targets = extra.split('\n', ',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }
    if (seeds.isEmpty() && targets.isEmpty()) {
        say(R.string.dns_scan_nothing)
        return
    }
    val profile = settings.value.defaultProfile
    DnsScan._running.value = true
    DnsScan._found.value = emptyList()
    DnsScan._progress.value = DnsProgress()
    DnsScan._tunnel.value = profile != null
    DnsScan.job = viewModelScope.launch {
        try {
            EngineCore.ensureStarted(application)
            val res = EngineCore.dnsScanStream(targets, seeds, profile?.domain.orEmpty()) { ev ->
                when (ev) {
                    is DnsScanEvent.Start -> DnsScan._progress.value = DnsProgress(total = ev.total)
                    is DnsScanEvent.Progress -> DnsScan._progress.value = ev.progress
                    is DnsScanEvent.Found -> DnsScan._found.update { (it + ev.resolver).takeLast(DnsScan.SHOWN * 2) }
                    is DnsScanEvent.Done -> Unit
                }
            }
            DnsScan._found.value = res.take(DnsScan.SHOWN)
            if (profile != null && settings.value.defaultProfile?.id == profile.id) {
                val ok = res.filter { it.tunnel == TunnelCheck.OK }.take(30)
                if (ok.isNotEmpty()) {
                    AppSettings.setResolvers(DnsTunnel.merge(settings.value.dnsResolvers, ok), testedFor = profile.id)
                    say(R.string.dns_scan_added, ok.size)
                } else {
                    say(R.string.dns_scan_no_tunnel)
                }
            } else if (res.isEmpty()) {
                say(R.string.dns_scan_none)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            sayError(e)
        } finally {
            DnsScan._running.value = false
            DnsScan.job = null
        }
    }
}

fun MainViewModel.stopResolverScan() {
    DnsScan.job?.cancel()
}

// Measures the saved list again: plain time, and the tunnel test when a
// server is set.
fun MainViewModel.testResolvers() {
    if (DnsScan.running.value || DnsScan.testing.value) return
    val s = settings.value
    if (s.dnsResolvers.isEmpty()) return
    val profile = s.defaultProfile
    DnsScan._testing.value = true
    DnsScan.job = viewModelScope.launch {
        try {
            EngineCore.ensureStarted(application)
            val res = EngineCore.dnsScanStream(s.dnsResolvers.map { it.address }, emptyList(), profile?.domain.orEmpty()) { }
            val byAddr = res.associateBy { it.address }
            val next = settings.value.dnsResolvers.map { r ->
                byAddr[r.address] ?: r.copy(ms = -1, tunnel = if (profile != null) TunnelCheck.FAIL else TunnelCheck.UNTESTED, tunnelMs = 0)
            }
            AppSettings.setResolvers(next, testedFor = profile?.id ?: "")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            sayError(e)
        } finally {
            DnsScan._testing.value = false
            DnsScan.job = null
        }
    }
}

// Adds every resolver of the last scan that works.
fun MainViewModel.addScanResults() {
    val tunnel = DnsScan.tunnel.value
    val ok = DnsScan.found.value.filter { if (tunnel) it.tunnel == TunnelCheck.OK else it.ms > 0 }
    if (ok.isEmpty()) {
        say(R.string.dns_no_best)
        return
    }
    val p = settings.value.defaultProfile
    AppSettings.setResolvers(
        DnsTunnel.merge(settings.value.dnsResolvers, ok),
        testedFor = if (tunnel && p != null) p.id else null,
    )
    say(R.string.dns_resolvers_added, ok.size)
}

private fun MainViewModel.restartIfDns() {
    if (vpn.value.mode == ConnectionMode.DNSTT || vpn.value.mode == ConnectionMode.AUTO) VpnControl.restartIfRunning(application)
}
