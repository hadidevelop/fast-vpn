package com.fastvpn.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.fastvpn.app.BuildConfig
import com.fastvpn.app.Config
import com.fastvpn.app.R

@Composable
fun AboutScreen(onBack: () -> Unit) {
    val context = LocalContext.current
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
