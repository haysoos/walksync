package com.hiddenoutlier.walksync.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.DirectionsWalk
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Switch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.hiddenoutlier.walksync.ble.BlePermissions
import com.hiddenoutlier.walksync.ble.LinkState
import com.hiddenoutlier.walksync.ble.TreadmillLink
import com.hiddenoutlier.walksync.core.Csv
import com.hiddenoutlier.walksync.core.CsvRow
import com.hiddenoutlier.walksync.core.Fmt
import com.hiddenoutlier.walksync.core.Units
import com.hiddenoutlier.walksync.data.Prefs
import com.hiddenoutlier.walksync.data.SaveStatus
import com.hiddenoutlier.walksync.data.WalkEntity
import com.hiddenoutlier.walksync.data.WalkRepo
import com.hiddenoutlier.walksync.health.HealthWriter
import com.hiddenoutlier.walksync.service.Live
import com.hiddenoutlier.walksync.service.RecordingService
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

private enum class Tab(val label: String, val icon: ImageVector) {
    CONNECT("Connect", Icons.Filled.Bluetooth),
    WALK("Walk", Icons.Filled.DirectionsWalk),
    BELT("Belt", Icons.Filled.Speed),
    HISTORY("History", Icons.Filled.History),
    SETTINGS("Settings", Icons.Filled.Settings),
}

@Composable
fun App() {
    var tab by rememberSaveable { mutableStateOf(Tab.CONNECT) }
    Scaffold(bottomBar = {
        NavigationBar {
            Tab.entries.forEach { t ->
                NavigationBarItem(selected = tab == t, onClick = { tab = t },
                    icon = { Icon(t.icon, null) }, label = { Text(t.label) })
            }
        }
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                when (tab) {
                    Tab.CONNECT -> ConnectScreen(onTracking = { tab = Tab.WALK })
                    Tab.WALK -> WalkScreen()
                    Tab.BELT -> BeltScreen(onOpenSettings = { tab = Tab.SETTINGS })
                    Tab.HISTORY -> HistoryScreen()
                    Tab.SETTINGS -> SettingsScreen()
                }
            }
            ConnectionLostOverlay()
        }
    }
}

// ---------- Connect ----------

@Composable
private fun ConnectScreen(onTracking: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs.get(ctx) }
    val device by prefs.device.collectAsState()
    val running by Live.running.collectAsState()
    val link by Live.link.collectAsState()
    var blePermsOk by remember { mutableStateOf(BlePermissions.granted(ctx)) }
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { blePermsOk = BlePermissions.granted(ctx); refresh++; onPauseOrDispose {} }

    val askBle = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        blePermsOk = BlePermissions.granted(ctx)
    }
    val blePerms = BlePermissions.required + if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()

    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Treadmill", style = MaterialTheme.typography.headlineSmall)
        Text("Close KS Fit first: the treadmill accepts only one Bluetooth connection at a time.",
            style = MaterialTheme.typography.bodyMedium)

        if (!blePermsOk) {
            InfoCard("Bluetooth permission needed",
                if (Build.VERSION.SDK_INT >= 31) "To find and connect to the treadmill. The app does not use your location."
                else "Android ${Build.VERSION.RELEASE} only lets apps scan for Bluetooth devices with the Location permission. The app never reads or stores your location.") {
                Button(onClick = { askBle.launch(blePerms) }) { Text("Allow") }
            }
        } else if (device == null) {
            FindTreadmill(onPicked = { addr, name ->
                prefs.remember(addr, name)
                RecordingService.start(ctx)
                onTracking()
            })
        } else {
            val (_, name) = device!!
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(name, style = MaterialTheme.typography.titleMedium)
                    Text(statusText(running, link), style = MaterialTheme.typography.bodyLarge)
                    if (link == LinkState.BluetoothOff) {
                        val enable = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {}
                        OutlinedButton(onClick = { enable.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }) { Text("Turn on Bluetooth") }
                    }
                    if (link == LinkState.LocationOff) {
                        OutlinedButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }) {
                            Text("Turn on Location (needed for Bluetooth scanning on this Android version)")
                        }
                    }
                    if (running) OutlinedButton(onClick = { RecordingService.stop(ctx) }) { Text("Stop tracking") }
                    else Button(onClick = { RecordingService.start(ctx) }) { Text("Start tracking") }
                    Text(if (Prefs.get(ctx).control.collectAsState().value) "Tracking stays on in the background and records each walk when the belt moves. Belt control is on: use the Belt tab."
                        else "Tracking stays on in the background and records each walk when the belt moves. It never controls the belt.",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        HealthConnectCard(refresh)
    }
}

