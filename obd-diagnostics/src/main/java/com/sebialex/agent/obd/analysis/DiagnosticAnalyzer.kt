package com.sebialex.agent.obd.analysis

import com.sebialex.agent.obd.profile.ObdProfile

/**
 * Operating states of the deterministic rule engine. The small LLMs used offline cannot do
 * raw time-series math, so every reading is classified and compared HERE, before any model
 * sees the data.
 */
enum class OperatingState(val label: String) {
    /** Coolant < 40 °C: enrichment active, wide ranges are normal. */
    COLD_START("Cold start (coolant < 40 °C)"),
    /** Coolant >= 80 °C, ~700-850 rpm, speed 0: the reference state for closed-loop checks. */
    WARM_IDLE("Warm idle (coolant >= 80 °C, ~700-850 rpm)"),
    /** 2300-2700 rpm in neutral: loaded-idle comparison point. */
    HIGH_IDLE_2500("High idle ~2500 rpm"),
    /** Throttle closed above 2000 rpm (engine braking): fuel cut territory. */
    OVERRUN("Overrun (closed throttle, > 2000 rpm)"),
    /** Anything not matching the above (driving, transitional). */
    TRANSIENT("Driving / transitional");

    companion object {
        const val COLD = 40.0
        const val OVERRUN_RPM = 2000.0

        /**
         * Classifies one live sample. `speed` in km/h (011D), throttle in % (0111), the rest
         * self-describing. Speed is optional: without it WARM_IDLE is still detected from
         * RPM + coolant.
         */
        fun detect(rpm: Double, coolant: Double, throttle: Double, speed: Double?): OperatingState {
            if (speed != null && speed > 3.0) {
                if (throttle <= 1.5 && rpm > OVERRUN_RPM) return OVERRUN
                return TRANSIENT
            }
            if (throttle <= 1.5 && rpm > OVERRUN_RPM) return OVERRUN
            if (rpm in 2300.0..2700.0) return HIGH_IDLE_2500
            if (coolant < COLD) return COLD_START
            if (rpm in 700.0..850.0) return WARM_IDLE
            return TRANSIENT
        }
    }
}

/** One live reading of a profile PID. */
data class Reading(
    val pidId: String,
    val label: String,
    val unit: String,
    val value: Double,
)

/** One flagged deviation from the profile's healthy range, in plain language. */
data class Anomaly(
    val pidId: String,
    /** e.g. "MAP: 47 kPa [CRITICAL - healthy 30-36 kPa]". */
    val message: String,
    val severity: Severity,
    /** Traffic-light band of the flagged value; non-range findings default to RED. */
    val band: Band = Band.RED,
) {
    enum class Severity { HIGH, LOW, NOT_OSCILLATING, STUCK }

    /** Compact form used in prompts and in the snapshot. */
    fun bullet(): String = message
}

/**
 * Deterministic pre-AI analyzer: state detection + baseline comparison against the active
 * profile's healthy ranges. Produces plain-language anomaly bullets that the AI step receives
 * as pre-computed facts instead of raw series.
 */
class DiagnosticAnalyzer {

    /** Rolling window for oscillation checks (lambda sensors), keyed by pid id. */
    private val windows = HashMap<String, ArrayDeque<Double>>()

    fun reset() {
        windows.clear()
    }

    /**
     * @param state the operating state detected for this sample
     * @param readings this cycle's valid readings
     * @param profile the active vehicle profile
     */
    fun analyze(
        state: OperatingState,
        readings: List<Reading>,
        profile: ObdProfile,
    ): List<Anomaly> {
        val ranges = profile.healthyRanges[state.name] ?: return emptyList()
        val anomalies = ArrayList<Anomaly>()
        for (reading in readings) {
            val range = ranges[reading.pidId] ?: continue
            // Oscillating sensors (front lambda) are judged over the window, not per sample.
            if (range.oscillating) {
                val window = windows.getOrPut(reading.pidId) { ArrayDeque(MAX_WINDOW) }
                window.addLast(reading.value)
                while (window.size > MAX_WINDOW) window.removeFirst()
                if (window.size >= MIN_WINDOW) {
                    val spread = (window.max() - window.min())
                    if (spread < range.oscillationSpread) {
                        anomalies += Anomaly(
                            reading.pidId,
                            "${reading.label}: ${fmt(reading.value)} ${reading.unit} [CRITICAL - NOT OSCILLATING: " +
                                "moved only ${fmt(spread)} V over ${window.size} samples, expected ≥ ${range.oscillationSpread} V]",
                            Anomaly.Severity.NOT_OSCILLATING,
                            Band.RED,
                        )
                    }
                }
                continue
            }
            if (range.min == null && range.max == null) continue
            val expected = Bands.expectedText(range, reading.unit)
            when (Bands.classify(reading.value, range)) {
                Band.GREEN -> Unit
                Band.YELLOW -> {
                    val side = if (range.min != null && reading.value < range.min) "LOW" else "HIGH"
                    anomalies += Anomaly(
                        reading.pidId,
                        "${reading.label}: ${fmt(reading.value)} ${reading.unit} [QUESTIONABLE ($side) - healthy $expected]",
                        if (side == "LOW") Anomaly.Severity.LOW else Anomaly.Severity.HIGH,
                        Band.YELLOW,
                    )
                }
                Band.RED -> {
                    val side = if (range.min != null && reading.value < range.min) "LOW" else "HIGH"
                    anomalies += Anomaly(
                        reading.pidId,
                        "${reading.label}: ${fmt(reading.value)} ${reading.unit} [CRITICAL ($side) - healthy $expected; " +
                            "engine may still run fine, the ECU is likely compensating - do not ignore]",
                        if (side == "LOW") Anomaly.Severity.LOW else Anomaly.Severity.HIGH,
                        Band.RED,
                    )
                }
            }
        }
        return anomalies
    }

    /** Highest-widow verdict for a sensor over the whole session (used for the snapshot). */
    fun oscillationSummary(pidId: String): Pair<Double, Double>? {
        val window = windows[pidId] ?: return null
        if (window.isEmpty()) return null
        return window.min() to window.max()
    }

    private companion object {
        const val MAX_WINDOW = 12
        const val MIN_WINDOW = 4

        fun fmt(v: Double): String =
            if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(v).trimEnd('0').trimEnd('.')
    }
}
