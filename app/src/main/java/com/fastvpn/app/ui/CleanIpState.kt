package com.fastvpn.app.ui

import androidx.lifecycle.viewModelScope
import com.fastvpn.app.AppSettings
import com.fastvpn.app.CdnTarget
import com.fastvpn.app.CfProgress
import com.fastvpn.app.CfScanEvent
import com.fastvpn.app.CleanIp
import com.fastvpn.app.CleanIps
import com.fastvpn.app.EngineCore
import com.fastvpn.app.R
import com.fastvpn.app.XrayDedup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// The clean Cloudflare IP scan. Like the 3.10.1 pings it lives in the
// ViewModel: leaving the screen does not stop it, only Stop (or a new
// scan) does, and the screen shows where it got to when the user is back.
class CleanIpState {
    internal val _results = MutableStateFlow<List<CleanIp>>(emptyList())
    val results: StateFlow<List<CleanIp>> = _results
    internal val _progress = MutableStateFlow(CfProgress())
    val progress: StateFlow<CfProgress> = _progress
    internal val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning
    internal var job: Job? = null
    // The configs a clean IP can carry, read when the screen opens.
    internal val _targets = MutableStateFlow<List<CdnTarget>>(emptyList())
    val targets: StateFlow<List<CdnTarget>> = _targets
    // The config chosen for the scan (its SNI and port) and the copies.
    internal val _target = MutableStateFlow("")
    val target: StateFlow<String> = _target
    // The SNI the running or last scan used (the core's answer).
    internal val _sni = MutableStateFlow("")
    val sni: StateFlow<String> = _sni
    internal val _applying = MutableStateFlow(false)
    val applying: StateFlow<Boolean> = _applying
}

// Reads which saved Xray configs sit behind a CDN.
fun MainViewModel.loadCdnTargets() {
    viewModelScope.launch {
        try {
            EngineCore.ensureStarted(application)
            val list = EngineCore.cfInspect(settings.value.xrayConfigs)
            cleanIp._targets.value = list
            val cur = cleanIp._target.value
            if (cur.isNotEmpty() && list.none { it.link == cur }) cleanIp._target.value = ""
            if (cleanIp._target.value.isEmpty()) {
                // The chosen config if it is one, else the first.
                val pick = settings.value.xrayPick
                cleanIp._target.value = (list.firstOrNull { it.link == pick } ?: list.firstOrNull())?.link.orEmpty()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            sayError(e)
        }
    }
}

fun MainViewModel.setCleanIpTarget(link: String) {
    if (cleanIp._scanning.value) return
    cleanIp._target.value = link
}

// Starts a scan for the chosen config (its SNI and port; without one,
// Cloudflare's own name on 443). A scan already running is left alone.
fun MainViewModel.startCleanIpScan(allPorts: Boolean, ipv6: Boolean, full: Boolean) {
    if (cleanIp._scanning.value || cleanIp.job?.isActive == true) return
    val link = cleanIp._target.value
    val port = cleanIp._targets.value.firstOrNull { it.link == link }?.port ?: 443
    val ports = CleanIps.ports(port, allPorts)
    cleanIp._scanning.value = true
    cleanIp._results.value = emptyList()
    cleanIp._progress.value = CfProgress()
    cleanIp.job = viewModelScope.launch {
        try {
            EngineCore.ensureStarted(application)
            EngineCore.cfScanStream(link, ports, ipv6, CleanIps.limit(full, ports.size)) { ev ->
                when (ev) {
                    is CfScanEvent.Start -> {
                        cleanIp._sni.value = ev.sni
                        cleanIp._progress.value = CfProgress(0, 0, ev.total)
                    }
                    is CfScanEvent.Found -> cleanIp._results.update { CleanIps.merge(it, ev.ip) }
                    is CfScanEvent.Progress -> cleanIp._progress.value = ev.progress
                    is CfScanEvent.Done -> cleanIp._results.update { cur -> ev.results.fold(cur) { acc, ip -> CleanIps.merge(acc, ip) } }
                }
            }
            if (cleanIp._results.value.isEmpty()) say(R.string.cleanip_none)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            sayError(e)
        } finally {
            cleanIp._scanning.value = false
        }
    }
}

// Stop: what was found stays.
fun MainViewModel.stopCleanIpScan() {
    cleanIp.job?.cancel()
    cleanIp.job = null
}

// Adds copies of the chosen config through ips (address replaced, SNI and
// Host kept) to the top of the Xray list.
fun MainViewModel.applyCleanIps(ips: List<CleanIp>) {
    val link = cleanIp._target.value
    if (link.isEmpty() || ips.isEmpty() || cleanIp._applying.value) return
    cleanIp._applying.value = true
    viewModelScope.launch {
        try {
            EngineCore.ensureStarted(application)
            val links = EngineCore.cfApply(link, ips)
            val parsed = EngineCore.xrayParse(links.joinToString("\n")).configs
            val have = settings.value.xrayConfigs.map { XrayDedup.key(it.link) }.toSet()
            val fresh = parsed.filter { XrayDedup.key(it.link) !in have }
            withContext(Dispatchers.IO) { AppSettings.updateXrayConfigs { fresh + it } }
            if (fresh.isEmpty()) say(R.string.cleanip_already) else say(R.string.cleanip_added, fresh.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            sayError(e)
        } finally {
            cleanIp._applying.value = false
        }
    }
}
