package com.sebialex.agent.obd.diag

/**
 * Offline tightening-torque table for the Dacia Duster / Renault engines (K4M 1.6 16v petrol,
 * K9K 1.5 dCi diesel) plus generic metric-bolt fallbacks. Read-only, no network, no keys —
 * the agent answers from here instead of inventing numbers.
 *
 * Values are the commonly published service figures, but they are reference only: the output
 * always says to confirm against the workshop manual before final tightening.
 */
object TorqueSpecs {

    data class Spec(val component: String, val torque: String, val note: String)

    private val specs = listOf(
        Spec("wheel bolts", "110 Nm", "Dacia/Renault steel and alloy wheels; tighten diagonally in two passes"),
        Spec("spark plugs", "25 Nm", "K4M 1.6 16v petrol; cold engine, 0.9 mm gap — the alloy head strips easily, never go by feel"),
        Spec("oil drain plug (K4M petrol)", "30 Nm", "always fit a new sealing washer"),
        Spec("oil drain plug (K9K diesel)", "20 Nm", "always fit a new sealing washer"),
        Spec("oil filter housing cap", "16 Nm", "plastic cap: tighten by hand up to the stop, then torque — never with a spanner extension"),
        Spec("head bolts (K4M)", "20 Nm, then +240° angle", "torque-to-yield: never reuse the old bolts, and do not re-tighten after the angle stage"),
        Spec("glow plugs (K9K diesel)", "≈15 Nm", "cold engine; seized ones snap — penetrating oil first"),
        Spec("battery hold-down clamp", "≈10 Nm", "don't crush the case"),
        Spec("engine mount bolts", "≈60 Nm", "support the engine before removing; final tightening with the car on its wheels"),
        Spec("air filter cover screws", "≈9 Nm", "M6 — snug, not gorilla"),
        Spec("brake caliper carrier bolts", "≈105 Nm", "clean the threads; never lubricate"),
        Spec("brake caliper guide pin bolts", "≈28 Nm", "copper grease on the pins, not on this bolt's threads"),
        Spec("wheel speed (ABS) sensor bolt", "≈9 Nm", "M6"),
    )

    /** Generic metric bolt classes, for anything not in the table. */
    private const val GENERIC = "Generic metric 8.8 bolts: M6 ≈ 9 Nm, M8 ≈ 22 Nm, M10 ≈ 45 Nm, M12 ≈ 80 Nm."

    /**
     * Look up one component (fuzzy: "wheel", "spark plug", "drain" all work); an empty or
     * unmatched query returns the whole table so the agent can pick.
     */
    fun lookup(component: String): String {
        val q = component.trim().lowercase()
        val hits = if (q.isEmpty()) specs else specs.filter { s ->
            q.split(Regex("[\\s,]+")).any { word -> word.length > 2 && s.component.contains(word) }
        }
        if (hits.isEmpty()) {
            return "No exact entry for \"$component\". $GENERIC Always confirm against the workshop manual."
        }
        return hits.joinToString("\n") { s ->
            "- ${s.component}: ${s.torque}" + if (s.note.isBlank()) "" else " — ${s.note}"
        } + "\n\nReference values — confirm with the workshop manual before final tightening."
    }
}
