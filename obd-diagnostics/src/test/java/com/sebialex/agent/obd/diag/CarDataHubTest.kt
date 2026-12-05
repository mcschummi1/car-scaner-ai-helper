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
}
