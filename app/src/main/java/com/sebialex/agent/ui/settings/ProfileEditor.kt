package com.sebialex.agent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.serialization.Serializable
import com.sebialex.agent.R
import com.sebialex.agent.obd.profile.ObdFormula
import com.sebialex.agent.obd.profile.ObdProfile
import com.sebialex.agent.obd.profile.ProfileRepository
import com.sebialex.agent.ui.theme.Palette

/**
 * Settings > Car scanner > Custom profiles: create, edit, import and export vehicle profiles on
 * the device (filesDir/user_profiles). The schema is the same JSON the bundled profiles use, so
 * an edited profile can be pasted straight into `assets/profiles/` as a contribution.
 */
@Composable
internal fun ProfileEditorPage(profiles: ProfileRepository) {
    // null: list, "new": create, anything else: edit that user profile id.
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    androidx.activity.compose.BackHandler(enabled = editing != null) { editing = null }

    val openId = editing
    if (openId == null) {
        ProfileList(profiles, onNew = { editing = "new" }, onEdit = { editing = it })
    } else {
        ProfileForm(
            profiles,
            existing = if (openId == "new") null else profiles.load(openId),
            onDone = { editing = null },
        )
    }
}

@Composable
private fun ProfileList(profiles: ProfileRepository, onNew: () -> Unit, onEdit: (String) -> Unit) {
    // Re-read on every entry: the list must reflect profiles saved in the editor above.
    var revision by remember { mutableStateOf(0) }
    val userProfiles = remember(revision) { profiles.userIds().mapNotNull { profiles.load(it) } }
    var importText by remember { mutableStateOf("") }
    var importError by remember { mutableStateOf<String?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        SettingsGroup("Custom profiles") {
            NavRow("New profile", value = "Make, model, engine, PIDs, formulas", icon = R.drawable.ic_plus, onClick = onNew)
            userProfiles.forEach { profile ->
                NavRow(
                    "${profile.make} ${profile.model} — ${profile.engineName}",
                    value = "Custom profile — tap to edit",
                    icon = R.drawable.ic_car,
                    onClick = { onEdit(profile.id) },
                )
            }
            if (userProfiles.isEmpty()) {
                Note(
                    "No custom profiles yet. A profile describes one engine: which PIDs to poll, " +
                        "how to decode the response bytes, and the healthy ranges the analyzer checks."
                )
            }
        }

        SettingsGroup("Import / export") {
            ExpandRow("Import a profile from JSON", icon = R.drawable.ic_download) {
                Field(
                    label = "Paste profile JSON",
                    value = importText,
                    onChange = { importText = it; importError = null },
                    placeholder = "{ \"id\": \"...\", \"make\": ... }",
                    minLines = 5,
                )
                importError?.let { Note(it) }
                NavRow("Import", icon = R.drawable.ic_check, onClick = {
                    val imported = profiles.importJson(importText)
                    if (imported == null) {
                        importError = "Invalid profile JSON (check the schema fields and formulas)."
                    } else {
                        importText = ""
                        revision++
                    }
                })
                Note("User profiles override a bundled profile with the same id and are removed with the app's data.")
            }
            Note(
                "Export any profile from the edit page (Copy JSON). Bundled profiles can be copied too, " +
                    "tweaked, and imported back as your own custom variant."
            )
        }
    }
}

