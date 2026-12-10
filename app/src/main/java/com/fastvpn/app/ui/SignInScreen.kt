package com.fastvpn.app.ui

import android.annotation.SuppressLint
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.content.Intent
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.Animatable
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.fastvpn.app.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

@Composable
fun SignInScreen(
    state: SignInUi,
    onBack: () -> Unit,
    onSubmit: (String, String) -> Unit,
    onAnswer: (String) -> Unit,
    onBrowser: (String) -> Unit,
    onRetry: () -> Unit,
    onDone: () -> Unit,
) {
    val extra = LocalExtra.current
    val context = LocalContext.current
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(extra.bgTop, extra.bgBottom)))
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
    ) {
        IconButton(onClick = onBack) { Sym(Ic.back, description = stringResource(R.string.back)) }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier
                .size(72.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Brush.linearGradient(listOf(androidx.compose.ui.graphics.Color(0xFFFF9500), Brand.Violet))),
            contentAlignment = Alignment.Center,
        ) { Sym(Ic.account, tint = androidx.compose.ui.graphics.Color.White, size = 40.dp) }
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.si_title), style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.si_subtitle), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(22.dp))

        AnimatedContent(
            targetState = state,
            contentKey = { it::class to ((it as? SignInUi.Step)?.s?.step ?: "") },
            transitionSpec = {
                (fadeIn(tween(320)) + slideInHorizontally(spring(stiffness = Spring.StiffnessMediumLow)) { -it / 5 }) togetherWith fadeOut(tween(160))
            },
            label = "signin",
        ) { s ->
            when (s) {
                SignInUi.Idle -> Column {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Column {
                            OutlinedTextField(
                                email, { email = it }, Modifier.fillMaxWidth(),
                                label = { Text(stringResource(R.string.si_email)) },
                                leadingIcon = { Sym(Ic.mail, size = 20.dp) },
                                isError = email.isNotBlank() && !emailOk(email),
                                supportingText = if (email.isNotBlank() && !emailOk(email)) {
                                    { Text(stringResource(R.string.si_email_invalid)) }
                                } else {
                                    null
                                },
                                singleLine = true, shape = RoundedCornerShape(16.dp),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                            )
                            Spacer(Modifier.height(12.dp))
                            OutlinedTextField(
                                password, { password = it }, Modifier.fillMaxWidth(),
                                label = { Text(stringResource(R.string.si_password)) },
                                leadingIcon = { Sym(Ic.lock, size = 20.dp) },
                                trailingIcon = {
                                    IconButton(onClick = { showPassword = !showPassword }) {
                                        Sym(
                                            if (showPassword) Ic.hidden else Ic.visible, size = 20.dp,
                                            description = stringResource(if (showPassword) R.string.si_hide_password else R.string.si_show_password),
                                        )
                                    }
                                },
                                singleLine = true, shape = RoundedCornerShape(16.dp),
                                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            )
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    Button(
                        onClick = { onSubmit(email, password) },
                        enabled = emailOk(email) && password.length >= 8,
                        modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(18.dp),
                    ) { Text(stringResource(R.string.sign_in), fontWeight = FontWeight.Bold) }
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = { onBrowser(email) },
                        modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(18.dp),
                    ) { Text(stringResource(R.string.si_browser)) }
                    TextButton(
                        onClick = {
                            context.openUrl("https://accounts.firefox.com/signup")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.si_create)) }
                }

                SignInUi.Working -> Column(Modifier.fillMaxWidth().padding(vertical = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(16.dp))
                    Text(stringResource(R.string.si_working), style = MaterialTheme.typography.bodyLarge)
                }

                is SignInUi.Step -> StepForm(s, onAnswer)

                SignInUi.Done -> {
                    LaunchedEffect(Unit) {
                        kotlinx.coroutines.delay(1400)
                        onDone()
                    }
                    Column(Modifier.fillMaxWidth().padding(vertical = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        val pop = remember { Animatable(0.3f) }
                        LaunchedEffect(Unit) { pop.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = Spring.StiffnessLow)) }
                        Sym(
                            Ic.checkCircle, tint = MaterialTheme.colorScheme.tertiary, size = 84.dp,
                            modifier = Modifier.graphicsLayer {
                                scaleX = pop.value
                                scaleY = pop.value
                                alpha = ((pop.value - 0.3f) / 0.7f).coerceIn(0f, 1f)
                            },
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(stringResource(R.string.si_done), style = MaterialTheme.typography.titleLarge)
                    }
                }

                is SignInUi.Failed -> Column(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(MaterialTheme.colorScheme.errorContainer)
                            .padding(16.dp),
                    ) {
                        Text(stringResource(s.messageRes), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.titleSmall)
                        if (s.detail.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(s.detail, color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.75f), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onRetry, modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(18.dp)) {
                        Text(stringResource(R.string.si_try_again))
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { onBrowser(email) }, modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(18.dp)) {
                        Text(stringResource(R.string.si_browser))
                    }
                }
            }
        }
    }
}

