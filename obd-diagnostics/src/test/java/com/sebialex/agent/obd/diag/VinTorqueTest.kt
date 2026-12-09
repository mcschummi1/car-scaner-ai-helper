package com.sebialex.agent.obd.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Offline VIN decode and torque-table lookups must never throw and must ground the agent's answers. */
class VinTorqueTest {

    // ---- VIN decode ----

    @Test
    fun `decodes a 2010 Duster K4M`() {
        // UU1 = Dacia Romania; 'A' in position 10 = 1980 or 2010 in the cycle.
        val out = VinDecode.decode("UU1HSDCENA6234567", currentYear = 2026)
        assertTrue(out, out.contains("Dacia"))
        assertTrue(out, out.contains("2010"))
        assertTrue(out, out.contains("UU1HSDCENA6234567"))
    }

    @Test
    fun `year code disambiguates to the most recent cycle`() {
        // 'A' = 1980 or 2010; with currentYear 2026 it must resolve to 2010.
        val out = VinDecode.decode("VF1AAAAAAAAAAAAAAA", currentYear = 2026)
        assertTrue(out, out.contains("2010") && !out.contains("1980"))
    }

    @Test
    fun `rejects malformed and short vins without throwing`() {
        assertTrue(VinDecode.decode("TOOSHORT").contains("does not look like"))
        // I, O, Q never appear in a VIN.
        assertTrue(VinDecode.decode("UU1HSDCEN6IOQ6XYZ", currentYear = 2026).contains("does not look like"))
    }

    @Test
    fun `handles lowercase and stray spaces`() {
        val out = VinDecode.decode(" uu1hsdcena6234567 ", currentYear = 2026)
        assertTrue(out, out.contains("Dacia"))
    }

    @Test
    fun `unknown wmi still answers with the prefix`() {
        val out = VinDecode.decode("ZZ9ZZZEN662345678", currentYear = 2026)
        assertTrue(out, out.contains("ZZ9"))
    }

    // ---- Torque specs ----

    @Test
    fun `spark plug lookup warns about the alloy head`() {
        val out = TorqueSpecs.lookup("spark plugs")
        assertTrue(out, out.contains("25 Nm"))
        assertTrue(out, out.contains("workshop manual"))
    }

    @Test
    fun `wheel bolts give the duster figure`() {
        val out = TorqueSpecs.lookup("wheel bolts")
        assertTrue(out, out.contains("110 Nm"))
    }

    @Test
    fun `drain plug distinguishes petrol and diesel`() {
        val out = TorqueSpecs.lookup("drain")
        assertTrue(out, out.contains("K4M") && out.contains("30 Nm"))
        assertTrue(out, out.contains("K9K") && out.contains("20 Nm"))
    }

    @Test
    fun `empty query returns the whole table`() {
        val out = TorqueSpecs.lookup("")
        assertTrue(out, out.contains("wheel bolts"))
        assertTrue(out, out.contains("head bolts"))
    }

    @Test
    fun `unmatched query falls back to generic metric bolts`() {
        val out = TorqueSpecs.lookup("falcon wing hinge")
        assertTrue(out, out.contains("M6") && out.contains("workshop manual"))
    }
}
