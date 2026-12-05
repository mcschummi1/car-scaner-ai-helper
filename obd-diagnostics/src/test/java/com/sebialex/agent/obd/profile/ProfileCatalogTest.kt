package com.sebialex.agent.obd.profile

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Validates every bundled profile JSON in assets/profiles against the schema the scanner
 * expects: ids, PID requests, formulas (they must compile), healthy-range state names and
 * unique pid ids. Runs as plain JUnit: the assets folder of the module is read from disk.
 */
class ProfileCatalogTest {

    private val profilesDir = File("src/main/assets/profiles")
    private val json = Json { ignoreUnknownKeys = true }

    private fun allFiles(): List<File> {
        val files = profilesDir.listFiles { f -> f.extension == "json" }.orEmpty().sortedBy { it.name }
        assertTrue("no profiles found under ${profilesDir.absolutePath}", files.isNotEmpty())
        return files
    }

    @Test
    fun `every profile parses into the schema`() {
        for (f in allFiles()) {
            val profile = json.decodeFromString<ObdProfile>(f.readText())
            assertEquals("${f.name}: id must match the file name", f.nameWithoutExtension, profile.id)
            assertTrue("${profile.id}: make/model/engineCode required", profile.make.isNotBlank() && profile.model.isNotBlank() && profile.engineCode.isNotBlank())
            assertTrue("${profile.id}: at least one PID", profile.pids.isNotEmpty())
        }
    }

    @Test
    fun `pid requests and bytes are well formed`() {
        val request = Regex("^[0-9A-F]{4}([0-9A-F]{2})?$")
        for (f in allFiles()) {
            val profile = json.decodeFromString<ObdProfile>(f.readText())
            for (pid in profile.pids) {
                assertTrue("${profile.id}/${pid.id}: request ${pid.request} must be 4 or 6 hex chars", request.matches(pid.request))
                assertTrue("${profile.id}/${pid.id}: bytes must be 1..4", pid.bytes in 1..4)
                assertTrue("${profile.id}/${pid.id}: label required", pid.label.isNotBlank())
                assertTrue("${profile.id}/${pid.id}: unit required", pid.unit.isNotBlank())
            }
        }
    }

    @Test
    fun `every formula compiles`() {
        for (f in allFiles()) {
            val profile = json.decodeFromString<ObdProfile>(f.readText())
            for (pid in profile.pids) {
                try {
                    ObdFormula.compile(pid.formula)
                } catch (e: Exception) {
                    throw AssertionError("${profile.id}/${pid.id}: formula \"${pid.formula}\" does not compile: ${e.message}")
                }
            }
        }
    }

    @Test
    fun `pid ids are unique within a profile`() {
        for (f in allFiles()) {
            val profile = json.decodeFromString<ObdProfile>(f.readText())
            val dupes = profile.pids.groupBy { it.id }.filter { it.value.size > 1 }.keys
            assertTrue("${profile.id}: duplicate pid ids $dupes", dupes.isEmpty())
        }
    }

    @Test
    fun `healthy ranges only use known operating states and pid ids`() {
        val states = setOf("COLD_START", "WARM_IDLE", "HIGH_IDLE_2500", "OVERRUN", "TRANSIENT")
        for (f in allFiles()) {
            val profile = json.decodeFromString<ObdProfile>(f.readText())
            val pidIds = profile.pids.map { it.id }.toSet()
            for ((state, ranges) in profile.healthyRanges) {
                assertTrue("${profile.id}: unknown state $state", state in states)
                for (pidId in ranges.keys) {
                    assertTrue("${profile.id}: range for \"$pidId\" has no such pid (states: ${profile.pids.map { it.id }})", pidId in pidIds)
                }
            }
        }
    }

    @Test
    fun `expected priority vehicles are bundled`() {
        val ids = allFiles().map { it.nameWithoutExtension }.toSet()
        for (expected in setOf(
            "dacia_sandero_1.5_k9k", "dacia_duster_1.6_k4m", "dacia_duster_1.5_k9k", "dacia_logan_1.5_k9k",
            "dacia_logan_1.4_mpi", "renault_symbol_1.5_k9k", "renault_modus_1.2_tce",
            "renault_clio_1.5_k9k", "renault_megane_1.6_k4m", "nissan_qashqai_1.5_dci",
            "vw_golf_1.6_tdi", "vw_passat_2.0_tdi", "audi_a3_2.0_tdi", "vw_golf_3_1.8",
            "mercedes_a140_m166",
            "bmw_320d_n47", "toyota_prius_1.8_hybrid", "opel_astra_j_1.7_cdti",
        )) {
            assertNotNull("missing bundled profile $expected", ids.contains(expected))
        }
    }

    @Test
    fun `renault family profiles share the df table and vag profiles the vag table`() {
        val df = json.decodeFromString<ObdProfile>(File(profilesDir, "dacia_sandero_1.5_k9k.json").readText()).dfCodes
        assertTrue("DF001 should be in the Renault/Dacia table", "DF001" in df)
        assertTrue("DF991 (DPF injector) should be in the Renault/Dacia table", "DF991" in df)
        val vag = json.decodeFromString<ObdProfile>(File(profilesDir, "vw_golf_1.6_tdi.json").readText()).dfCodes
        assertTrue("VAG 5-digit 00668 should be in the VAG table", "00668" in vag)
        assertTrue("VAG P-code form P0299 should be in the VAG table", "P0299" in vag)
        assertTrue("16514 (P0130) should be in the VAG table", "16514" in vag)
        val bmw = json.decodeFromString<ObdProfile>(File(profilesDir, "bmw_320i_n46.json").readText()).dfCodes
        assertTrue("BMW 29CD misfire should be in the BMW table", "29CD" in bmw)
        assertTrue("BMW 2A82 VANOS should be in the BMW table", "2A82" in bmw)
    }
}
