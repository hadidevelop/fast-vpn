package com.hark.vpn.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.hark.vpn.BuildConfig
import com.hark.vpn.MozAccount
import com.hark.vpn.R
import com.hark.vpn.SettingsSnapshot
import com.hark.vpn.ThemeMode

@Composable
fun SettingsScreen(
    settings: SettingsSnapshot,
    accounts: List<MozAccount>,
    armanAvailable: Boolean,
    onBack: () -> Unit,
    onTheme: (ThemeMode) -> Unit,
    onSaveSub: (String) -> Unit,
    onRefreshSub: () -> Unit,
    onImport: (String) -> Unit,
    onClearCustom: () -> Unit,
    onBypass: (Boolean) -> Unit,
    onFragment: (Boolean) -> Unit,
    onAddAccount: () -> Unit,
    onRemoveAccount: (String) -> Unit,
    onRefreshAccount: (String) -> Unit,
    onActivateAccount: (String) -> Unit,
) {
    val extra = LocalExtra.current
    val context = LocalContext.current
    Column(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(extra.bgTop, extra.bgBottom)))
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) }
            Text(stringResource(R.string.settings), style = MaterialTheme.typography.titleLarge)
        }
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Section(stringResource(R.string.appearance)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(ThemeMode.SYSTEM to R.string.theme_system, ThemeMode.LIGHT to R.string.theme_light, ThemeMode.DARK to R.string.theme_dark)
                        .forEach { (m, res) ->
                            val sel = settings.theme == m
                            Text(
                                stringResource(res),
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh)
                                    .clickable { onTheme(m) }
                                    .padding(vertical = 12.dp),
                                color = if (sel) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                style = MaterialTheme.typography.labelLarge,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                        }
                }
            }

            if (armanAvailable) {
                Section(stringResource(R.string.accounts_section)) {
                    if (accounts.isEmpty()) {
                        Text(stringResource(R.string.no_accounts), color = extra.muted, style = MaterialTheme.typography.bodyMedium)
                    }
                    accounts.forEach { a -> AccountRow(a, onRemoveAccount, onRefreshAccount, onActivateAccount) }
                    FilledTonalButton(onClick = onAddAccount, shape = RoundedCornerShape(14.dp)) {
                        Icon(Icons.Filled.Add, null)
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.add_account))
                    }
                }
            }

            Section(stringResource(R.string.vless_section)) {
                var url by rememberSaveable(settings.subUrl) { mutableStateOf(settings.subUrl) }
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(
                        url, { url = it }, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.sub_url)) },
                        singleLine = true, shape = RoundedCornerShape(14.dp),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onSaveSub(url) }, shape = RoundedCornerShape(14.dp), enabled = url != settings.subUrl) {
                        Text(stringResource(R.string.save))
                    }
                    FilledTonalButton(onClick = onRefreshSub, shape = RoundedCornerShape(14.dp)) {
                        Icon(Icons.Filled.Refresh, null)
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.refresh_list))
                    }
                }
                var paste by rememberSaveable { mutableStateOf("") }
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(
                        paste, { paste = it }, Modifier.fillMaxWidth().animateContentSize(),
                        label = { Text(stringResource(R.string.paste_links)) },
                        maxLines = 4, shape = RoundedCornerShape(14.dp),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = { onImport(paste); paste = "" }, enabled = paste.isNotBlank(), shape = RoundedCornerShape(14.dp),
                    ) { Text(stringResource(R.string.add)) }
                    FilledTonalButton(onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        onImport(cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty())
                    }, shape = RoundedCornerShape(14.dp)) { Text(stringResource(R.string.import_clipboard)) }
                }
                AnimatedVisibility(settings.customLinks.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.my_servers, settings.customLinks.size), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = onClearCustom) { Text(stringResource(R.string.clear_all), color = MaterialTheme.colorScheme.error) }
                    }
                }
            }

            Section(stringResource(R.string.routing_section)) {
                ToggleRow(stringResource(R.string.bypass_iran), stringResource(R.string.bypass_iran_hint), settings.bypassIran, onBypass)
                ToggleRow(stringResource(R.string.fragment), stringResource(R.string.fragment_hint), settings.fragment, onFragment)
            }

            Section(stringResource(R.string.about)) {
                Text(stringResource(R.string.version, BuildConfig.VERSION_NAME), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.credits), style = MaterialTheme.typography.bodySmall, color = extra.muted)
                Text(stringResource(R.string.license), style = MaterialTheme.typography.bodySmall, color = extra.muted)
                TextButton(onClick = {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/armanlife/arman-vpn-client")))
                }) { Text(stringResource(R.string.open_source)) }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    val extra = LocalExtra.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(extra.card)
            .border(1.dp, extra.cardBorder, RoundedCornerShape(24.dp))
            .padding(16.dp)
            .animateContentSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        content()
    }
}

@Composable
private fun ToggleRow(title: String, hint: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable { onChange(!value) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
        }
        Switch(checked = value, onCheckedChange = onChange)
    }
}

@Composable
private fun AccountRow(a: MozAccount, onRemove: (String) -> Unit, onRefresh: (String) -> Unit, onActivate: (String) -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable { if (!a.active) onActivate(a.id) }
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.AccountCircle, null, tint = if (a.active) Brand.Green else LocalExtra.current.muted)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(a.email, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(
                        if (a.active) stringResource(R.string.active) else null,
                        when (a.status) {
                            "ready", "active" -> stringResource(R.string.acc_ready)
                            "reauth_required" -> stringResource(R.string.acc_needs_signin)
                            "reserved", "quota_exhausted" -> stringResource(R.string.acc_waiting)
                            else -> a.status
                        },
                        when {
                            a.limit < 0 -> stringResource(R.string.quota_unlimited)
                            a.limit > 0 -> stringResource(R.string.quota_of, Format.bytes(a.used), Format.bytes(a.limit))
                            else -> null
                        },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall, color = LocalExtra.current.muted,
                )
            }
            IconButton(onClick = { onRefresh(a.id) }) { Icon(Icons.Filled.Refresh, stringResource(R.string.refresh_quota)) }
            IconButton(onClick = { if (confirm) onRemove(a.id) else confirm = true }) {
                Icon(Icons.Filled.Delete, stringResource(R.string.remove), tint = if (confirm) MaterialTheme.colorScheme.error else LocalExtra.current.muted)
            }
        }
    }
}
