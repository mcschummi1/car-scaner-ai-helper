package com.sebialex.agent.obd.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsExtrasTest {

    private fun snapshot() = DiagnosticSnapshot(
        profileId = "dacia_sandero_1.5_k9k",
        vehicle = "Dacia Sandero 1.5 dCi",
        engineCode = "K9K",
        fuel = "Diesel",
        state = "WARM_IDLE",
        stateLabel = "Warm idle",
        batteryVoltage = 14.1,
        readings = listOf("Engine RPM = 820 rpm", "MAP = 32 kPa", "Coolant temperature = 91 °C"),
        anomalies = listOf("MAP: 47 kPa [CRITICAL (HIGH) - healthy 30-36 kPa]"),
        dtcs = listOf(DiagnosticSnapshot.DtcEntry("DF053", "stored")),
        dtcDescriptions = mapOf("DF053" to "Rail pressure regulation"),
        takenAtMs = 1_700_000_000_000,
    )

    // ---- tiered prompts

    @Test
    fun `full tier keeps the strict section order`() {
        val p = snapshot().toPrompt(DiagnosticSnapshot.PromptTier.FULL)
        assertTrue(p.contains("Answer in exactly this order"))
        assertTrue(p.contains("Engine RPM = 820 rpm"))
    }

    @Test
    fun `tiny tier keeps only decision-critical readings and is short`() {
        val full = snapshot().toPrompt(DiagnosticSnapshot.PromptTier.FULL)
        val tiny = snapshot().toPrompt(DiagnosticSnapshot.PromptTier.TINY)
        assertTrue(tiny.contains("Engine RPM"))
        assertTrue(tiny.contains("MAP"))
        assertTrue(tiny.contains("3 numbered causes"))
        assertTrue(tiny.length < full.length)
    }

    // ---- output validation

    @Test
    fun `a proper answer validates clean`() {
        val answer = "1. Rail pressure regulator sticking. 2. Check the fuel filter and rail sensor connector. " +
            "Verify after the fix: rail pressure 23000-35000 kPa at warm idle."
        assertEquals(emptyList<String>(), DiagOutputValidator.validate(answer))
    }

    @Test
    fun `missing sections are reported`() {
        val problems = DiagOutputValidator.validate("The car is probably fine.")
        assertTrue(problems.any { it.contains("verification") })
        assertTrue(problems.any { it.contains("inspection or test") })
    }

    @Test
    fun `tiny tier may skip the verification target`() {
        val answer = "Likely causes: 1. dirty MAF. Check and clean the MAF sensor."
        assertEquals(emptyList<String>(), DiagOutputValidator.validate(answer, tier = "tiny"))
    }

    @Test
    fun `empty answer is always rejected`() {
        assertEquals(1, DiagOutputValidator.validate("").size)
    }

    // ---- report builder

    @Test
    fun `report contains the main sections`() {
        val report = ReportBuilder.build(
            snapshot = snapshot(),
            dtcs = emptyList(),
            freezeFrame = null,
            trips = emptyList(),
            replacedParts = listOf("MAF sensor"),
        )
        assertTrue(report.contains("CAR DIAGNOSTIC REPORT"))
        assertTrue(report.contains("Dacia Sandero"))
        assertTrue(report.contains("FINDINGS"))
        assertTrue(report.contains("DF053"))
        assertTrue(report.contains("MAF sensor"))
        assertTrue(report.contains("END OF REPORT"))
    }

    @Test
    fun `report without a snapshot says so`() {
        val report = ReportBuilder.build(null, emptyList(), null, emptyList(), emptyList())
        assertTrue(report.contains("No diagnostic snapshot"))
    }

    @Test
    fun `report includes trips and fix guides`() {
        val recorder = TripRecorder(clock = { 1_000_000L })
        recorder.start("Dacia Sandero 1.5 dCi", "dacia_sandero_1.5_k9k")
        var now = 1_000_000L
        repeat(60) {
            now += 1000
            recorder.onSample(
                TripRecorder.Sample(
                    now,
                    mapOf(
                        "Engine RPM" to 1800.0, "Vehicle speed" to 60.0,
                        "Throttle (accelerator) position" to 15.0, "Air flow (MAF)" to 6.0,
                        "Coolant temperature" to 90.0,
                    ),
                    null,
                ),
                TripRecorder.Config(),
            )
        }
        val trip = recorder.end(TripRecorder.Config())!!
        val report = ReportBuilder.build(snapshot(), emptyList(), null, listOf(trip), emptyList())
        assertTrue(report.contains("TRIP JOURNAL"))
        assertTrue(report.contains("km in"))
    }

    // ---- FixGuides sanity

    @Test
    fun `fix guides cover the common codes`() {
        for (code in listOf("P0171", "P0299", "P0128", "P0420", "P0300")) {
            assertTrue("missing guide for $code", FixGuides.guideFor(code) != null)
        }
        assertTrue(FixGuides.guideFor("P9999") == null)
    }
}
