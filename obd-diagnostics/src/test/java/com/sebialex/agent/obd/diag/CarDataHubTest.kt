package com.sebialex.agent.obd.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarDataHubTest {

    private fun snapshot(vehicle: String = "Dacia Sandero 1.5 dCi") = DiagnosticSnapshot(
        profileId = "dacia_sandero_1.5_k9k",
        vehicle = vehicle,
        engineCode = "K9K",
        fuel = "Diesel",
        state = "WARM_IDLE",
        stateLabel = "Warm idle",
        batteryVoltage = 14.1,
        readings = listOf("Engine RPM = 820 rpm", "MAP = 32 kPa"),
        anomalies = listOf("MAP: 47 kPa [HIGH - expected 30-36 kPa]"),
        dtcs = listOf(DiagnosticSnapshot.DtcEntry("DF053", "stored")),
        dtcDescriptions = mapOf("DF053" to "Rail pressure regulation"),
        alreadyReplaced = listOf("MAF sensor"),
        cachedNotes = listOf("earlier: cleaned EGR, light returned after 200 km"),
        takenAtMs = System.currentTimeMillis(),
    )

    @org.junit.Before
    fun reset() {
        CarDataHub.clear()
    }

    @Test
    fun `report is null before any scan and after update with null`() {
        assertNull(CarDataHub.report())
        CarDataHub.update(null)
        assertNull(CarDataHub.report())
    }

    @Test
    fun `report contains the snapshot facts`() {
        CarDataHub.update(snapshot())
        val report = CarDataHub.report()
        assertNotNull(report)
        val text = report!!
        assertTrue(text.contains("Dacia Sandero"))
        assertTrue(text.contains("K9K"))
        assertTrue(text.contains("Engine RPM = 820 rpm"))
        assertTrue(text.contains("DF053"))
        assertTrue(text.contains("Rail pressure regulation"))
        assertTrue(text.contains("MAF sensor"))
        assertFalse(text.contains("Answer in exactly this order"))
    }

    @Test
    fun `a null update never replaces a stored snapshot`() {
        CarDataHub.update(snapshot("First car"))
        CarDataHub.update(null)
        assertTrue(CarDataHub.report()!!.contains("First car"))
        CarDataHub.update(snapshot("Second car"))
        assertTrue(CarDataHub.report()!!.contains("Second car"))
        assertEquals(false, CarDataHub.report()!!.contains("First car"))
    }

    @Test
    fun `trends returns null before two samples in the window`() {
        assertNull(CarDataHub.trends(30))
        var t = 1_000_000L
        CarDataHub.clock = { t }
        CarDataHub.addSample(mapOf("Engine RPM" to 800.0), mapOf("Engine RPM" to "rpm"), "Warm idle")
        assertNull(CarDataHub.trends(30))
        t += 1000
        CarDataHub.addSample(mapOf("Engine RPM" to 820.0), mapOf("Engine RPM" to "rpm"), "Warm idle")
        val trends = CarDataHub.trends(30)
        assertNotNull(trends)
        assertTrue(trends!!.contains("Engine RPM: 800 -> 820 rpm"))
        assertTrue(trends.contains("rising"))
        assertTrue(trends.contains("Warm idle"))
    }

    @Test
    fun `addSample throttles to one per second and evicts old samples`() {
        var t = 2_000_000L
        CarDataHub.clock = { t }
        // 10 samples at 100 ms -> only the first is stored
        repeat(10) {
            CarDataHub.addSample(mapOf("Engine RPM" to 800.0 + it), mapOf("Engine RPM" to "rpm"), null)
            t += 100
        }
        assertEquals(1, CarDataHub.sampleCount())
        // 30 more samples at 1 s -> stored, and the hub keeps them (far below maxSamples)
        repeat(30) {
            t += 1000
            CarDataHub.addSample(mapOf("Engine RPM" to 900.0), mapOf("Engine RPM" to "rpm"), null)
        }
        assertEquals(31, CarDataHub.sampleCount())
        // Shrink the cap at runtime (device flavor tuning) and store more -> eviction kicks in.
        CarDataHub.maxSamples = 10
        repeat(5) {
            t += 1000
            CarDataHub.addSample(mapOf("Engine RPM" to 950.0), mapOf("Engine RPM" to "rpm"), null)
        }
        assertEquals(10, CarDataHub.sampleCount())
    }

    @Test
    fun `lastSampleAgeMs reports the freshness of the newest sample`() {
        var t = 3_000_000L
        CarDataHub.clock = { t }
        assertNull(CarDataHub.lastSampleAgeMs())
        CarDataHub.addSample(mapOf("Engine RPM" to 800.0), mapOf("Engine RPM" to "rpm"), null)
        assertEquals(0L, CarDataHub.lastSampleAgeMs())
        t += 5000
        assertEquals(5000L, CarDataHub.lastSampleAgeMs())
    }

    @Test
    fun `clear empties everything`() {
        var t = 4_000_000L
        CarDataHub.clock = { t }
        CarDataHub.update(snapshot("With history"))
        CarDataHub.addSample(mapOf("Engine RPM" to 800.0), mapOf("Engine RPM" to "rpm"), null)
        CarDataHub.clear()
        assertNull(CarDataHub.report())
        assertNull(CarDataHub.trends(30))
        assertNull(CarDataHub.lastSampleAgeMs())
        assertEquals(0, CarDataHub.sampleCount())
    }
}