@Composable
private fun ProfileForm(profiles: ProfileRepository, existing: ObdProfile?, onDone: () -> Unit) {
    var make by remember { mutableStateOf(existing?.make ?: "") }
    var model by remember { mutableStateOf(existing?.model ?: "") }
    var engineCode by remember { mutableStateOf(existing?.engineCode ?: "") }
    var engineName by remember { mutableStateOf(existing?.engineName ?: "") }
    var yearFrom by remember { mutableStateOf(existing?.yearFrom?.toString() ?: "") }
    var yearTo by remember { mutableStateOf(existing?.yearTo?.toString() ?: "") }
    var fuelIndex by remember { mutableStateOf(existing?.fuel?.ordinal ?: 0) }
    var sp by remember { mutableStateOf(existing?.protocol?.sp ?: "0") }
    var requestHeader by remember { mutableStateOf(existing?.protocol?.requestHeader ?: "7DF") }
    var physical by remember { mutableStateOf(existing?.protocol?.physicalAddressing ?: false) }
    var pids by remember { mutableStateOf(existing?.pids?.map { it.toDraft() } ?: listOf(PidDraft())) }
    // The advanced fields (healthy ranges, DF codes, notes) stay as JSON text: everything the
    // form does not cover, editable in place and preserved across saves.
    var advancedJson by remember {
        mutableStateOf(
            existing?.let { profiles.exportJson(it.id) }
                ?: "{\n  \"healthyRanges\": {},\n  \"dfCodes\": {},\n  \"notes\": []\n}"
        )
    }
    var error by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current

    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        SettingsGroup("Vehicle") {
            Field("Make *", make, { make = it }, "Dacia")
            Field("Model *", model, { model = it }, "Duster")
            Field("Engine code *", engineCode, { engineCode = it }, "K4M")
            Field("Engine name", engineName, { engineName = it }, "1.6 petrol (K4M)")
            Field("Year from", yearFrom, { yearFrom = it }, "2008")
            Field("Year to", yearTo, { yearTo = it }, "2021")
            ChoiceRow("Fuel", ObdProfile.Fuel.entries.map { it.name }, fuelIndex) { fuelIndex = it }
        }

        SettingsGroup("Protocol (ELM327)", help = "SP selects the ELM327 protocol (0 = auto, 6 = ISO 15765-4 CAN 11-bit 500k). Renault/Dacia ECUs usually need physical addressing: requests go to header 7E0, answers come from 7E8.") {
            Field("SP", sp, { sp = it }, "0")
            Field("Request header", requestHeader, { requestHeader = it }, "7DF")
            SwitchRow(
                title = "Physical addressing (7E0 → 7E8)",
                subtitle = null,
                checked = physical,
                onChange = { physical = it },
            )
        }

        SettingsGroup("PIDs (${pids.size})", help = "Each PID is one request: mode+pid (e.g. 010C, or a Renault mode-22 DID like 22242C), how many response bytes the formula uses, and the formula over the raw bytes A, B, C... (e.g. (A*256+B)/4).") {
            pids.forEachIndexed { index, draft ->
                ExpandRow(
                    draft.label.ifBlank { "PID ${index + 1}" },
                    value = "${draft.request}  ${draft.formula}",
                    icon = R.drawable.ic_code,
                    key = "pid$index-${draft.request}",
                ) {
                    Field("Label", draft.label, { pids = pids.update(index) { d -> d.copy(label = it) } }, "Engine RPM")
                    Field("Id (stable key)", draft.id, { pids = pids.update(index) { d -> d.copy(id = it) } }, "rpm")
                    Field("Unit", draft.unit, { pids = pids.update(index) { d -> d.copy(unit = it) } }, "rpm")
                    Field("Request (mode+pid)", draft.request, { pids = pids.update(index) { d -> d.copy(request = it) } }, "010C")
                    Field("Bytes", draft.bytes, { pids = pids.update(index) { d -> d.copy(bytes = it) } }, "2")
                    Field("Formula over A, B, C...", draft.formula, { pids = pids.update(index) { d -> d.copy(formula = it) } }, "(A*256+B)/4")
                    Field("Plausibility min", draft.plausibilityMin, { pids = pids.update(index) { d -> d.copy(plausibilityMin = it) } }, "0")
                    Field("Plausibility max", draft.plausibilityMax, { pids = pids.update(index) { d -> d.copy(plausibilityMax = it) } }, "8000")
                    NavRow("Remove this PID", icon = R.drawable.ic_trash, onClick = { pids = pids.filterIndexed { i, _ -> i != index } })
                }
            }
            NavRow("Add PID", icon = R.drawable.ic_plus, onClick = { pids = pids + PidDraft() })
        }

        SettingsGroup("Advanced (JSON)", help = "healthyRanges: per operating state, per PID id, the interval the analyzer expects (min/max, oscillating for lambda sensors). dfCodes: manufacturer code descriptions. notes: lines shown in the scanner.") {
            ExpandRow("Healthy ranges, DF codes, notes", icon = R.drawable.ic_file_edit) {
                Field("Profile JSON (advanced fields)", advancedJson, { advancedJson = it }, "", minLines = 10)
            }
            NavRow("Copy full JSON", icon = R.drawable.ic_copy, onClick = {
                buildFullJson(make, model, engineCode, engineName, yearFrom, yearTo, fuelIndex, sp, requestHeader, physical, pids, advancedJson, profiles, existing)
                    .getOrNull()?.let { profile -> clipboard.setText(AnnotatedString(profiles.toJson(profile))) }
            })
        }

        error?.let { Note(it) }
        if (saved) Note("Saved to this device (Settings > Car scanner now lists it).")

        SettingsGroup("Save") {
            NavRow("Save profile", icon = R.drawable.ic_check, onClick = {
                error = null
                val result = buildFullJson(make, model, engineCode, engineName, yearFrom, yearTo, fuelIndex, sp, requestHeader, physical, pids, advancedJson, profiles, existing)
                val profile = result.getOrNull()
                if (profile == null) {
                    error = result.exceptionOrNull()?.message ?: "Could not build the profile."
                } else if (profiles.save(profile)) {
                    saved = true
                    onDone()
                } else {
                    error = "Writing the profile file failed."
                }
            })
            if (existing != null && profiles.isUser(existing.id)) {
                NavRow("Delete this profile", icon = R.drawable.ic_trash, onClick = {
                    profiles.delete(existing.id)
                    onDone()
                })
            }
            NavRow("Back without saving", icon = R.drawable.ic_back, onClick = onDone)
        }
    }
}

