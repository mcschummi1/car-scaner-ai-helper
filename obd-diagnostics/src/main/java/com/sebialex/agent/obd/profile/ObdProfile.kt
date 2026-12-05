package com.sebialex.agent.obd.profile

import kotlinx.serialization.Serializable

/**
 * Vehicle profile schema (JSON files in assets/profiles).
 *
 * The schema is intentionally open: adding a vehicle means adding one JSON file, no Kotlin.
 * Every formula is an expression over the raw response bytes A, B, C, D... of its PID request,
 * so community profiles need no code changes.
 */
@Serializable
data class ObdProfile(
    /** Stable id, also the file name without extension (e.g. "dacia_duster_1.6_k4m"). */
    val id: String,
    val make: String,
    val model: String,
    val engineCode: String,
    val engineName: String,
    val fuel: Fuel,
    val yearFrom: Int? = null,
    val yearTo: Int? = null,
    /** Protocol hints for the ELM327 (SP, headers, flow control). */
    val protocol: ProtocolHints,
    /** PIDs polled in live-data mode, in request order. */
    val pids: List<PidSpec>,
    /** Healthy ranges per operating state; missing entries simply produce no anomaly. */
    val healthyRanges: Map<String, Map<String, HealthyRange>> = emptyMap(),
    /** Manufacturer-specific DF (dealer/factory) code descriptions. Contributor-extendable. */
    val dfCodes: Map<String, String> = emptyMap(),
    /** Free-text notes shown in the scanner (e.g. known quirks). */
    val notes: List<String> = emptyList(),
) {
    @Serializable
    data class ProtocolHints(
        /** ELM327 ATSP value: "0" auto, "6" ISO 15765-4 CAN 11-bit 500k, etc. */
        val sp: String = "0",
        /** Request header: 7DF functional (default) or 7E0 physical. */
        val requestHeader: String = "7DF",
        /** Response filter for ATCRA; empty accepts any. */
        val responseFilter: String = "",
        /** Flow-control header (ATFCSH) when physical addressing is used. */
        val flowControlHeader: String = "7E0",
        /** Flow-control data (ATFCSD), normally "300000". */
        val flowControlData: String = "300000",
        /** Renault/Dacia ECUs usually need physical addressing (7E0 -> 7E8). */
        val physicalAddressing: Boolean = false,
    )

    @Serializable
    enum class Fuel { PETROL, DIESEL, HYBRID, LPG }

    @Serializable
    data class PidSpec(
        /** Stable id used by healthy ranges and the analyzer (e.g. "rpm"). */
        val id: String,
        /** Human label ("Engine RPM"). */
        val label: String,
        /** Unit as displayed ("rpm", "°C", "kPa", "%", "V", "g", "bar"). */
        val unit: String,
        /** OBD service + PID, e.g. "010C"; manufacturer PIDs use their mode (22/21/...). */
        val request: String,
        /** Response bytes consumed by the formula, 1..4. */
        val bytes: Int,
        /**
         * Formula over the raw bytes: `A` is the first response data byte, etc.
         * Examples: `A*0.25` (rpm), `A-40` (coolant), `A*0.079-100` (MAP kPa).
         */
        val formula: String,
        /** Meaningful minimum; readings below it are treated as not available (e.g. -40 °C). */
        val plausibilityMin: Double? = null,
        /** Meaningful maximum; readings above it are treated as not available. */
        val plausibilityMax: Double? = null,
        /** Only poll this PID when the engine state matches (empty = always). */
        val states: List<String> = emptyList(),
    )

    /**
     * A healthy interval for one PID in one operating state. `oscillating = true` (lambda
     * sensors) checks that the reading moves instead of sitting still.
     */
    @Serializable
    data class HealthyRange(
        val min: Double? = null,
        val max: Double? = null,
        /** QUESTIONABLE-zone bounds; when absent the analyzer derives them (15% past healthy). */
        val warnMin: Double? = null,
        val warnMax: Double? = null,
        val oscillating: Boolean = false,
        /** Minimum spread (max-min) an oscillating sensor must reach in the sampling window. */
        val oscillationSpread: Double = 0.3,
    )
}
