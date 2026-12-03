package com.sebialex.agent.obd.analysis

import com.sebialex.agent.obd.profile.ObdProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticAnalyzerTest {

    private fun profile(ranges: Map<String, Map<String, ObdProfile.HealthyRange>>): ObdProfile = ObdProfile(
        id = "test", make = "Dacia", model = "Duster", engineCode = "K4M", engineName = "1.6",
        fuel = ObdProfile.Fuel.PETROL,
        protocol = ObdProfile.ProtocolHints(),
        pids = emptyList(),
        healthyRanges = ranges,
    )

    private val warmIdle = mapOf(
        "map" to ObdProfile.HealthyRange(min = 30.0, max = 36.0),
        "stft" to ObdProfile.HealthyRange(min = -5.0, max = 5.0),
        "o2_front" to ObdProfile.HealthyRange(oscillating = true, min = 0.10, max = 0.85, oscillationSpread = 0.3),
    )

    @Test
    fun `operating states are detected`() {
        // Cold start: coolant < 40
        assertEquals(OperatingState.COLD_START, OperatingState.detect(1200.0, 25.0, 10.0, 0.0))
        // Warm idle: >= 80 °C, 700-850 rpm, standing
        assertEquals(OperatingState.WARM_IDLE, OperatingState.detect(780.0, 92.0, 9.0, 0.0))
        // High idle 2500
        assertEquals(OperatingState.HIGH_IDLE_2500, OperatingState.detect(2500.0, 92.0, 15.0, 0.0))
        // Overrun: closed throttle above 2000 rpm even while moving
        assertEquals(OperatingState.OVERRUN, OperatingState.detect(2400.0, 92.0, 0.0, 60.0))
        // Driving
        assertEquals(OperatingState.TRANSIENT, OperatingState.detect(1800.0, 92.0, 30.0, 60.0))
    }

    @Test
    fun `high map at warm idle is flagged with a plain label`() {
        val p = profile(mapOf("WARM_IDLE" to warmIdle))
        val anomalies = DiagnosticAnalyzer().analyze(
            OperatingState.WARM_IDLE,
            listOf(Reading("map", "Intake manifold pressure", "kPa", 47.0)),
            p,
        )
        assertEquals(1, anomalies.size)
        assertEquals(
            "Intake manifold pressure: 47 kPa [HIGH - expected 30-36 kPa]",
            anomalies[0].message,
        )
    }

    @Test
    fun `low fuel trim is flagged as low`() {
        val p = profile(mapOf("WARM_IDLE" to warmIdle))
        val anomalies = DiagnosticAnalyzer().analyze(
            OperatingState.WARM_IDLE,
            listOf(Reading("stft", "Short-term fuel trim (bank 1)", "%", -11.0)),
            p,
        )
        assertTrue(anomalies[0].message.contains("[LOW - expected -5-5 %]"))
    }

    @Test
    fun `in-range readings produce nothing`() {
        val p = profile(mapOf("WARM_IDLE" to warmIdle))
        val anomalies = DiagnosticAnalyzer().analyze(
            OperatingState.WARM_IDLE,
            listOf(Reading("map", "MAP", "kPa", 32.0), Reading("stft", "STFT", "%", 1.4)),
            p,
        )
        assertTrue(anomalies.isEmpty())
    }

    @Test
    fun `stuck lambda sensor is flagged as not oscillating`() {
        val p = profile(mapOf("WARM_IDLE" to warmIdle))
        val analyzer = DiagnosticAnalyzer()
        repeat(6) {
            val anomalies = analyzer.analyze(
                OperatingState.WARM_IDLE,
                listOf(Reading("o2_front", "Front O2 (lambda) sensor voltage", "V", 0.72)),
                p,
            )
            if (it >= 3) {
                assertEquals(1, anomalies.size)
                assertTrue(anomalies[0].message.contains("NOT OSCILLATING"))
            } else {
                assertTrue(anomalies.none { a -> a.message.contains("NOT OSCILLATING") })
            }
        }
    }

    @Test
    fun `oscillating lambda sensor passes`() {
        val p = profile(mapOf("WARM_IDLE" to warmIdle))
        val analyzer = DiagnosticAnalyzer()
        val samples = listOf(0.15, 0.60, 0.20, 0.75, 0.18, 0.80)
        val last = samples.mapIndexed { i, v ->
            analyzer.analyze(OperatingState.WARM_IDLE, listOf(Reading("o2_front", "O2", "V", v)), p)
        }.last()
        assertTrue(last.none { it.message.contains("NOT OSCILLATING") })
    }
}
