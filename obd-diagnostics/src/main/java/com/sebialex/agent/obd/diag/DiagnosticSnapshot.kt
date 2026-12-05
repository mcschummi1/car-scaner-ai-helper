package com.sebialex.agent.obd.diag

import com.sebialex.agent.obd.analysis.Anomaly
import com.sebialex.agent.obd.analysis.OperatingState
import com.sebialex.agent.obd.analysis.Reading
import com.sebialex.agent.obd.elm327.Elm327Protocol
import com.sebialex.agent.obd.profile.ObdProfile
import kotlinx.serialization.Serializable

/**
 * The structured result handed from the scanner to the AI layer ("Diagnose & Fix").
 * Everything here is already computed: the AI receives facts, not raw series.
 */
@Serializable
data class DiagnosticSnapshot(
    /** Profile id the data was collected with (e.g. "dacia_duster_1.6_k4m"). */
    val profileId: String,
    val vehicle: String,
    val engineCode: String,
    val fuel: String,
    val state: String,
    val stateLabel: String,
    /** Adapter battery voltage (ATRV), null when unsupported. */
    val batteryVoltage: Double?,
    /** Current readings, formatted "<label> = <value> <unit>". */
    val readings: List<String>,
    /** Pre-computed deviations, e.g. "MAP: 47 kPa [HIGH - expected 30-36 kPa]". */
    val anomalies: List<String>,
    /** Fault codes read from the car, with status. */
    val dtcs: List<DtcEntry>,
    /** DTC descriptions from the profile's DF/P-code tables, when known. */
    val dtcDescriptions: Map<String, String> = emptyMap(),
    /** Parts the user already replaced; the AI must exclude these as causes. */
    val alreadyReplaced: List<String> = emptyList(),
    /** Earlier cached notes for this engine + fault combination (offline memory). */
    val cachedNotes: List<String> = emptyList(),
    /** The single strongest anomaly (drives the web-search query). */
    val topAnomaly: String? = null,
    val takenAtMs: Long,
) {
    @Serializable
    data class DtcEntry(val code: String, val status: String)

    /** One-line cache key for web-grounding/diagnosis storage. */
    fun cacheKey(): String = buildString {
        append(engineCode.replace(" ", "").uppercase())
        append('+')
        append(dtcs.map { it.code }.sorted().joinToString("|").ifEmpty { "NODTC" })
    }

    /** How much of the prompt a model can digest: tiny = 135M-350M, small = 0.6-1.2B, full = cloud/big local. */
    enum class PromptTier { TINY, SMALL, FULL }

    /**
     * Tiered prompt: small on-device models cannot follow a long section order, so TINY/SMALL
     * keep only the decision-critical readings and a shorter, stricter instruction block.
     */
    fun toPrompt(tier: PromptTier, includeMaintenance: Boolean = true): String = when (tier) {
        PromptTier.FULL -> toPrompt(includeMaintenance)
        PromptTier.TINY -> tieredPrompt(essentialLabels, maxCauses = 3, includeMaintenance = includeMaintenance, minimal = true)
        PromptTier.SMALL -> tieredPrompt(keyLabels, maxCauses = 4, includeMaintenance = includeMaintenance, minimal = false)
    }

    private fun tieredPrompt(keep: List<String>, maxCauses: Int, includeMaintenance: Boolean, minimal: Boolean): String = buildString {
        appendLine("CAR DIAGNOSIS - $vehicle, engine $engineCode ($fuel), state $stateLabel")
        batteryVoltage?.let { appendLine("Battery: %.1f V".format(it)) }
        appendLine()
        appendLine("Readings:")
        readings.filter { line -> keep.any { line.contains(it, ignoreCase = true) } }
            .forEach { appendLine("- $it") }
        if (anomalies.isNotEmpty()) {
            appendLine()
            appendLine("Problems already detected (trust these):")
            anomalies.forEach { appendLine("- $it") }
        }
        appendLine()
        if (dtcs.isEmpty()) appendLine("Fault codes: none")
        else {
            appendLine("Fault codes:")
            dtcs.forEach { d ->
                val desc = dtcDescriptions[d.code]
                appendLine("- ${d.code}" + (desc?.let { " - $it" } ?: ""))
            }
        }
        if (includeMaintenance && alreadyReplaced.isNotEmpty()) {
            appendLine()
            appendLine("Already replaced (do NOT suggest): ${alreadyReplaced.joinToString(", ")}")
        }
        appendLine()
        appendLine("Answer in at most $maxCauses numbered causes (one line each), then one zero-cost check, then one value to verify after the fix. Be specific. Be short.")
        if (!minimal) {
            appendLine("Mention the most likely fault-free explanation only if all data is normal.")
        }
    }

    private val keyLabels = listOf(
        "RPM", "Coolant", "MAP", "MAF", "fuel trim", "Throttle", "O2", "lambda",
        "temperature", "Speed", "load", "rail", "boost", "EGT", "voltage",
    )
    private val essentialLabels = listOf("RPM", "Coolant", "fuel trim", "MAP", "Fault")

    /**
     * Compact, pre-labeled prompt. Small models get structure, not prose: a strict section
     * order they only have to fill in.
     */
    fun toPrompt(includeMaintenance: Boolean = true): String = buildString {
        appendLine("DIAGNOSTIC SNAPSHOT - $vehicle, engine $engineCode ($fuel)")
        appendLine("Operating state: $stateLabel")
        batteryVoltage?.let { appendLine("Battery/adapter voltage: %.1f V".format(it)) }
        appendLine()
        appendLine("Live readings:")
        readings.forEach { appendLine("- $it") }
        if (anomalies.isNotEmpty()) {
            appendLine()
            appendLine("Anomalies (pre-computed, trust these):")
            anomalies.forEach { appendLine("- $it") }
        }
        appendLine()
        if (dtcs.isEmpty()) {
            appendLine("Fault codes: none stored")
        } else {
            appendLine("Fault codes:")
            dtcs.forEach { d ->
                val desc = dtcDescriptions[d.code]
                appendLine("- ${d.code} (${d.status})" + (desc?.let { " - $it" } ?: ""))
            }
        }
        if (includeMaintenance && alreadyReplaced.isNotEmpty()) {
            appendLine()
            appendLine("Already replaced (do NOT list these as causes):")
            alreadyReplaced.forEach { appendLine("- $it") }
        }
        if (cachedNotes.isNotEmpty()) {
            appendLine()
            appendLine("Notes from earlier diagnosis sessions for this engine/fault:")
            cachedNotes.forEach { appendLine("- $it") }
        }
        appendLine()
        appendLine("Answer in exactly this order:")
        appendLine("1. Ranked likely causes (most probable first; exclude everything in the already-replaced list)")
        appendLine("2. Basic DIY checks first - zero-cost checks (throttle body cleaning, hose pinch tests, connector/melted-wiring inspection, MAP/MAF sensor cleaning) before buying any part")
        appendLine("3. Post-fix verification targets - the exact OBD2 values/ranges to confirm the repair worked")
    }

    companion object {
        fun of(
            profile: ObdProfile,
            state: OperatingState,
            readings: List<Reading>,
            anomalies: List<Anomaly>,
            dtcs: List<Elm327Protocol.Dtc>,
            batteryVoltage: Double?,
            alreadyReplaced: List<String>,
            cachedNotes: List<String>,
            takenAtMs: Long,
        ): DiagnosticSnapshot = DiagnosticSnapshot(
            profileId = profile.id,
            vehicle = "${profile.make} ${profile.model} ${profile.engineName}",
            engineCode = profile.engineCode,
            fuel = profile.fuel.name.lowercase().replaceFirstChar { it.uppercase() },
            state = state.name,
            stateLabel = state.label,
            batteryVoltage = batteryVoltage,
            readings = readings.map { "${it.label} = ${fmt(it.value)} ${it.unit}" },
            anomalies = anomalies.map { it.bullet() },
            dtcs = dtcs.map { DtcEntry(it.code, it.status.name.lowercase()) },
            dtcDescriptions = dtcs.mapNotNull { d ->
                profile.dfCodes[d.code]?.let { d.code to it }
                    ?: genericPCode(d.code)?.let { d.code to it }
            }.toMap(),
            alreadyReplaced = alreadyReplaced,
            cachedNotes = cachedNotes,
            topAnomaly = anomalies.firstOrNull()?.bullet(),
            takenAtMs = takenAtMs,
        )

        /** Short generic text for a standard P0xxx/P1xxx code, used when the profile has none. */
        fun genericPCode(code: String): String? {
            val m = Regex("^([PCBU])(\\d)(\\w{3})$").find(code) ?: return null
            val (letter, digit, rest) = m.destructured
            val system = when (letter) {
                "P" -> "powertrain"
                "C" -> "chassis"
                "B" -> "body"
                else -> "network"
            }
            val origin = when (digit) {
                "0" -> "SAE-standard"
                "1", "2" -> "manufacturer-specific"
                "3" -> if (letter == "P" || letter == "U") "SAE-standard" else "manufacturer-specific"
                else -> "reserved"
            }
            val subsystem = when (rest.firstOrNull()) {
                '0', '1' -> "fuel/air metering"
                '2' -> "fuel/air metering (injector circuit)"
                '3' -> "ignition system / misfire"
                '4' -> "auxiliary emission controls"
                '5' -> "vehicle speed / idle control"
                '6' -> "computer output circuits"
                '7', '8', '9' -> "transmission"
                else -> "unspecified subsystem"
            }
            return "$code: $origin $system code, $subsystem (generic description - look up the exact definition for this ECU)"
        }

        private fun fmt(v: Double): String =
            if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(v).trimEnd('0').trimEnd('.')
    }
}
