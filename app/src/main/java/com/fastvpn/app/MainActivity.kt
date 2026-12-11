package com.fastvpn.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.fastvpn.app.ui.AboutScreen
import com.fastvpn.app.ui.DnsttScreen
import com.fastvpn.app.ui.PsiphonScreen
import com.fastvpn.app.ui.SshScreen
import com.fastvpn.app.ui.AwgScreen
import com.fastvpn.app.ui.TorScreen
import com.fastvpn.app.ui.XrayScreen
import com.fastvpn.app.ui.CleanIpScreen
import com.fastvpn.app.ui.AppPickerScreen
import com.fastvpn.app.ui.BrowserSignInScreen
import com.fastvpn.app.ui.DeviceEffects
import com.fastvpn.app.ui.Effects
import com.fastvpn.app.ui.FastTheme
import com.fastvpn.app.ui.LocalEffects
import com.fastvpn.app.ui.DirectScreen
import com.fastvpn.app.ui.HomeScreen
import com.fastvpn.app.ui.MainViewModel
import com.fastvpn.app.ui.Motion
import com.fastvpn.app.ui.OnboardingScreen
import com.fastvpn.app.ui.ServersScreen
import com.fastvpn.app.ui.SettingsScreen
import com.fastvpn.app.ui.ShareScreen
import com.fastvpn.app.ui.SignInScreen

// Depth decides the slide direction between screens.
private enum class Screen(val depth: Int) {
    ONBOARDING(0), HOME(1), SERVERS(2), SETTINGS(2), SIGN_IN(3), APPS(3), SHARE(3), ABOUT(3), BROWSER_SIGN_IN(4),
    XRAY(3), TOR(3), PSIPHON(3), DNSTT(3), SSH(3), DIRECT(3), AWG(3), CLEAN_IP(4)
}

class MainActivity : ComponentActivity() {
    // "Update ready: tap to install" while the app was open.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Only from this app's own notification (it carries a one-time token).
        if (!Updater.trusted(this, intent)) return
        if (intent.action == Updater.ACTION_INSTALL_UPDATE) Updater.onInstallTapped(this)
        if (intent.action == Updater.ACTION_SHOW_UPDATE) Updater.onShowTapped(this)
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(Lang.wrap(base))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppSettings.init(this)
        // At most every six hours, and only with auto-update on; a ready
        // update installs when the app leaves the screen.
        Updater.onAppStart(this)
        Updater.watch(this)
        if (savedInstanceState == null && Updater.trusted(this, intent)) {
            if (intent?.action == Updater.ACTION_INSTALL_UPDATE) Updater.onInstallTapped(this)
            if (intent?.action == Updater.ACTION_SHOW_UPDATE) Updater.onShowTapped(this)
        }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val rtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        setContent {
            val settings by AppSettings.state.collectAsStateWithLifecycle()
            // Read again on resume: "Remove animations" may have changed.
            var effects by remember { mutableStateOf(DeviceEffects.detect(this)) }
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { effects = DeviceEffects.detect(this@MainActivity) }
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                LocalEffects provides Effects(effects),
            ) {
                FastTheme(settings.theme, settings.amoled) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        App(onLanguage = { lang ->
                            if (lang != AppSettings.value.language) {
                                AppSettings.setLanguage(lang)
                                recreate()
                            }
                        })
                    }
                }
            }
        }
    }
}

