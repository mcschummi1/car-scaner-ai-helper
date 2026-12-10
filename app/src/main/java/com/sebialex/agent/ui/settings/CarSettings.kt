package com.sebialex.agent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.sebialex.agent.R
import com.sebialex.agent.data.secure.SecureSettings
import com.sebialex.agent.obd.profile.ObdProfile
import com.sebialex.agent.obd.profile.ProfileRepository
import com.sebialex.agent.obd.storage.ObdDb
import com.sebialex.agent.ui.theme.Palette

/**
 * Settings > Car scanner: the vehicle profile picker, the per-vehicle "already replaced"
 * maintenance memory, and the offline grounding cache. The AI half of the app keeps its own
 * sections; this page is purely car-side.
 */
@Composable
internal fun CarScannerSettings(
    settings: SecureSettings,
    profiles: ProfileRepository,
    obdDb: ObdDb,
    onOpenScanner: () -> Unit,
    onOpenProfiles: () -> Unit = {},
) {
    val all = remember { profiles.all() }
    var selectedId by remember { mutableStateOf(settings.obdProfileId()) }
    val selected = all.firstOrNull { it.id == selectedId }
    // The maintenance list re-reads after every add/remove; the counter drives that.
    var partsRevision by remember { mutableStateOf(0) }
    val selectedVehicleId = selectedId
    val parts = remember(selectedVehicleId, partsRevision) {
        if (selectedVehicleId == null) emptyList() else obdDb.replacedParts(selectedVehicleId)
    }
    var newPart by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        SettingsGroup("Vehicle") {
            NavRow("Open the live scanner", icon = R.drawable.ic_car, onClick = onOpenScanner)
            NavRow("Custom profiles", value = "Create, edit, import vehicle profiles", icon = R.drawable.ic_edit, onClick = onOpenProfiles)
            all.forEach { profile ->
                NavRow(
                    "${profile.make} ${profile.model} — ${profile.engineName}",
                    value = if (profile.id == selectedId) "Active profile" else "Tap to select",
                    icon = R.drawable.ic_car,
                    chevron = false,
                    onClick = {
                        selectedId = profile.id
                        settings.setObdProfileId(profile.id)
                    },
                )
            }
            if (all.isEmpty()) Note("No vehicle profiles bundled.")
        }

        SettingsGroup(
            "Performance preset",
            help = "One APK fits every phone: this preset replaces the old per-device downloads. " +
                "Auto reads your phone's real specs (RAM, CPU, Android version) and tunes itself; " +
                "a manual pick forces the tuning of that device (poll rate, live-data history, " +
                "eco mode, on-device AI). Applies next time you open the scanner.",
        ) {
            val context = androidx.compose.ui.platform.LocalContext.current
            var preset by remember {
                mutableStateOf(com.sebialex.agent.data.device.DeviceTuner.preset(context))
            }
            ChoiceChips(
                com.sebialex.agent.data.device.DeviceTuner.Preset.entries.toList(),
                preset,
                label = { it.label },
            ) {
                preset = it
                com.sebialex.agent.data.device.DeviceTuner.setPreset(context, it)
            }
            val tune = remember { com.sebialex.agent.data.device.DeviceTuner.current(context) }
            Note(
                "Now: poll ${tune.pollIntervalMs} ms · history ${tune.historySamples} samples · " +
                    "eco ${if (tune.ecoMode) "on" else "off"} · " +
                    "on-device AI ${if (tune.localModelAllowed) "allowed" else "off"}",
            )
        }

        if (selected != null) {
            SettingsGroup("Already replaced (\"${selected.make} ${selected.model}\")") {
                parts.forEach { part ->
                    NavRow(
                        part,
                        value = "Replaced — excluded from AI causes",
                        icon = R.drawable.ic_check,
                        chevron = false,
                    ) {
                        obdDb.removeReplacedPart(selected.id, part)
                        partsRevision++
                    }
                }
                if (parts.isEmpty()) {
                    Note(
                        "List parts you already replaced so the AI stops suggesting them " +
                            "(e.g. spark plugs, lambda sensors). Tap a part to remove it."
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Palette.SurfaceHigh)
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.foundation.text.BasicTextField(
                        value = newPart,
                        onValueChange = { newPart = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Palette.TextPrimary),
                        decorationBox = { inner ->
                            if (newPart.isEmpty()) {
                                Text(
                                    "Add a replaced part…",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = Palette.TextTertiary,
                                )
                            }
                            inner()
                        },
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                        ),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = {
                            if (newPart.isNotBlank()) {
                                obdDb.addReplacedPart(selected.id, newPart)
                                newPart = ""
                                partsRevision++
                            }
                        }),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    )
                }
            }

            ProfileInfo(selected)
        }

        SettingsGroup("Trip journal & watcher") {
            var watcherOn by remember { mutableStateOf(settings.obdFaultWatcher()) }
            SwitchRow(
                "Fault watcher",
                "Notify when a value goes critical or a fault code is stored - even when the engine feels fine",
                checked = watcherOn,
                onChange = {
                    watcherOn = it
                    settings.setObdFaultWatcher(it)
                },
            )
            var gpsOn by remember { mutableStateOf(settings.obdGpsEnabled()) }
            // Location permission gate: the app never had a place to request it, so GPS (and
            // the agent's standalone car_location) silently never worked. Asking right here.
            // State is re-checked every time the page resumes: grants made elsewhere (Scanner
            // tab, system Settings) show up immediately, and a permanent denial ("don't ask
            // again") deep-links to the system app page instead of a dead dialog.
            val context = androidx.compose.ui.platform.LocalContext.current
            val fineLocation = android.Manifest.permission.ACCESS_FINE_LOCATION
            var locationGranted by remember {
                mutableStateOf(
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        context, fineLocation,
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED,
                )
            }
            var locationDeniedForGood by remember { mutableStateOf(false) }
            androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                locationGranted = androidx.core.content.ContextCompat.checkSelfPermission(
                    context, fineLocation,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (locationGranted) locationDeniedForGood = false
            }
            val openAppSettings = {
                runCatching {
                    context.startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.fromParts("package", context.packageName, null),
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
            val askLocation = androidx.activity.compose.rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
            ) { granted ->
                locationGranted = granted
                if (!granted) {
                    // "Don't ask again" makes the rationale check return false: the dialog
                    // can never show again, so the only path left is the system app page.
                    locationDeniedForGood =
                        (context as? android.app.Activity)?.shouldShowRequestPermissionRationale(fineLocation) != true
                } else if (!gpsOn) {
                    gpsOn = true
                    settings.setObdGpsEnabled(true)
                }
            }
            val gpsSubtitle = if (locationGranted) "Second speed source: OBD vs GPS disagreement detects wheelspin and sliding"
                else if (locationDeniedForGood) "Location denied - tap Location permission below to fix in system settings"
                else "Needs location permission - turning it on will ask"
            SwitchRow(
                "GPS speed",
                gpsSubtitle,
                checked = gpsOn,
                onChange = {
                    when {
                        it && locationGranted -> {
                            gpsOn = true
                            settings.setObdGpsEnabled(true)
                        }
                        it && locationDeniedForGood -> openAppSettings()
                        it -> askLocation.launch(fineLocation)
                        else -> {
                            gpsOn = false
                            settings.setObdGpsEnabled(false)
                        }
                    }
                },
            )
            val locationValue = if (locationGranted) "Granted - GPS + car_location work"
                else if (locationDeniedForGood) "Blocked - tap to open system settings, allow Location there"
                else "Not granted - tap to allow"
            NavRow(
                "Location permission",
                value = locationValue,
                icon = R.drawable.ic_edit,
                chevron = false,
                onClick = {
                    when {
                        locationGranted -> openAppSettings()
                        locationDeniedForGood -> openAppSettings()
                        else -> askLocation.launch(fineLocation)
                    }
                },
            )
            // Heart rate via Health Connect: where Samsung Health syncs the watch data. One
            // Health Connect dialog grants READ_HEART_RATE; until then car_pulse answers with
            // a sentence instead of data.
            val pulse = com.sebialex.agent.data.health.PulseBridge
            var pulseState by remember { mutableStateOf("checking") }
            // Re-checked on every resume too: allowing it inside the Health Connect app and
            // coming back updates the row instead of lying with a stale "Not allowed".
            // granted() is suspend, so the resume just bumps a key and a LaunchedEffect reads.
            var pulseResume by remember { mutableStateOf(0) }
            androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                pulseResume++
            }
            androidx.compose.runtime.LaunchedEffect(pulseResume) {
                if (pulse.available()) pulseState = if (pulse.granted()) "on" else "denied"
            }
            // alpha08: PermissionController lives in androidx.health.connect.client, not .permission.
            val askPulse = androidx.activity.compose.rememberLauncherForActivityResult(
                androidx.health.connect.client.PermissionController.createRequestPermissionResultContract(),
            ) { granted ->
                pulseState = if (pulse.READ_HEART_RATE in granted) "on" else "denied"
            }
            val openHealthConnectStore = {
                // Some One UI builds ship without the Health Connect app: install it from the
                // Play Store (market:// on the phone, web URL as fallback).
                runCatching {
                    context.startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse("market://details?id=com.google.android.apps.healthdata"),
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.onFailure {
                    runCatching {
                        context.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.apps.healthdata"),
                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
            }
            NavRow(
                "Heart rate (watch)",
                value = when (pulseState) {
                    "on" -> "Allowed - car_pulse + stress context in the watch"
                    "denied" -> "Not allowed - tap, then allow in Health Connect"
                    "unavailable" -> "No Health Connect app - tap to install it from the Play Store"
                    else -> "Checking..."
                },
                icon = R.drawable.ic_edit,
                chevron = false,
                onClick = {
                    if (pulseState == "unavailable") openHealthConnectStore()
                    if (pulseState == "denied") {
                        askPulse.launch(
                            setOf(
                                androidx.health.connect.client.permission.HealthPermission.getReadPermission(
                                    androidx.health.connect.client.records.HeartRateRecord::class,
                                ),
                            ),
                        )
                    }
                },
            )
            var priceText by remember(selectedId) { mutableStateOf(settings.obdFuelPriceFor(selectedId.orEmpty())?.toString() ?: "") }
            NavRow(
                "Fuel price (per litre)",
                value = if (priceText.isNotBlank()) "$priceText currency units" else "Not set - trips show litres only",
                icon = R.drawable.ic_edit,
                chevron = false,
                onClick = { },
            )
            androidx.compose.foundation.text.BasicTextField(
                value = priceText,
                onValueChange = { text ->
                    priceText = text.filter { it.isDigit() || it == '.' || it == ',' }.replace(',', '.')
                    settings.setObdFuelPriceFor(selectedId.orEmpty(), priceText.toDoubleOrNull())
                },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = Palette.TextPrimary),
                decorationBox = { inner ->
                    if (priceText.isEmpty()) {
                        Text("e.g. 1.65", style = MaterialTheme.typography.bodyLarge, color = Palette.TextTertiary)
                    }
                    inner()
                },
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            )
        }

        SettingsGroup("Offline cache") {
            NavRow("Clear cached repair notes", icon = R.drawable.ic_trash, onClick = { obdDb.clearFixCache() })
            Note(
                "Web-grounded repair guides and AI answers are cached by engine + fault code, " +
                    "so the same fault can be diagnosed offline later."
            )
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.labelSmall, color = Palette.TextTertiary)
}

@Composable
private fun ProfileInfo(profile: ObdProfile) {
    SettingsGroup("About this profile") {
        Note(
            buildString {
                appendLine("PIDs: ${profile.pids.size} standard OBD-II requests.")
                appendLine("Addressing: " + if (profile.protocol.physicalAddressing) "physical (7E0 → 7E8)" else "functional (7DF).")
                append("DF (manufacturer) codes: ${profile.dfCodes.size} described.")
            }
        )
        profile.notes.forEach { Note("• $it") }
    }
}
