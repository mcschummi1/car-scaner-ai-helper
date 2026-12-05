package com.sebialex.agent.obd.analysis

import com.sebialex.agent.obd.profile.ObdProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BandsTest {

    private fun range(min: Double? = null, max: Double? = null, warnMin: Double? = null, warnMax: Double? = null) =
        ObdProfile.HealthyRange(min = min, max = max, warnMin = warnMin, warnMax = warnMax)

    @Test
    fun `inside healthy is GREEN`() {
        assertEquals(Band.GREEN, Bands.classify(32.0, range(30.0, 36.0)))
        assertEquals(Band.GREEN, Bands.classify(30.0, range(30.0, 36.0)))
        assertEquals(Band.GREEN, Bands.classify(36.0, range(30.0, 36.0)))
    }

    @Test
    fun `slightly past a bound is YELLOW`() {
        // span 6, padding max(0.9, 4.5) = 4.5 -> warn zone is 25.5-30 and 36-40.5
        assertEquals(Band.YELLOW, Bands.classify(28.0, range(30.0, 36.0)))
        assertEquals(Band.YELLOW, Bands.classify(38.0, range(30.0, 36.0)))
    }

    @Test
    fun `far past a bound is RED even when the engine runs fine`() {
        assertEquals(Band.RED, Bands.classify(20.0, range(30.0, 36.0)))
        assertEquals(Band.RED, Bands.classify(50.0, range(30.0, 36.0)))
    }

    @Test
    fun `explicit warn bounds win over derived ones`() {
        val r = range(30.0, 36.0, warnMin = 29.0, warnMax = 37.0)
        assertEquals(Band.YELLOW, Bands.classify(29.5, r))
        assertEquals(Band.RED, Bands.classify(28.0, r))
    }

    @Test
    fun `one-sided ranges work`() {
        // coolant max 105: 107 is yellow (padding 15.75), 130 is red
        assertEquals(Band.GREEN, Bands.classify(90.0, range(max = 105.0)))
        assertEquals(Band.YELLOW, Bands.classify(110.0, range(max = 105.0)))
        assertEquals(Band.RED, Bands.classify(130.0, range(max = 105.0)))
    }

    @Test
    fun `expectedText formats both bound styles`() {
        assertEquals("30-36 kPa", Bands.expectedText(range(30.0, 36.0), "kPa"))
        assertEquals("<= 105 °C", Bands.expectedText(range(max = 105.0), "°C"))
        assertEquals(">= 5 g/s", Bands.expectedText(range(min = 5.0), "g/s"))
    }

    @Test
    fun `band labels are the user's three words`() {
        assertTrue(Band.GREEN.label == "HEALTHY")
        assertTrue(Band.YELLOW.label == "QUESTIONABLE")
        assertTrue(Band.RED.label == "CRITICAL")
    }
}
