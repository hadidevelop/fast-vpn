package com.fastvpn.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastvpn.app.R
import com.fastvpn.app.SplitMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Split tunnel: which apps use the VPN. Saved when leaving the screen.
@Composable
fun AppPickerScreen(vm: MainViewModel, onBack: () -> Unit) {
    val extra = LocalExtra.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val apps by vm.apps.collectAsStateWithLifecycle()
    var mode by rememberSaveable { mutableStateOf(settings.splitMode) }
    var chosen by rememberSaveable { mutableStateOf(settings.splitApps.toList()) }
    var showSystem by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(Unit) { vm.loadApps() }
    val latestMode = rememberUpdated(mode)
    val latestChosen = rememberUpdated(chosen)
    DisposableEffect(Unit) {
        onDispose { vm.setSplit(latestMode.value, latestChosen.value.toSet()) }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(extra.bgTop, extra.bgBottom)))
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Sym(Ic.back, description = stringResource(R.string.back)) }
            Text(stringResource(R.string.split_tunnel), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (chosen.isNotEmpty()) TextButton(onClick = { chosen = emptyList() }) { Text(stringResource(R.string.clear)) }
        }
        Column(Modifier.padding(horizontal = 16.dp)) {
            Choices(
                listOf(
                    SplitMode.OFF to stringResource(R.string.split_off),
                    SplitMode.EXCLUDE to stringResource(R.string.split_exclude),
                    SplitMode.ONLY to stringResource(R.string.split_only),
                ),
                mode, { mode = it },
            )
        }
        if (mode != SplitMode.OFF) {
            val visible = apps.filter { (showSystem || !it.system || it.pkg in chosen) && (query.isBlank() || it.label.contains(query.trim(), true) || it.pkg.contains(query.trim(), true)) }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
                item {
                    OutlinedTextField(
                        query, { query = it }, Modifier.fillMaxWidth(),
                        placeholder = { Text(stringResource(R.string.search)) },
                        leadingIcon = { Sym(Ic.search, size = 20.dp) },
                        singleLine = true, shape = RoundedCornerShape(16.dp),
                    )
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.show_system_apps) + "  ·  " + stringResource(R.string.apps_selected_n, chosen.size),
                            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
                        )
                        Switch(showSystem, { showSystem = it })
                    }
                    if (apps.isEmpty()) {
                        Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    }
                }
                items(visible, key = { it.pkg }) { a ->
                    val on = a.pkg in chosen
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { chosen = if (on) chosen - a.pkg else chosen + a.pkg }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppIcon(a.pkg)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(a.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(a.pkg, style = MaterialTheme.typography.bodySmall, color = extra.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Checkbox(on, { chosen = if (on) chosen - a.pkg else chosen + a.pkg })
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun <T> rememberUpdated(value: T) = androidx.compose.runtime.rememberUpdatedState(value)

@Composable
private fun AppIcon(pkg: String) {
    val context = LocalContext.current
    val icon by produceState<ImageBitmap?>(null, pkg) {
        value = withContext(Dispatchers.IO) {
            runCatching { context.packageManager.getApplicationIcon(pkg).toBitmap(96, 96).asImageBitmap() }.getOrNull()
        }
    }
    val bmp = icon
    if (bmp != null) Image(bmp, null, Modifier.size(40.dp)) else Box(Modifier.size(40.dp))
}
