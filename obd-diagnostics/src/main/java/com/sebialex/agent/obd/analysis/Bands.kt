package com.sebialex.agent.obd.analysis

import com.sebialex.agent.obd.profile.ObdProfile
import kotlin.math.abs
import kotlin.math.max

/**
 * Three-band verdict for one reading: healthy / questionable / critical. The critical band is
 * always reported, even when the engine appears to run fine - modern ECUs compensate early
 * faults for months, and "feels fine" must never hide an out-of-spec value.
 */
enum class Band(val label: String) {
    GREEN("HEALTHY"),
    YELLOW("QUESTIONABLE"),
    RED("CRITICAL");

    companion object {
        fun from(name: String?): Band? = entries.firstOrNull { it.name == name }
    }
}

object Bands {

    /** Relative size of the QUESTIONABLE zone beyond a healthy bound. */
    private const val WARN_FRACTION = 0.15

    /**
     * Derives the QUESTIONABLE bounds for a healthy range: up to [WARN_FRACTION] past each
     * bound (15% of the healthy span, but at least 15% of the bound's magnitude so wide-range
     * sensors like coolant don't get razor-thin yellow zones).
     */
    fun deriveWarn(range: ObdProfile.HealthyRange): Pair<Double?, Double?> {
        val span = if (range.min != null && range.max != null) range.max - range.min else null
        val warnMin = range.min?.let { it - padding(it, span) }
        val warnMax = range.max?.let { it + padding(it, span) }
        return warnMin to warnMax
    }

    private fun padding(bound: Double, span: Double?): Double =
        max((span ?: 0.0) * WARN_FRACTION, abs(bound) * WARN_FRACTION)

    /** Classifies one value against healthy + optional explicit warn bounds. */
    fun classify(
        value: Double,
        range: ObdProfile.HealthyRange,
    ): Band {
        val inHealthy = (range.min == null || value >= range.min) && (range.max == null || value <= range.max)
        if (inHealthy) return Band.GREEN
        val (warnMin, warnMax) = if (range.warnMin == null && range.warnMax == null) deriveWarn(range)
        else range.warnMin to range.warnMax
        val inWarn = (warnMin == null || value >= warnMin) && (warnMax == null || value <= warnMax)
        return if (inWarn) Band.YELLOW else Band.RED
    }

    /** Healthy interval text for messages: "30-36", ">= 5" or "<= 105". */
    fun expectedText(range: ObdProfile.HealthyRange, unit: String): String = when {
        range.min != null && range.max != null -> "${fmt(range.min)}-${fmt(range.max)} $unit"
        range.min != null -> ">= ${fmt(range.min)} $unit"
        else -> "<= ${fmt(range.max ?: 0.0)} $unit"
    }

    fun fmt(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(v).trimEnd('0').trimEnd('.')
}
