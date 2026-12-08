package com.fastvpn.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastvpn.app.BuildConfig
import com.fastvpn.app.R
import com.fastvpn.app.UpdateState
import com.fastvpn.app.Updater

// Settings' "Updates" group: the auto-update switch, "Check for updates"
// with what the updater is doing, and the one-time install permission.
@Composable
fun UpdateSection() {
    val context = LocalContext.current
    val st by Updater.state.collectAsStateWithLifecycle()
    val auto by Updater.autoUpdate.collectAsStateWithLifecycle()
    var canInstall by remember { mutableStateOf(Updater.canInstall(context)) }
    // "Update ready" needs notifications on Android 13+; asked once when
    // auto-update is turned on, and nothing breaks without them.
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        canInstall = Updater.canInstall(context)
        // Back from Android's settings with the permission given: go on.
        if (canInstall && st is UpdateState.NeedsPermission) Updater.install(context)
    }

    val busy = st is UpdateState.Checking || st is UpdateState.Downloading ||
        st is UpdateState.Verifying || st is UpdateState.Installing
    val status = when (val s = st) {
        UpdateState.Idle -> stringResource(R.string.version, BuildConfig.VERSION_NAME)
        UpdateState.Checking -> stringResource(R.string.update_checking)
        UpdateState.UpToDate -> stringResource(R.string.update_up_to_date, BuildConfig.VERSION_NAME)
        is UpdateState.Available -> stringResource(R.string.update_available, s.release.version)
        is UpdateState.Downloading -> stringResource(
            R.string.update_downloading, s.release.version, Format.bytes(s.done), Format.bytes(s.total),
        )
        is UpdateState.Verifying -> stringResource(R.string.update_verifying)
        is UpdateState.Ready -> stringResource(R.string.update_ready, s.release.version)
        is UpdateState.NeedsPermission -> stringResource(R.string.update_permission_title)
        is UpdateState.Installing -> stringResource(R.string.update_installing)
        is UpdateState.NeedsConfirm -> stringResource(R.string.update_needs_confirm)
        is UpdateState.Failed -> stringResource(s.messageRes) + if (s.detail.isNotBlank()) " (${s.detail})" else ""
    }

    SectionTitle(stringResource(R.string.updates_section))
    Card {
        SwitchRow(Ic.sync, stringResource(R.string.auto_update), stringResource(R.string.auto_update_hint), auto) {
            Updater.setAutoUpdate(context, it)
            if (it && Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                runCatching { notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
            }
        }
        Row2(Ic.refresh, stringResource(R.string.check_updates), status, onClick = { if (!busy) Updater.check(context) }) {
            if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        }
        when (val s = st) {
            is UpdateState.Downloading -> Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                LinearProgressIndicator(
                    progress = { if (s.total > 0) (s.done.toFloat() / s.total).coerceIn(0f, 1f) else 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            is UpdateState.Available, is UpdateState.Ready -> {
                val version = (s as? UpdateState.Available)?.release?.version ?: (s as UpdateState.Ready).release.version
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    if (s is UpdateState.Ready && auto) {
                        Text(
                            stringResource(R.string.update_ready_hint),
                            style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    Button(onClick = { Updater.install(context) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.update_install, version))
                    }
                }
            }
            is UpdateState.NeedsConfirm -> Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Button(onClick = { Updater.confirm(context) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.update_confirm))
                }
            }
            is UpdateState.Failed -> if (s.retry) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    OutlinedButton(onClick = { Updater.retry(context) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.update_retry))
                    }
                }
            }
            else -> {}
        }
    }

    AnimatedVisibility(st is UpdateState.NeedsPermission) {
        Column {
            Spacer(Modifier.height(12.dp))
            GlassCard {
                Column(Modifier.padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Sym(Ic.shieldLock, tint = MaterialTheme.colorScheme.primary, size = 22.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(R.string.update_permission_title), style = MaterialTheme.typography.titleMedium)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.update_permission_body),
                        style = MaterialTheme.typography.bodyMedium, color = LocalExtra.current.muted,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { Updater.openInstallPermission(context) }, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.update_permission_open))
                        }
                        if (canInstall) {
                            OutlinedButton(onClick = { Updater.install(context) }) { Text(stringResource(R.string.update_confirm)) }
                        }
                    }
                }
            }
        }
    }
}
