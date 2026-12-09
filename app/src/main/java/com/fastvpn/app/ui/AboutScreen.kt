package com.fastvpn.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastvpn.app.BuildConfig
import com.fastvpn.app.Config
import com.fastvpn.app.R
import java.text.DateFormat
import java.util.Date

@Composable
fun AboutScreen(vm: MainViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val crash by vm.crash.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.loadCrash() }
    Page(stringResource(R.string.about), onBack) {
        val pop = remember { Animatable(0.6f) }
        LaunchedEffect(Unit) { pop.animateTo(1f, spring(dampingRatio = 0.5f, stiffness = Spring.StiffnessLow)) }
        Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Image(
                painterResource(R.drawable.logo), null,
                Modifier.size(88.dp).graphicsLayer { scaleX = pop.value; scaleY = pop.value },
            )
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.version, BuildConfig.VERSION_NAME), style = MaterialTheme.typography.bodyMedium, color = LocalExtra.current.muted)
            Spacer(Modifier.height(10.dp))
            Text(
                stringResource(R.string.about_body), style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
        Card {
            NavRow(Ic.code, stringResource(R.string.source_code), stringResource(R.string.source_code_hint)) {
                context.openUrl(Config.SOURCE_URL)
            }
        }
        // The core's last crash, to read, copy or send to the developer.
        SectionTitle(stringResource(R.string.crash_section))
        Card {
            val report = crash
            if (report == null) {
                Row2(Ic.checkCircle, stringResource(R.string.crash_none))
            } else {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text(
                        stringResource(R.string.crash_at, DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(report.at))),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Spacer(Modifier.height(8.dp))
                    SelectionContainer {
                        // A report reads left to right in Persian too.
                        Text(
                            "\u2066" + report.text.take(4000) + "\u2069",
                            style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
                            modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.crash_hint), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                    Spacer(Modifier.height(10.dp))
                    val shareTitle = stringResource(R.string.crash_section)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val send = Intent(Intent.ACTION_SEND)
                                    .setType("text/plain")
                                    .putExtra(Intent.EXTRA_SUBJECT, "Fast VPN " + BuildConfig.VERSION_NAME + " — core crash")
                                    .putExtra(Intent.EXTRA_TEXT, report.text)
                                runCatching { context.startActivity(Intent.createChooser(send, shareTitle).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.crash_share)) }
                        OutlinedButton(onClick = vm::clearCrash, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.crash_clear)) }
                    }
                }
            }
        }
        SectionTitle(stringResource(R.string.licenses))
        Card {
            Row2(Ic.info, stringResource(R.string.lic_app))
            Row2(Ic.globe, stringResource(R.string.lic_flags))
            Row2(Ic.apps, stringResource(R.string.lic_icons))
            Row2(Ic.language, stringResource(R.string.lic_font))
            Row2(Ic.qr, stringResource(R.string.lic_zxing))
            Row2(Ic.vpnKey, stringResource(R.string.lic_wireguard))
            Row2(Ic.servers, stringResource(R.string.lic_gvisor))
        }
        Spacer(Modifier.height(24.dp))
    }
}
