package com.sebialex.agent.ui.scanner

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sebialex.agent.obd.elm327.Elm327Device
import com.sebialex.agent.ui.theme.Palette
import com.sebialex.agent.ui.theme.themeBackdrop
import kotlinx.coroutines.launch

/**
 * The live OBD scanner. Connection + polling live in [ScannerViewModel]; the "Diagnose & Fix"
 * button builds the deterministic snapshot and hands its prompt to the chat
 * ([onDiagnose] -> ChatViewModel.send, so the app's normal online/offline AI takes over).
 */
@Composable
fun ScannerScreen(
    vm: ScannerViewModel,
    onBack: () -> Unit,
    onDiagnose: (prompt: String) -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var diagnosing by remember { mutableStateOf(false) }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // Bluetooth is what the scanner needs; a denied location grant must not block it.
        val btOk = it[Manifest.permission.BLUETOOTH_SCAN] == true && it[Manifest.permission.BLUETOOTH_CONNECT] == true
        if (btOk) vm.scanForDevices()
    }
    LaunchedEffect(Unit) {
        // Fine location is needed for the GPS side of car tools (wheelspin detection,
        // trip journal, car_location/car_weather): one dialog covers everything.
        permissions.launch(
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ),
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .themeBackdrop()
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            com.sebialex.agent.ui.components.QuietIconButton(
                com.sebialex.agent.R.drawable.ic_back,
                "Back",
                onClick = onBack,
            )
            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                Text("Car scanner", style = MaterialTheme.typography.titleSmall, color = Palette.TextPrimary)
                Text(
                    state.status,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (state.lastError != null) Palette.Warning else Palette.TextTertiary,
                )
            }
        }

        state.lastError?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Warning,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        ProfileRow(vm)

        if (!state.connected) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("Scan for adapters", enabled = !state.busy) { vm.scanForDevices() }
                if (state.connectedDevice != null) {
                    Pill("Disconnect", enabled = true) { vm.disconnect() }
                }
            }
            state.foundDevices.forEach { device -> DeviceRow(device) { vm.connect(device) } }
            if (state.foundDevices.isEmpty() && !state.busy) {
                Text(
                    "Plug the ELM327 adapter into the car, turn the ignition on, then scan. " +
                        "BLE adapters appear by name; classic ones must be paired in Android settings first.",
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextTertiary,
                )
            }
        } else {
            state.batteryVoltage?.let {
                Text("Adapter voltage: %.1f V".format(it), style = MaterialTheme.typography.labelSmall, color = Palette.TextTertiary)
            }
            state.operatingState?.let {
                Label("State: $it")
            }
            if (state.tripRecording) {
                SectionCard {
                    Text("Recording trip", style = MaterialTheme.typography.labelLarge, color = Palette.TextPrimary)
                    state.tripLive?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
                    }
                    Text(
                        buildString {
                            state.gpsSpeedKmh?.let { append("GPS ${it.toInt()} km/h") }
                            append(if (state.charging) " · charging (full power)" else " · on battery (eco mode)")
                        }.trimStart(),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextTertiary,
                    )
                }
            }
            if (state.readings.isNotEmpty()) {
                SectionCard {
                    Text("Live data", style = MaterialTheme.typography.labelLarge, color = Palette.TextPrimary)
                    state.readings.forEach { (id, text) ->
                        Text(
                            text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = bandColor(state.bands[id]),
                            modifier = Modifier.padding(vertical = 2.dp),
                        )
                    }
                    Text(
                        "green = healthy, amber = questionable, red = critical (engine may still run fine)",
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextTertiary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            if (state.anomalies.isNotEmpty()) {
                SectionCard {
                    Text("Anomalies", style = MaterialTheme.typography.labelLarge, color = Palette.TextPrimary)
                    state.anomalies.forEach {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.Warning, modifier = Modifier.padding(top = 2.dp))
                    }
                }
            }
            if (state.dtcs.isNotEmpty()) {
                SectionCard {
                    Text("Fault codes", style = MaterialTheme.typography.labelLarge, color = Palette.TextPrimary)
                    state.dtcs.forEach { dtc ->
                        Text(
                            "${dtc.code} (${dtc.status.name.lowercase()})",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.Danger,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    state.dtcs.mapNotNull { com.sebialex.agent.obd.diag.FixGuides.guideFor(it.code) }.forEach { guide ->
                        Text(
                            "How to fix: ${guide.title}",
                            style = MaterialTheme.typography.labelMedium,
                            color = Palette.TextPrimary,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        Text(guide.meaning, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
                        guide.steps.forEachIndexed { i, step ->
                            Text(
                                "${i + 1}. $step",
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextSecondary,
                            )
                        }
                        Text(
                            "Verify: " + guide.verify.joinToString("; "),
                            style = MaterialTheme.typography.labelSmall,
                            color = Palette.TextTertiary,
                        )
                    }
                }
            }
            state.freezeFrame?.let { frame ->
                SectionCard {
                    Text("Freeze frame", style = MaterialTheme.typography.labelLarge, color = Palette.TextPrimary)
                    Text(
                        frame.describe(),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextSecondary,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill(if (state.polling) "Pause live data" else "Resume live data", enabled = true) {
                    if (state.polling) vm.stopPolling() else vm.startPolling()
                }
                Pill("Read fault codes", enabled = !state.busy) { vm.readDtcs() }
            }
            Pill(
                if (diagnosing) "Building snapshot…" else "Diagnose & Fix",
                enabled = !diagnosing && !state.busy,
                primary = true,
            ) {
                diagnosing = true
                scope.launch {
                    val prompt = vm.promptFor(runCatching { vm.buildSnapshot() }.getOrNull())
                    diagnosing = false
                    if (prompt != null) onDiagnose(prompt)
                }
            }
            Pill("Share mechanic report", enabled = !state.busy) {
                scope.launch {
                    val report = runCatching { vm.buildReport() }.getOrNull() ?: return@launch
                    shareText(context, report)
                }
            }
        }

        TripJournal(vm, state.lastTrip)
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun TripJournal(vm: ScannerViewModel, refreshKey: Any?) {
    // The journal is a SQLite read; loading it off the main thread (produceState) so a refresh
    // never stalls a scroll mid-fling. The snapshot already lives in memory (tripRecorder),
    // so a momentary empty list only delays the card, never the touch response.
    val trips = androidx.compose.runtime.produceState(
        initialValue = emptyList<com.sebialex.agent.obd.diag.TripRecorder.TripSummary>(),
        key1 = refreshKey,
    ) {
        value = runCatching { vm.recentTrips() }.getOrDefault(emptyList())
    }.value
    if (trips.isEmpty()) return
    SectionCard {
        Text("Trip journal", style = MaterialTheme.typography.labelLarge, color = Palette.TextPrimary)
        Text(
            "recorded automatically while the scanner is connected",
            style = MaterialTheme.typography.labelSmall,
            color = Palette.TextTertiary,
        )
        trips.forEach { trip ->
            Text(
                trip.describe(),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextSecondary,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

/** Plain share sheet: the mechanic report as text (WhatsApp, email, print-to-PDF…). */
private fun shareText(context: android.content.Context, text: String) {
    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(android.content.Intent.EXTRA_TEXT, text)
    }
    runCatching {
        context.startActivity(android.content.Intent.createChooser(intent, "Share car report"))
    }
}

private fun bandColor(band: String?): Color = when (band) {
    "YELLOW" -> Palette.Warning
    "RED" -> Palette.Danger
    "GREEN" -> Color(0xFFA9DDB2)
    else -> Palette.TextPrimary
}

@Composable
private fun ProfileRow(vm: ScannerViewModel) {
    val profiles = vm.availableProfiles
    val active = vm.activeProfile()
    if (profiles.isEmpty()) return
    SectionCard {
        Text("Vehicle profile", style = MaterialTheme.typography.labelLarge, color = Palette.TextPrimary)
        profiles.forEach { p ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { vm.selectProfile(p.id) }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .width(14.dp)
                        .height(14.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(if (p.id == active?.id) Palette.Accent else Palette.SurfaceHigh),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    "${p.make} ${p.model} — ${p.engineName}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.TextPrimary,
                )
            }
        }
    }
}

@Composable
private fun DeviceRow(device: Elm327Device, onClick: () -> Unit) {
    SectionCard(modifier = Modifier.clickable(onClick = onClick)) {
        Text(device.name, style = MaterialTheme.typography.bodyLarge, color = Palette.TextPrimary)
        Text(
            "${device.address} · ${if (device.ble) "Bluetooth LE" else "Classic (SPP)"} — tap to connect",
            style = MaterialTheme.typography.labelSmall,
            color = Palette.TextTertiary,
        )
    }
}

@Composable
private fun SectionCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Surface)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        content()
    }
}

@Composable
private fun Pill(label: String, enabled: Boolean, primary: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (primary) Palette.Accent else Palette.SurfaceHigh)
            .clickable(enabled = enabled, onClick = onClick)
            .heightIn(min = 40.dp)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = if (primary) Palette.OnAccent else Palette.TextPrimary,
        )
    }
}

@Composable
private fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = Palette.TextSecondary)
}
