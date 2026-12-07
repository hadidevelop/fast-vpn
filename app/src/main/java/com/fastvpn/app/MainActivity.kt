package com.fastvpn.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.fastvpn.app.ui.BrowserSignInScreen
import com.fastvpn.app.ui.Format
import com.fastvpn.app.ui.FastTheme
import com.fastvpn.app.ui.HomeScreen
import com.fastvpn.app.ui.MainViewModel
import com.fastvpn.app.ui.OnboardingScreen
import com.fastvpn.app.ui.PickItem
import com.fastvpn.app.ui.ServerSheet
import com.fastvpn.app.ui.SettingsScreen
import com.fastvpn.app.ui.SignInScreen
import com.fastvpn.app.ui.SignInUi

private enum class Screen { ONBOARDING, HOME, SETTINGS, SIGN_IN, BROWSER_SIGN_IN }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        AppSettings.init(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val settings by AppSettings.state.collectAsStateWithLifecycle()
            FastTheme(settings.theme) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    App()
                }
            }
        }
    }
}

@Composable
private fun App(vm: MainViewModel = viewModel()) {
    val context = LocalContext.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val vpn by vm.vpn.collectAsStateWithLifecycle()
    val servers by vm.servers.collectAsStateWithLifecycle()
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val locations by vm.locations.collectAsStateWithLifecycle()
    val coreError by vm.coreError.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val signIn by vm.signIn.collectAsStateWithLifecycle()

    var screen by rememberSaveable { mutableStateOf(if (settings.onboarded) Screen.HOME else Screen.ONBOARDING) }
    var showSheet by rememberSaveable { mutableStateOf(false) }
    var browserEmail by rememberSaveable { mutableStateOf("") }
    var askedNotif by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        vm.messages.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }

    val vpnPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == android.app.Activity.RESULT_OK) vm.startVpnService()
        else Toast.makeText(context, R.string.err_vpn_permission, Toast.LENGTH_LONG).show()
    }
    fun requestVpn() {
        val consent = try {
            VpnService.prepare(context)
        } catch (e: Exception) {
            null
        }
        if (consent == null) {
            vm.startVpnService()
            return
        }
        try {
            vpnPermission.launch(consent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, R.string.err_vpn_permission, Toast.LENGTH_LONG).show()
        }
    }

    // Ask for notifications first and only then for VPN consent; two system dialogs at once lose one result.
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { requestVpn() }

    fun connect() {
        if (settings.mode == ConnectionMode.MOZILLA && vm.coreReady.value && accounts.isEmpty()) {
            vm.resetSignIn()
            screen = Screen.SIGN_IN
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && !askedNotif &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askedNotif = true
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestVpn()
        }
    }

    BackHandler(enabled = screen != Screen.HOME && screen != Screen.ONBOARDING) {
        screen = if (screen == Screen.BROWSER_SIGN_IN) Screen.SIGN_IN else Screen.HOME
    }

    AnimatedContent(
        targetState = screen,
        transitionSpec = {
            val forward = targetState.ordinal > initialState.ordinal
            if (initialState == Screen.ONBOARDING) {
                // Fade through.
                (fadeIn(tween(320, delayMillis = 90, easing = LinearOutSlowInEasing)) +
                    scaleIn(tween(320, delayMillis = 90, easing = LinearOutSlowInEasing), initialScale = 0.92f)) togetherWith
                    fadeOut(tween(90, easing = FastOutLinearInEasing))
            } else {
                // Shared axis X; RTL, so forward comes in from the left.
                val dir = if (forward) -1 else 1
                (slideInHorizontally(tween(300, easing = FastOutSlowInEasing)) { dir * it / 5 } +
                    fadeIn(tween(210, delayMillis = 90, easing = LinearOutSlowInEasing))) togetherWith
                    (slideOutHorizontally(tween(300, easing = FastOutSlowInEasing)) { -dir * it / 5 } +
                        fadeOut(tween(90, easing = FastOutLinearInEasing)))
            }
        },
        label = "screens",
    ) { s ->
        when (s) {
            Screen.ONBOARDING -> OnboardingScreen(vm.engineAvailable) { mode ->
                AppSettings.setOnboarded()
                vm.setMode(mode)
                if (mode == ConnectionMode.MOZILLA) {
                    vm.resetSignIn()
                    screen = Screen.SIGN_IN
                } else {
                    screen = Screen.HOME
                    vm.refreshSubscription()
                }
            }

            Screen.HOME -> {
                val (label, flag) = serverLabel(settings, vpn, servers)
                HomeScreen(
                    settings = settings, vpn = vpn, serverLabel = label, serverFlag = flag,
                    accounts = accounts, coreError = coreError,
                    onToggle = {
                        when (vpn.status) {
                            Status.DISCONNECTED -> connect()
                            Status.DISCONNECTING -> Unit
                            else -> vm.disconnect()
                        }
                    },
                    onMode = vm::setMode,
                    onOpenServers = { showSheet = true },
                    onOpenSettings = { screen = Screen.SETTINGS },
                    onSignIn = {
                        vm.resetSignIn()
                        screen = if (accounts.isEmpty()) Screen.SIGN_IN else Screen.SETTINGS
                    },
                    onDismissError = vm::clearError,
                )
            }

            Screen.SETTINGS -> SettingsScreen(
                settings = settings, accounts = accounts, engineAvailable = vm.engineAvailable,
                onBack = { screen = Screen.HOME },
                onTheme = AppSettings::setTheme,
                onSaveSub = vm::saveSubUrl,
                onRefreshSub = vm::refreshSubscription,
                onImport = vm::importLinks,
                onClearCustom = vm::clearCustom,
                onBypass = AppSettings::setBypassIran,
                onFragment = AppSettings::setFragment,
                onAddAccount = {
                    vm.startCore()
                    vm.resetSignIn()
                    screen = Screen.SIGN_IN
                },
                onRemoveAccount = { vm.removeAccount(it) },
                onRefreshAccount = { vm.refreshAccount(it) },
                onActivateAccount = { vm.activateAccount(it) },
            )

            Screen.SIGN_IN -> SignInScreen(
                state = signIn,
                onBack = { vm.resetSignIn(); screen = Screen.HOME },
                onSubmit = vm::startSignIn,
                onAnswer = vm::answer,
                onBrowser = {
                    browserEmail = it
                    vm.resetSignIn()
                    screen = Screen.BROWSER_SIGN_IN
                },
                onRetry = vm::resetSignIn,
                onDone = {
                    AppSettings.setMode(ConnectionMode.MOZILLA)
                    vm.startCore()
                    vm.resetSignIn()
                    screen = Screen.HOME
                },
            )

            Screen.BROWSER_SIGN_IN -> BrowserSignInScreen(
                email = browserEmail,
                state = signIn,
                openProxy = vm::openSignInProxy,
                closeProxy = vm::closeSignInProxy,
                onSession = vm::browserSession,
                onBack = { screen = Screen.SIGN_IN },

                onDone = { screen = Screen.SIGN_IN },
            )
        }
    }

    if (showSheet && screen == Screen.HOME) {
        if (settings.mode == ConnectionMode.MOZILLA) {
            LaunchedEffect(Unit) { vm.refreshMozilla() }
            val items = buildList {
                add(PickItem("", "⭐", stringResource(R.string.moz_recommended), "", 0))
                add(PickItem("fastest", "⚡", stringResource(R.string.moz_fastest), "", 0))
                locations.filter { !it.recommended }.forEach {
                    add(PickItem(it.code, Format.flag(it.code), it.name, it.city.takeIf { c -> c != it.name }.orEmpty(), it.ping))
                }
            }
            ServerSheet(
                title = stringResource(R.string.choose_location),
                items = items, selectedKey = settings.mozLocation, busy = busy,
                footnote = stringResource(R.string.ping_needs_connection),
                emptyText = stringResource(R.string.si_engine_starting),
                onPick = { vm.pickLocation(it.key, it.title); showSheet = false },
                onTest = vm::testLocations, onRefresh = null,
                onDismiss = { showSheet = false },
            )
        } else {
            val items = buildList {
                add(PickItem("", "🚀", stringResource(R.string.auto_fastest), "", 0))
                servers.forEach { add(PickItem(it.server.key, Format.guessFlag(it.server.name), it.server.name, it.server.address, it.ping)) }
            }
            ServerSheet(
                title = stringResource(R.string.choose_server),
                items = items, selectedKey = ServerMemory.manual(context), busy = busy,
                footnote = "", emptyText = stringResource(R.string.no_servers_yet),
                onPick = { vm.pickVless(it.key); showSheet = false },
                onTest = vm::testVless, onRefresh = vm::refreshSubscription,
                onDismiss = { showSheet = false },
            )
        }
    }
}

@Composable
private fun serverLabel(settings: SettingsSnapshot, vpn: UiState, servers: List<ServerItem>): Pair<String, String> {
    val context = LocalContext.current
    val live = vpn.status == Status.CONNECTED && vpn.mode == settings.mode && vpn.server.isNotBlank()
    return if (settings.mode == ConnectionMode.MOZILLA) {
        when {
            live -> vpn.server to "🦊"
            settings.mozLocation == "" -> stringResource(R.string.moz_recommended) to "⭐"
            settings.mozLocation == "fastest" -> stringResource(R.string.moz_fastest) to "⚡"
            else -> settings.mozLocationName.ifBlank { settings.mozLocation } to Format.flag(settings.mozLocation)
        }
    } else {
        val manual = ServerMemory.manual(context)
        when {
            live -> vpn.server to Format.guessFlag(vpn.server)
            manual.isNotEmpty() -> (servers.firstOrNull { it.server.key == manual }?.server?.name ?: stringResource(R.string.auto_fastest)) to "⚡"
            else -> stringResource(R.string.auto_fastest) to "🚀"
        }
    }
}