@Composable
private fun StepForm(s: SignInUi.Step, onAnswer: (String) -> Unit) {
    var code by remember(s.s.step, s.s.captcha) { mutableStateOf("") }
    val prompt = when (s.s.step) {
        "need_email_code" -> R.string.si_email_code
        "need_totp" -> R.string.si_totp
        "need_unblock_code" -> R.string.si_unblock
        "need_captcha" -> R.string.si_captcha
        "need_email_link" -> R.string.si_email_link
        else -> 0
    }
    Column(Modifier.fillMaxWidth()) {
        if (prompt != 0) Text(stringResource(prompt), style = MaterialTheme.typography.titleMedium)
        else Text(s.s.message, style = MaterialTheme.typography.titleMedium)
        if (s.s.error.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(s.s.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(16.dp))
        if (s.s.step == "need_captcha" && s.s.captcha.startsWith("data:")) {
            val bmp = remember(s.s.captcha) {
                runCatching {
                    val bytes = Base64.decode(s.s.captcha.substringAfter(","), Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }.getOrNull()
            }
            if (bmp != null) {
                Image(
                    bmp, null,
                    Modifier
                        .fillMaxWidth()
                        .height(120.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(androidx.compose.ui.graphics.Color.White),
                )
                Spacer(Modifier.height(12.dp))
            }
        }
        if (s.s.step == "need_email_link") {
            Button(onClick = { onAnswer("ok") }, modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(18.dp)) {
                Text(stringResource(R.string.si_opened_link))
            }
        } else {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                OutlinedTextField(
                    code, { code = it.trim() }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.si_code)) },
                    singleLine = true, shape = RoundedCornerShape(16.dp),
                    textStyle = MaterialTheme.typography.titleLarge.copy(letterSpacing = 6.sp, textAlign = TextAlign.Center),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = if (s.s.step == "need_captcha") KeyboardType.Ascii else KeyboardType.Number,
                    ),
                )
            }
            Spacer(Modifier.height(14.dp))
            Button(
                onClick = { onAnswer(code) }, enabled = code.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(18.dp),
            ) { Text(stringResource(R.string.si_submit), fontWeight = FontWeight.Bold) }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
fun BrowserSignInScreen(
    email: String,
    state: SignInUi,
    openProxy: suspend () -> String?,
    closeProxy: () -> Unit,
    onSession: (String, String) -> Unit,
    onBack: () -> Unit,
    onDone: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var ready by remember { mutableStateOf(false) }
    var proxySet by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        val addr = openProxy()
        if (addr != null && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            val cfg = ProxyConfig.Builder().addProxyRule(addr).build()
            // The override applies asynchronously: wait for it (briefly), or
            // the first page load goes out directly, where Mozilla's sign-in
            // may be blocked.
            val applied = CompletableDeferred<Unit>()
            proxySet = runCatching {
                ProxyController.getInstance().setProxyOverride(cfg, { it.run() }) { applied.complete(Unit) }
            }.isSuccess
            if (proxySet) withTimeoutOrNull(PROXY_APPLY_WAIT_MS) { applied.await() }
        }
        ready = true
    }
    DisposableEffect(Unit) {
        onDispose {
            if (proxySet && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                runCatching { ProxyController.getInstance().clearProxyOverride({ it.run() }, {}) }
            }
            closeProxy()
        }
    }
    LaunchedEffect(state) {
        if (state is SignInUi.Done || state is SignInUi.Failed) onDone()
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Sym(Ic.back, description = stringResource(R.string.back)) }
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.si_browser_title), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.si_browser_hint), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
            }
            Spacer(Modifier.width(8.dp))
        }
        if (loading || state is SignInUi.Working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (ready) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                onRelease = { web ->
                    runCatching {
                        web.stopLoading()
                        web.removeJavascriptInterface("FastFxa")
                        web.destroy()
                    }
                },
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.userAgentString = FIREFOX_UA
                        val channel = FxaChannel(this) { e, t -> scope.launch { onSession(e.ifBlank { email }, t) } }
                        addJavascriptInterface(channel, "FastFxa")
                        webViewClient = object : WebViewClient() {
                            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
                                // Without this the whole app is killed with the renderer.
                                (view.parent as? ViewGroup)?.removeView(view)
                                view.destroy()
                                onBack()
                                return true
                            }

                            // Only Mozilla's account pages stay in this
                            // view; anything else (a help link, an ad) opens
                            // in the browser, so no other site can talk to
                            // the FastFxa bridge.
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                if (!request.isForMainFrame || trustedFxaUrl(request.url)) return false
                                runCatching {
                                    view.context.startActivity(
                                        Intent(Intent.ACTION_VIEW, request.url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }
                                return true
                            }

                            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                                channel.trusted = url != null && trustedFxaUrl(Uri.parse(url))
                                if (channel.trusted) view.evaluateJavascript(HOOK_JS, null)
                            }

                            override fun onPageFinished(view: WebView, url: String?) {
                                channel.trusted = url != null && trustedFxaUrl(Uri.parse(url))
                                if (channel.trusted) view.evaluateJavascript(HOOK_JS, null)
                                loading = false
                            }
                        }
                        val q = "context=fx_desktop_v3&service=sync&action=email" +
                            if (email.isNotBlank()) "&email=" + Uri.encode(email.trim()) else ""
                        loadUrl("https://accounts.firefox.com/?$q")
                    }
                },
            )
        }
    }
}