private data class PidDraft(
    val id: String = "",
    val label: String = "",
    val unit: String = "",
    val request: String = "",
    val bytes: String = "",
    val formula: String = "",
    val plausibilityMin: String = "",
    val plausibilityMax: String = "",
)

private fun ObdProfile.PidSpec.toDraft() = PidDraft(
    id = id,
    label = label,
    unit = unit,
    request = request,
    bytes = bytes.toString(),
    formula = formula,
    plausibilityMin = plausibilityMin?.toString() ?: "",
    plausibilityMax = plausibilityMax?.toString() ?: "",
)

private fun List<PidDraft>.update(index: Int, change: (PidDraft) -> PidDraft): List<PidDraft> =
    mapIndexed { i, d -> if (i == index) change(d) else d }

private fun parseDouble(text: String, what: String): Double? =
    if (text.isBlank()) null else text.trim().toDoubleOrNull() ?: throw IllegalArgumentException("$what: \"$text\" is not a number")

private fun slug(text: String) = text.lowercase().filter { it.isLetterOrDigit() }.ifBlank { "x" }

private fun buildFullJson(
    make: String,
    model: String,
    engineCode: String,
    engineName: String,
    yearFrom: String,
    yearTo: String,
    fuelIndex: Int,
    sp: String,
    requestHeader: String,
    physical: Boolean,
    drafts: List<PidDraft>,
    advancedJson: String,
    profiles: ProfileRepository?,
    existing: ObdProfile?,
): Result<ObdProfile> = runCatching {
    require(make.isNotBlank() && model.isNotBlank() && engineCode.isNotBlank()) { "Make, model and engine code are required." }
    require(drafts.isNotEmpty()) { "Add at least one PID." }

    val pids = drafts.map { draft ->
        require(draft.label.isNotBlank()) { "A PID is missing its label." }
        val request = draft.request.trim().uppercase()
        require(request.matches(Regex("[0-9A-F]{4}([0-9A-F]{2})?"))) { "PID \"${draft.label}\": request must be 4 or 6 hex digits (e.g. 010C or 22242C)." }
        val bytes = draft.bytes.trim().toIntOrNull()
        require(bytes != null && bytes in 1..4) { "PID \"${draft.label}\": bytes must be 1..4." }
        runCatching { ObdFormula.compile(draft.formula) }
            .onFailure { throw IllegalArgumentException("PID \"${draft.label}\": formula is not valid (${it.message}).") }
        ObdProfile.PidSpec(
            id = draft.id.trim().ifBlank { slug(draft.label) },
            label = draft.label.trim(),
            unit = draft.unit.trim(),
            request = request,
            bytes = bytes,
            formula = draft.formula.trim(),
            plausibilityMin = parseDouble(draft.plausibilityMin, "PID \"${draft.label}\" min"),
            plausibilityMax = parseDouble(draft.plausibilityMax, "PID \"${draft.label}\" max"),
        )
    }
    require(pids.size == pids.map { it.id }.distinct().size) { "Two PIDs share the same id." }

    // Only the fields the form does not cover are taken from the JSON text; a full profile JSON
    // or the bare template both decode, because every field here is optional.
    val advanced = runCatching {
        ProfileJsonLenient.decodeFromString<AdvancedFields>(advancedJson)
    }.getOrNull()
    val id = existing?.id ?: profiles?.newId(make, model, engineCode) ?: slug("$make $model $engineCode")

    ObdProfile(
        id = id,
        make = make.trim(),
        model = model.trim(),
        engineCode = engineCode.trim().uppercase(),
        engineName = engineName.trim().ifBlank { "${model.trim()} ${engineCode.trim()}" },
        fuel = ObdProfile.Fuel.entries[fuelIndex.coerceIn(0, ObdProfile.Fuel.entries.size - 1)],
        yearFrom = parseDouble(yearFrom, "Year from")?.toInt(),
        yearTo = parseDouble(yearTo, "Year to")?.toInt(),
        protocol = ObdProfile.ProtocolHints(
            sp = sp.trim().ifBlank { "0" },
            requestHeader = requestHeader.trim().uppercase().ifBlank { "7DF" },
            physicalAddressing = physical,
        ),
        pids = pids,
        healthyRanges = advanced?.healthyRanges ?: emptyMap(),
        dfCodes = advanced?.dfCodes ?: emptyMap(),
        notes = advanced?.notes ?: emptyList(),
    )
}