@Composable
private fun App(onLanguage: (Language) -> Unit, vm: MainViewModel = viewModel()) {
    val context = LocalContext.current
    val layoutDirection = LocalLayoutDirection.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val vpn by vm.vpn.collectAsStateWithLifecycle()
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val accountsLoaded by vm.accountsLoaded.collectAsStateWithLifecycle()
    val signIn by vm.signIn.collectAsStateWithLifecycle()
    val finding by vm.finding.collectAsStateWithLifecycle()

    var screen by rememberSaveable { mutableStateOf(if (settings.onboarded) Screen.HOME else Screen.ONBOARDING) }
    var browserEmail by rememberSaveable { mutableStateOf("") }
    // The "new version" notification was tapped: Settings, with its update row.
    val showUpdate by Updater.showRequests.collectAsStateWithLifecycle()
    LaunchedEffect(showUpdate) { if (showUpdate > 0 && settings.onboarded) screen = Screen.SETTINGS }
    var askedNotif by rememberSaveable { mutableStateOf(false) }
    // Where sign-in returns to.
    var signInFrom by rememberSaveable { mutableStateOf(Screen.HOME) }
    // Where a mode's own screen returns to.
    var modeFrom by rememberSaveable { mutableStateOf(Screen.HOME) }

    fun modeScreen(m: ConnectionMode): Screen? = when (m) {
        ConnectionMode.XRAY -> Screen.XRAY
        ConnectionMode.TOR -> Screen.TOR
        ConnectionMode.PSIPHON -> Screen.PSIPHON
        ConnectionMode.DNSTT -> Screen.DNSTT
        ConnectionMode.SSH -> Screen.SSH
        ConnectionMode.DIRECT -> Screen.DIRECT
        ConnectionMode.AWG -> Screen.AWG
        else -> null
    }

    LaunchedEffect(Unit) {
        vm.messages.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refreshSystem() }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { vm.setVisible(true) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.setVisible(false) }

    val vpnPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) vm.connect()
        else Toast.makeText(context, R.string.err_vpn_permission, Toast.LENGTH_LONG).show()
    }

    fun requestVpn() {
        val consent = try {
            VpnService.prepare(context)
        } catch (e: Exception) {
            null
        }
        if (consent == null) {
            vm.connect()
            return
        }
        try {
            vpnPermission.launch(consent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, R.string.err_vpn_permission, Toast.LENGTH_LONG).show()
        }
    }

    // Notifications first, then VPN consent: two system dialogs at once lose one result.
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { requestVpn() }

    fun openSignIn(from: Screen) {
        vm.resetSignIn()
        signInFrom = from
        screen = Screen.SIGN_IN
    }

    fun connect() {
        if (settings.mode == ConnectionMode.FIREFOX && accountsLoaded && accounts.isEmpty()) {
            openSignIn(Screen.HOME)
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

    fun back() {
        screen = when (screen) {
            Screen.BROWSER_SIGN_IN -> Screen.SIGN_IN
            Screen.SIGN_IN -> {
                vm.resetSignIn()
                signInFrom
            }
            Screen.APPS, Screen.SHARE, Screen.ABOUT -> Screen.SETTINGS
            Screen.CLEAN_IP -> Screen.XRAY
            Screen.XRAY, Screen.TOR, Screen.PSIPHON, Screen.DNSTT, Screen.SSH, Screen.DIRECT, Screen.AWG -> modeFrom
            else -> Screen.HOME
        }
    }

    BackHandler(enabled = screen != Screen.HOME && screen != Screen.ONBOARDING) { back() }

    val effects = LocalEffects.current
    AnimatedContent(
        targetState = screen,
        transitionSpec = {
            if (!effects.motion) {
                fadeIn(tween(120)) togetherWith fadeOut(tween(90)) using null
            } else if (initialState == Screen.ONBOARDING) {
                (fadeIn(tween(320, delayMillis = 90)) + scaleIn(spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessLow), initialScale = 0.92f)) togetherWith
                    fadeOut(tween(90)) using null
            } else {
                // An iOS push: the deeper page slides in over the one it
                // covers, which drifts a quarter back and dims; going back
                // reverses it, the leaving page on top. slideInHorizontally
                // works in absolute pixels, so it is mirrored for RTL.
                val forward = targetState.depth >= initialState.depth
                val dir = if (layoutDirection == LayoutDirection.Rtl) -1 else 1
                val push = Motion.push
                if (forward) {
                    (slideInHorizontally(push) { dir * it } + fadeIn(tween(160), initialAlpha = 0.6f)) togetherWith
                        (slideOutHorizontally(push) { -dir * it / 4 } + fadeOut(tween(300), targetAlpha = 0.35f)) using null
                } else {
                    ((slideInHorizontally(push) { -dir * it / 4 } + fadeIn(tween(300), initialAlpha = 0.35f)) togetherWith
                        (slideOutHorizontally(push) { dir * it } + fadeOut(tween(220, delayMillis = 120), targetAlpha = 0.6f)) using null)
                        .apply { targetContentZIndex = -1f }
                }
            }
        },
        label = "screens",
    ) { s ->
        when (s) {
            Screen.ONBOARDING -> OnboardingScreen(vm.engineAvailable) { mode ->
                AppSettings.setOnboarded()
                AppSettings.setMode(mode)
                if (mode == ConnectionMode.FIREFOX) openSignIn(Screen.HOME) else screen = Screen.HOME
            }

            Screen.HOME -> HomeScreen(
                vm = vm,
                onToggle = {
                    when (vpn.status) {
                        Status.DISCONNECTED -> if (finding) vm.cancelFinding() else connect()
                        Status.DISCONNECTING -> Unit
                        else -> vm.disconnect()
                    }
                },
                onServers = {
                    val own = modeScreen(settings.mode)
                    if (own != null) {
                        modeFrom = Screen.HOME
                        screen = own
                    } else {
                        screen = Screen.SERVERS
                    }
                },
                onSettings = { screen = Screen.SETTINGS },
                onSignIn = { openSignIn(Screen.HOME) },
                onTryMode = { m ->
                    vm.setMode(m)
                    if (AppSettings.value.mode == m) {
                        vm.clearError()
                        connect()
                    }
                },
            )

            Screen.SERVERS -> ServersScreen(vm = vm, onBack = ::back, onSignIn = { openSignIn(Screen.SERVERS) })

            Screen.SETTINGS -> SettingsScreen(
                vm = vm,
                onBack = ::back,
                onLanguage = onLanguage,
                onAddAccount = { openSignIn(Screen.SETTINGS) },
                onApps = { screen = Screen.APPS },
                onShare = { screen = Screen.SHARE },
                onAbout = { screen = Screen.ABOUT },
                onMode = { m ->
                    modeScreen(m)?.let {
                        modeFrom = Screen.SETTINGS
                        screen = it
                    }
                },
            )

            Screen.XRAY -> XrayScreen(vm = vm, onBack = ::back, onCleanIp = { screen = Screen.CLEAN_IP })
            Screen.CLEAN_IP -> CleanIpScreen(vm = vm, onBack = ::back)
            Screen.TOR -> TorScreen(vm = vm, onBack = ::back)
            Screen.PSIPHON -> PsiphonScreen(vm = vm, onBack = ::back)
            Screen.DNSTT -> DnsttScreen(vm = vm, onBack = ::back)
            Screen.SSH -> SshScreen(vm = vm, onBack = ::back)
            Screen.DIRECT -> DirectScreen(vm = vm, onBack = ::back)
            Screen.AWG -> AwgScreen(vm = vm, onBack = ::back)

            Screen.APPS -> AppPickerScreen(vm = vm, onBack = ::back)

            Screen.SHARE -> ShareScreen(vm = vm, onBack = ::back)

            Screen.ABOUT -> AboutScreen(vm, onBack = ::back)

            Screen.SIGN_IN -> SignInScreen(
                state = signIn,
                onBack = ::back,
                onSubmit = vm::startSignIn,
                onAnswer = vm::answer,
                onBrowser = {
                    browserEmail = it
                    vm.resetSignIn()
                    screen = Screen.BROWSER_SIGN_IN
                },
                onRetry = vm::resetSignIn,
                onDone = {
                    AppSettings.setMode(ConnectionMode.FIREFOX)
                    vm.resetSignIn()
                    vm.refreshMozilla()
                    screen = signInFrom
                },
            )

            Screen.BROWSER_SIGN_IN -> BrowserSignInScreen(
                email = browserEmail,
                state = signIn,
                openProxy = vm::openSignInProxy,
                closeProxy = vm::closeSignInProxy,
                onSession = vm::browserSession,
                onBack = ::back,
                onDone = { screen = Screen.SIGN_IN },
            )
        }
    }
}