private fun statusText(running: Boolean, link: LinkState): String = if (!running) "Not tracking" else when (link) {
    LinkState.Connected -> "Connected"
    LinkState.Connecting -> "Connecting…"
    LinkState.Searching -> "Looking for the treadmill… (switch it on)"
    is LinkState.Retrying -> "Not found, trying again in ${link.inSeconds} s"
    LinkState.BluetoothOff -> "Bluetooth is off"
    LinkState.LocationOff -> "Location is off"
    LinkState.NeedsPermission -> "Bluetooth permission needed"
    LinkState.Stopped -> "Starting…"
}

@Composable
private fun FindTreadmill(onPicked: (String, String) -> Unit) {
    val ctx = LocalContext.current
    val link = remember { TreadmillLink(ctx) {} }
    val found by link.found.collectAsState()
    val state by link.state.collectAsState()
    var scanning by remember { mutableStateOf(false) }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { link.close() } }
    LaunchedEffect(Unit) { scanning = link.discover() }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Find your treadmill", style = MaterialTheme.typography.titleMedium)
            when (state) {
                LinkState.BluetoothOff -> Text("Turn on Bluetooth, then search again.")
                LinkState.LocationOff -> Text("Turn on Location: Android ${Build.VERSION.RELEASE} needs it for Bluetooth scanning.")
                else -> Text(if (found.isEmpty()) "Switch the treadmill on. Searching…" else "Tap your treadmill:")
            }
            found.forEach { f ->
                Row(Modifier.fillMaxWidth().clickable { link.stopDiscovery(); onPicked(f.address, f.name) }.padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(f.name, style = MaterialTheme.typography.bodyLarge)
                        Text("Signal ${f.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                    }
                }
                HorizontalDivider()
            }
            OutlinedButton(onClick = { scanning = link.discover() }) { Text("Search again") }
        }
    }
}