private val ProfileJsonLenient = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

/** The advanced (form-less) profile fields, editable as JSON in the editor. */
@Serializable
private data class AdvancedFields(
    val healthyRanges: Map<String, Map<String, ObdProfile.HealthyRange>> = emptyMap(),
    val dfCodes: Map<String, String> = emptyMap(),
    val notes: List<String> = emptyList(),
)

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.labelSmall, color = Palette.TextTertiary)
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit, placeholder: String, minLines: Int = 1) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = Palette.TextSecondary)
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Palette.SurfaceHigh)
                .heightIn(min = if (minLines > 1) (28 * minLines).dp else 44.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onChange,
                minLines = minLines,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = Palette.TextPrimary),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = ImeAction.Next),
                decorationBox = { inner ->
                    Box {
                        if (value.isEmpty() && placeholder.isNotEmpty()) {
                            Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = Palette.TextTertiary)
                        }
                        inner()
                    }
                },
            )
        }
    }
}

@Composable
private fun ChoiceRow(label: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = Palette.TextSecondary)
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Palette.SurfaceHigh).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            options.forEachIndexed { index, option ->
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (index == selected) Palette.Accent else androidx.compose.ui.graphics.Color.Transparent)
                        .clickable { onSelect(index) }
                        .heightIn(min = 32.dp)
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        option.lowercase().replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.labelMedium,
                        color = if (index == selected) Palette.OnAccent else Palette.TextSecondary,
                    )
                }
            }
        }
    }
}
