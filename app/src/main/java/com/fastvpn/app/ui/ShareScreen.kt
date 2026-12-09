package com.fastvpn.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastvpn.app.R
import com.fastvpn.app.Status
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

@Composable
fun ShareScreen(vm: MainViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val core by vm.core.collectAsStateWithLifecycle()
    val busy by vm.shareBusy.collectAsStateWithLifecycle()
    val vpn by vm.vpn.collectAsStateWithLifecycle()
    val addresses by vm.shareAddresses.collectAsStateWithLifecycle()
    val share = core?.share
    val on = share?.on == true

    var port by rememberSaveable { mutableStateOf(settings.sharePort.toString()) }
    var user by rememberSaveable { mutableStateOf(settings.shareUser) }
    var pass by rememberSaveable { mutableStateOf(settings.sharePass) }
    var showPass by rememberSaveable { mutableStateOf(false) }
    var warnOpen by rememberSaveable { mutableStateOf(false) }
    val portNum = port.toIntOrNull()?.takeIf { it in 1025..65535 }

    Page(stringResource(R.string.sharing), onBack) {
        Text(stringResource(R.string.sharing_hint), style = MaterialTheme.typography.bodyMedium, color = LocalExtra.current.muted)
        Spacer(Modifier.height(12.dp))
        Card {
            SwitchRow(
                Ic.hotspot, stringResource(R.string.sharing_on), stringResource(R.string.sharing_both), on,
                enabled = !busy && portNum != null && (on || vpn.status == Status.CONNECTED),
            ) { want ->
                // No login: only after the warning, once.
                if (want && (user.isBlank() || pass.isEmpty()) && !settings.shareOpen) {
                    warnOpen = true
                } else {
                    vm.setShare(want, portNum ?: settings.sharePort, user.trim(), pass)
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (vpn.status != Status.CONNECTED && !on) {
            Spacer(Modifier.height(10.dp))
            Hint(Ic.info, stringResource(R.string.sharing_needs_vpn))
        } else if (addresses.isEmpty() && !on) {
            Spacer(Modifier.height(10.dp))
            Hint(Ic.wifi, stringResource(R.string.sharing_no_wifi))
        }

        SectionTitle(stringResource(R.string.settings))
        Card {
            Column(Modifier.padding(16.dp)) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Column {
                        OutlinedTextField(
                            port, { v -> port = v.filter { it.isDigit() }.take(5) }, Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.sharing_port)) }, singleLine = true, enabled = !on,
                            isError = portNum == null, shape = RoundedCornerShape(14.dp),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            user, { user = it.take(64) }, Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.sharing_user)) }, singleLine = true, enabled = !on,
                            shape = RoundedCornerShape(14.dp),
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            pass, { pass = it.take(64) }, Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.sharing_pass)) }, singleLine = true, enabled = !on,
                            shape = RoundedCornerShape(14.dp),
                            visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            trailingIcon = {
                                IconButton(onClick = { showPass = !showPass }) {
                                    Sym(
                                        if (showPass) Ic.hidden else Ic.visible,
                                        description = stringResource(if (showPass) R.string.si_hide_password else R.string.si_show_password),
                                    )
                                }
                            },
                        )
                        Spacer(Modifier.height(8.dp))
                        // A fresh random login, for when the old one was shared too widely.
                        androidx.compose.material3.OutlinedButton(
                            onClick = {
                                val (u, p) = com.fastvpn.app.ShareLogin.random()
                                user = u
                                pass = p
                                showPass = true
                            },
                            enabled = !on, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) { Text(stringResource(R.string.sharing_new_login)) }
                    }
                }
            }
        }

        AnimatedVisibility(
            on,
            enter = scaleIn(spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessLow), initialScale = 0.9f) + fadeIn(),
            exit = scaleOut() + fadeOut(),
        ) {
            Column {
                val listening = share?.listening.orEmpty().ifEmpty { addresses.map { "$it:${share?.port ?: settings.sharePort}" } }
                SectionTitle(stringResource(R.string.sharing_addresses))
                Card {
                    listening.forEach { addr ->
                        Row2(Ic.wifi, "\u2066$addr\u2069", null, onClick = { copy(context, addr) }) {
                            Sym(Ic.copy, tint = LocalExtra.current.muted, size = 20.dp, description = stringResource(R.string.copy))
                        }
                    }
                    if ((share?.clients ?: 0) > 0) Row2(Ic.apps, stringResource(R.string.sharing_clients, share?.clients ?: 0))
                    if ((share?.blocked ?: 0) > 0) Row2(Ic.warning, stringResource(R.string.sharing_blocked, share?.blocked ?: 0))
                }
                val first = listening.firstOrNull()
                if (first != null) {
                    SectionTitle(stringResource(R.string.sharing_qr))
                    val auth = if (settings.shareUser.isNotEmpty()) Uri.encode(settings.shareUser) + ":" + Uri.encode(settings.sharePass) + "@" else ""
                    QrCode("socks5://$auth$first")
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    if (warnOpen) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { warnOpen = false },
            icon = { Sym(Ic.warning, tint = Brand.Amber) },
            title = { Text(stringResource(R.string.sharing_open_title)) },
            text = { Text(stringResource(R.string.sharing_open_body)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    warnOpen = false
                    com.fastvpn.app.AppSettings.setShareOpen(true)
                    vm.setShare(true, portNum ?: settings.sharePort, "", "")
                }) { Text(stringResource(R.string.sharing_open_ok)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = {
                    warnOpen = false
                    val (u, p) = com.fastvpn.app.ShareLogin.random()
                    user = u
                    pass = p
                    showPass = true
                }) { Text(stringResource(R.string.sharing_new_login)) }
            },
        )
    }
}

private fun copy(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("proxy", text))
    Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
}

@Composable
private fun QrCode(text: String) {
    val bmp = remember(text) { runCatching { qrBitmap(text) }.getOrNull() } ?: return
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(Color.White)
                .padding(12.dp),
        ) {
            Image(bmp.asImageBitmap(), null, Modifier.size(220.dp), filterQuality = FilterQuality.None)
        }
    }
    Spacer(Modifier.width(1.dp))
}

private fun qrBitmap(text: String): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 1))
    val w = m.width
    val h = m.height
    val px = IntArray(w * h) { i -> if (m.get(i % w, i / w)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
}