@Composable
private fun HealthConnectCard(refresh: Int) {
    val ctx = LocalContext.current
    val writer = remember { HealthWriter(ctx) }
    val scope = rememberCoroutineScope()
    var availability by remember { mutableStateOf(writer.availability()) }
    var granted by remember { mutableStateOf<Boolean?>(null) }
    val ask = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { got ->
        granted = got.containsAll(HealthWriter.PERMISSIONS)
        if (granted == true) scope.launch { WalkRepo.get(ctx).retryUnsaved() }
    }
    LaunchedEffect(refresh) {
        availability = writer.availability()
        granted = runCatching { writer.grantedAll() }.getOrDefault(false)
    }
    when (availability) {
        HealthWriter.Availability.NotSupported -> InfoCard("Health Connect isn't available",
            "This phone can't run Health Connect. Walks are still kept in the app's History and can be exported to CSV.")
        HealthWriter.Availability.NeedsInstallOrUpdate -> InfoCard("Set up Health Connect",
            "On Android 13 and lower, Health Connect is an app from the Play Store. Install or update it, then come back here.") {
            Button(onClick = {
                val uri = Uri.parse("market://details?id=com.google.android.apps.healthdata&url=healthconnect%3A%2F%2Fonboarding")
                ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage("com.android.vending"))
            }) { Text("Open Play Store") }
        }
        HealthWriter.Availability.Ready -> if (granted == false) InfoCard("Allow saving to Health Connect",
            "Walk Sync asks to write steps, distance and exercise sessions. It never reads your health data.") {
            Button(onClick = { ask.launch(HealthWriter.PERMISSIONS) }) { Text("Allow") }
        } else if (granted == true) {
            Text("✓ Health Connect: allowed to save steps, distance and walks", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

// ---------- Live walk ----------

@Composable
private fun WalkScreen() {
    val ctx = LocalContext.current
    val walk by Live.walk.collectAsState()
    val link by Live.link.collectAsState()
    val running by Live.running.collectAsState()
    val speed by Live.speedKmh.collectAsState()
    val units by Prefs.get(ctx).units.collectAsState()
    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(when {
            walk != null -> "Walking"
            !running -> "Not tracking: start it on the Connect tab"
            link == LinkState.Connected -> "Connected. Start the belt with its remote."
            else -> statusText(running, link)
        }, style = MaterialTheme.typography.titleMedium)
        val t = walk?.totals
        Text("${t?.steps ?: 0}", fontSize = 72.sp, fontWeight = FontWeight.Bold)
        Text("steps (counted by the treadmill)", style = MaterialTheme.typography.bodyMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            Stat("Time", Fmt.duration(t?.elapsedS ?: 0))
            Stat("Distance", Fmt.distance(t?.distanceM ?: 0, units))
            Stat("Speed", Fmt.speed(if (link == LinkState.Connected) speed else 0.0, units))
        }
        if (walk != null) Text("Saved on the phone as you walk. It goes to Health Connect when the belt has been stopped for ${Prefs.get(ctx).endAfterMin.collectAsState().value} min.",
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleLarge)
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}

// ---------- History ----------

@Composable
private fun HistoryScreen() {
    val ctx = LocalContext.current
    val repo = remember { WalkRepo.get(ctx) }
    val walks by repo.walks.collectAsState(initial = emptyList())
    val units by Prefs.get(ctx).units.collectAsState()
    val scope = rememberCoroutineScope()
    if (walks.isEmpty()) {
        Text("No walks yet.", Modifier.padding(24.dp))
        return
    }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        items(walks, key = { it.id }) { w ->
            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(w.startMs)),
                    style = MaterialTheme.typography.titleSmall)
                Text("${w.steps} steps · ${Fmt.distance(w.distanceM, units)} · ${Fmt.duration(w.treadmillSeconds)}")
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(onClick = {}, label = { Text(statusLabel(w.status)) })
                    if (w.status == SaveStatus.FAILED || w.status == SaveStatus.PENDING) {
                        TextButton(onClick = { scope.launch { repo.save(w.id) } }) { Text("Retry") }
                    }
                }
                w.error?.takeIf { w.status == SaveStatus.FAILED }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            HorizontalDivider()
        }
    }
}

private fun statusLabel(s: SaveStatus) = when (s) {
    SaveStatus.RECORDING -> "Recording"
    SaveStatus.PENDING -> "Pending"
    SaveStatus.SAVED -> "Saved to Health Connect"
    SaveStatus.FAILED -> "Failed"
    SaveStatus.NO_STEPS -> "No steps (not saved)"
}

// ---------- Settings ----------