private fun emailOk(e: String) = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(e.trim())

private const val FIREFOX_UA = "Mozilla/5.0 (Android 14; Mobile; rv:145.0) Gecko/145.0 Firefox/145.0"

private const val HOOK_JS = """
(function () {
  if (window.__fvHooked) return;
  window.__fvHooked = true;
  var send = function (o) { try { FastFxa.postMessage(JSON.stringify(o)); } catch (e) {} };
  var onChannel = function (e) {
    var d = e.detail;
    if (typeof d === 'string') { try { d = JSON.parse(d); } catch (e) { return; } }
    if (d && d.message) send({ kind: 'webchannel', detail: d });
  };
  window.addEventListener('WebChannelMessageToChrome', onChannel);
  document.addEventListener('WebChannelMessageToChrome', onChannel);
  window.__fvReply = function (id, messageId, command, data) {
    var detail = { id: id, message: { messageId: messageId, command: command, data: data } };
    window.dispatchEvent(new CustomEvent('WebChannelMessageToContent', { detail: detail }));
    document.dispatchEvent(new CustomEvent('WebChannelMessageToContent', { detail: detail }));
  };
})();
"""

// HTTPS pages of Mozilla's accounts service (and its content server).
private fun trustedFxaUrl(u: Uri): Boolean {
    if (u.scheme != "https") return false
    val host = u.host?.lowercase() ?: return false
    return host == "accounts.firefox.com" || host.endsWith(".accounts.firefox.com") ||
        host == "api.accounts.firefox.com" || host == "accounts.mozilla.org"
}

private const val PROXY_APPLY_WAIT_MS = 3_000L

private class FxaChannel(private val view: WebView, private val onSession: (String, String) -> Unit) {
    // Whether the page in the view now is Mozilla's (set by the client on
    // each page): messages from any other page are ignored.
    @Volatile
    var trusted = false

    @Volatile
    private var token = ""
    private val tokenPattern = Regex("^[0-9a-f]{64}$")

    @JavascriptInterface
    fun postMessage(raw: String) {
        if (!trusted) return
        val m = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (m.optString("kind") != "webchannel") return
        val detail = m.optJSONObject("detail") ?: return
        val id = detail.optString("id")
        val message = detail.optJSONObject("message") ?: return
        val command = message.optString("command")
        val messageId = message.opt("messageId")
        when (command) {
            "fxaccounts:fxa_status" -> reply(id, messageId, command, JSONObject().put("capabilities", JSONObject()).put("signedInUser", JSONObject.NULL))
            "fxaccounts:can_link_account" -> reply(id, messageId, command, JSONObject().put("ok", true))
            "fxaccounts:login", "fxaccounts:oauth_login" -> {
                val data = message.optJSONObject("data") ?: return
                val t = data.optString("sessionToken").ifEmpty { data.optString("token") }
                if (!tokenPattern.matches(t) || t == token) return
                token = t
                onSession(data.optString("email"), t)
            }
        }
    }

    private fun reply(id: String, messageId: Any?, command: String, data: JSONObject) {
        val mid = when (messageId) {
            null, JSONObject.NULL -> "null"
            is String -> JSONObject.quote(messageId)
            else -> messageId.toString()
        }
        val js = "window.__fvReply(${JSONObject.quote(id)}, $mid, ${JSONObject.quote(command)}, $data)"
        view.post { view.evaluateJavascript(js, null) }
    }
}