@Composable
private fun SettingsScreen() {
    val ctx = LocalContext.current
    val prefs = remember { Prefs.get(ctx) }
    val repo = remember { WalkRepo.get(ctx) }
    val units by prefs.units.collectAsState()
    val endAfter by prefs.endAfterMin.collectAsState()
    val device by prefs.device.collectAsState()
    val scope = rememberCoroutineScope()
    var confirmDelete by remember { mutableStateOf(false) }
    var batteryOk by remember { mutableStateOf(ignoringBatteryOptimizations(ctx)) }
    LifecycleResumeEffect(Unit) { batteryOk = ignoringBatteryOptimizations(ctx); onPauseOrDispose {} }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) scope.launch {
            val csv = Csv.export(repo.all().map { CsvRow(it.id, it.startMs, it.endMs, it.steps, it.distanceM, it.treadmillSeconds, it.status.name) })
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(csv.toByteArray()) }
        }
    }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Section("Units") {
            SingleChoiceSegmentedButtonRow {
                Units.entries.forEachIndexed { i, u ->
                    SegmentedButton(selected = units == u, onClick = { prefs.setUnits(u) },
                        shape = SegmentedButtonDefaults.itemShape(i, Units.entries.size)) { Text(if (u == Units.KM) "Kilometres" else "Miles") }
                }
            }
        }
        Section("End a walk after the belt stops for $endAfter min") {
            Slider(value = endAfter.toFloat(), onValueChange = { prefs.setEndAfterMin(it.toInt()) }, valueRange = 1f..10f, steps = 8)
            Text("Takes effect the next time tracking starts.", style = MaterialTheme.typography.bodySmall)
        }
        BeltControlSection(prefs)
        Section("Background recording") {
            Text(if (batteryOk) "✓ Battery optimization is off for Walk Sync."
                else "To keep recording with the screen locked, set Walk Sync's battery use to Unrestricted: Settings › Apps › Walk Sync › App battery usage › Unrestricted.")
            if (!batteryOk) OutlinedButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }) { Text("Open battery settings") }
        }
        Section("Permissions") {
            OutlinedButton(onClick = {
                ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
            }) { Text("App permissions") }
            OutlinedButton(onClick = { runCatching { ctx.startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)) } }) {
                Text("Health Connect settings")
            }
        }
        Section("Avoid counting a walk twice") {
            Text("Your phone or watch may also count steps during a treadmill walk. In Health Connect, open Data and access › Steps › Data sources and priority, and move Walk Sync to the top. Health Connect then uses Walk Sync's steps for the time you were on the treadmill. Do the same for Distance.",
                style = MaterialTheme.typography.bodyMedium)
        }
        Section("Data") {
            OutlinedButton(onClick = { export.launch("walks.csv") }) { Text("Export to CSV") }
            if (device != null) OutlinedButton(onClick = { RecordingService.stop(ctx); prefs.forget() }) { Text("Forget treadmill (${device!!.second})") }
            OutlinedButton(onClick = { confirmDelete = true }) { Text("Delete all data") }
        }
        Section("About") {
            Text("Belt control is off unless you switch it on above; then the app can only start, pause/stop and set the speed, never change a treadmill setting. No accounts, no internet, no analytics. Walks stay on this phone and in Health Connect.",
                style = MaterialTheme.typography.bodySmall)
        }
    }

    if (confirmDelete) {
        var alsoHc by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { confirmDelete = false },
            title = { Text("Delete all data?") },
            text = {
                Column {
                    Text("Removes every walk, the remembered treadmill and settings from this app.")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(alsoHc, { alsoHc = it })
                        Text("Also remove Walk Sync's walks from Health Connect")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    RecordingService.stop(ctx)
                    scope.launch { repo.deleteAll(alsoHc); prefs.clearAll() }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } })
    }
}

/** Rule 1: off by default; switched on only after reading and confirming the safety screen. */
@Composable
private fun BeltControlSection(prefs: Prefs) {
    val on by prefs.control.collectAsState()
    val maxMph by prefs.maxMph.collectAsState()
    var confirm by remember { mutableStateOf(false) }
    Section("Belt control") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Start, stop and change speed from the app", Modifier.weight(1f))
            Switch(checked = on, onCheckedChange = { if (it) confirm = true else prefs.setControl(false) })
        }
        if (on) {
            val top = maxMph ?: 4.0
            Text("Maximum speed: ${String.format(java.util.Locale.US, "%.1f", top)} mph" + if (maxMph == null) " (the treadmill's maximum)" else "")
            Slider(value = top.toFloat(), valueRange = 1f..4f, steps = 29,
                onValueChange = { v -> val r = Math.round(v * 10) / 10.0; prefs.setMaxMph(if (r >= 4.0) null else r) })
        }
    }
    if (confirm) {
        var ok by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { confirm = false },
            title = { Text("Before you turn on belt control") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("• If the phone loses Bluetooth, the app crashes or the battery dies, the belt keeps running. The app can't stop it then.")
                    Text("• Keep the WalkingPad remote within reach whenever the belt runs. It always works, with or without the app.")
                    Text("• Stop in the app pauses the belt (it slows to 0 in a few seconds), then ends the session.")
                    Text("• If the connection drops while the belt runs, the phone sounds an alarm: use the remote.")
                    Text("• Close KS Fit while using Walk Sync: the treadmill takes one connection at a time.")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(ok, { ok = it })
                        Text("I'll keep the remote within reach")
                    }
                }
            },
            confirmButton = { TextButton(enabled = ok, onClick = { confirm = false; prefs.setControl(true) }) { Text("Turn on") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
    }
}

private fun ignoringBatteryOptimizations(ctx: Context) =
    ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        content()
    }
}

@Composable
private fun InfoCard(title: String, body: String, action: (@Composable () -> Unit)? = null) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodyMedium)
            action?.invoke()
        }
    }
}
