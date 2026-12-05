package com.sebialex.agent.obd.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Synthetic drives, mirroring the emulation suite that validated the algorithms before porting
 * to Kotlin (/tmp/emul.py expectations): fuel sanity, road mix, limiter events, wheelspin,
 * idle hunting, warm-up note.
 */
class TripRecorderTest {

    private var now = 1_000_000L
    private val recorder = TripRecorder(clock = { now })

    private fun drive(
        samples: Int = 60,
        speedKmh: Double,
        rpm: Double,
        throttle: Double = 15.0,
        mafGs: Double? = 8.0,
        coolant: Double = 90.0,
        gpsSpeedKmh: Double? = null,
        ambientTempC: Double? = null,
        state: String? = null,
        charging: Boolean = false,
    ) {
        repeat(samples) {
            now += 1000
            val readings = buildMap {
                put("Engine RPM", rpm)
                put("Vehicle speed", speedKmh)
                put("Throttle (accelerator) position", throttle)
                if (mafGs != null) put("Air flow (MAF)", mafGs)
                put("Coolant temperature", coolant)
            }
            recorder.onSample(
                TripRecorder.Sample(now, readings, state, gpsSpeedKmh, ambientTempC, charging),
                TripRecorder.Config(displacementL = 1.5),
            )
        }
    }

    @Test
    fun `too-short recording produces no trip`() {
        recorder.start("Test car", "test")
        drive(samples = 10, speedKmh = 50.0, rpm = 2200.0)
        assertNull(recorder.end(TripRecorder.Config()))
    }

    @Test
    fun `highway drive - distance, fuel and road mix are sane`() {
        recorder.start("Test car", "test")
        // 60 s at 100 km/h = 1.67 km; realistic cruise MAF for a 1.5 L petrol at ~2300 rpm
        // is ~16 g/s: 16/14.7 g fuel/s = 3.92 L/h = 3.9 L/100km at 100 km/h.
        drive(samples = 60, speedKmh = 100.0, rpm = 2300.0, throttle = 18.0, mafGs = 16.0)
        val trip = recorder.end(TripRecorder.Config())
        assertNotNull(trip)
        trip!!
        assertTrue("distance was ${trip.distanceKm}", trip.distanceKm in 1.4..2.0)
        assertTrue("l100 was ${trip.litresPer100km}", trip.litresPer100km!! in 3.0..7.0)
        assertTrue("highway share ${trip.highwayPct}", trip.highwayPct > 80)
        assertEquals("MAF", trip.fuelSource)
        assertEquals("OBD", trip.speedSource)
        assertTrue(trip.smoothness in 0..100)
    }

    @Test
    fun `city drive - urban share and stops`() {
        recorder.start("Test car", "test")
        // 30 s stopped, 80 s driving 40 km/h (0.89 km), MAF 8 g/s while moving.
        drive(samples = 30, speedKmh = 0.0, rpm = 820.0, throttle = 0.0, mafGs = 2.5)
        drive(samples = 80, speedKmh = 40.0, rpm = 1500.0, throttle = 12.0, mafGs = 8.0)
        val trip = recorder.end(TripRecorder.Config())!!
        assertTrue("idle ${trip.idlePct}", trip.idlePct in 24..32)
        assertTrue("urban ${trip.urbanPct}", trip.urbanPct in 68..76)
        assertEquals(1, trip.stops)
        assertTrue("l100 ${trip.litresPer100km}", trip.litresPer100km!! in 4.0..9.0)
    }

    @Test
    fun `rev limiter bounces count once each - hysteresis`() {
        recorder.start("Test car", "test")
        // Three bounces above 6000 rpm, dropping below 5500 between each, at low speed.
        repeat(3) {
            drive(samples = 2, speedKmh = 15.0, rpm = 6200.0, throttle = 80.0, mafGs = 20.0)
            drive(samples = 2, speedKmh = 15.0, rpm = 4000.0, throttle = 40.0, mafGs = 12.0)
        }
        drive(samples = 30, speedKmh = 15.0, rpm = 2500.0, throttle = 30.0, mafGs = 8.0)
        val trip = recorder.end(TripRecorder.Config())!!
        assertEquals(3, trip.limiterHits)
        assertTrue(trip.offroadPct > 0)
        assertTrue(trip.notes.any { it.contains("limiter") })
    }

    @Test
    fun `sustained limiter dwell counts one - not one per sample`() {
        recorder.start("Test car", "test")
        drive(samples = 10, speedKmh = 10.0, rpm = 6100.0, throttle = 90.0, mafGs = 25.0)
        drive(samples = 30, speedKmh = 10.0, rpm = 2000.0, throttle = 20.0, mafGs = 6.0)
        val trip = recorder.end(TripRecorder.Config())!!
        assertEquals(1, trip.limiterHits)
    }

    @Test
    fun `wheelspin - OBD vs GPS divergence recorded and noted`() {
        recorder.start("Test car", "test")
        drive(samples = 40, speedKmh = 50.0, rpm = 3000.0, throttle = 60.0, mafGs = 12.0, gpsSpeedKmh = 20.0)
        drive(samples = 20, speedKmh = 45.0, rpm = 2000.0, throttle = 20.0, mafGs = 6.0, gpsSpeedKmh = 45.0)
        val trip = recorder.end(TripRecorder.Config())!!
        assertTrue("wheelspin ${trip.wheelspinS}", trip.wheelspinS >= 30)
        assertTrue(trip.notes.any { it.contains("GPS") })
        assertEquals("OBD+GPS", trip.speedSource)
    }

    @Test
    fun `idle hunting raises the smoothness penalty and adds a note`() {
        recorder.start("Test car", "test")
        var flip = false
        repeat(60) {
            flip = !flip
            drive(samples = 1, speedKmh = 0.0, rpm = if (flip) 700.0 else 1000.0, throttle = 0.0, mafGs = 0.9)
        }
        val trip = recorder.end(TripRecorder.Config())!!
        assertTrue(trip.notes.any { it.contains("Idle hunts") })
        assertTrue("smoothness ${trip.smoothness}", trip.smoothness < 70)
    }

    @Test
    fun `cold engine fuel is tracked separately and noted when dominant`() {
        recorder.start("Test car", "test")
        drive(samples = 45, speedKmh = 30.0, rpm = 1800.0, throttle = 20.0, mafGs = 6.0, coolant = 40.0)
        drive(samples = 15, speedKmh = 30.0, rpm = 1800.0, throttle = 20.0, mafGs = 6.0, coolant = 90.0)
        val trip = recorder.end(TripRecorder.Config())!!
        assertTrue("cold ${trip.coldFuelLitres} warm fuel ${trip.fuelLitres}", trip.coldFuelLitres > 0)
        assertTrue(trip.notes.any { it.contains("cold-engine enrichment") || it.contains("warm-up") })
    }

    @Test
    fun `MAP fallback labels the fuel source as an estimate`() {
        recorder.start("Test car", "test")
        var t = 0
        repeat(60) {
            t += 1000
            now += 1000
            val readings = mapOf(
                "Engine RPM" to 2000.0,
                "Vehicle speed" to 50.0,
                "Throttle (accelerator) position" to 15.0,
                "Intake manifold pressure" to 60.0,
                "Intake air temperature" to 25.0,
                "Coolant temperature" to 90.0,
            )
            recorder.onSample(TripRecorder.Sample(now, readings, null), TripRecorder.Config(displacementL = 1.6))
        }
        val trip = recorder.end(TripRecorder.Config())!!
        assertTrue(trip.fuelSource, trip.fuelSource == "MAP estimate")
        assertTrue(trip.notes.any { it.contains("MAP") })
        assertTrue(trip.litresPer100km!! in 3.0..20.0)
    }

    @Test
    fun `describe renders a human summary`() {
        recorder.start("Dacia Sandero 1.5 dCi", "dacia_sandero_1.5_k9k")
        drive(samples = 60, speedKmh = 60.0, rpm = 1800.0, mafGs = 4.0)
        val trip = recorder.end(TripRecorder.Config())!!
        val text = trip.describe()
        assertTrue(text.contains("Dacia Sandero"))
        assertTrue(text.contains("km in"))
        assertTrue(text.contains("Road:"))
        assertTrue(text.contains("smoothness"))
    }

    @Test
    fun `liveLine shows recording progress`() {
        recorder.start("Test car", "test")
        assertNull(recorder.liveLine())
        drive(samples = 5, speedKmh = 40.0, rpm = 1600.0, mafGs = 3.0)
        val live = recorder.liveLine()
        assertNotNull(live)
        assertTrue(live!!.contains("recording"))
        assertTrue(live.contains("km"))
    }

    @Test
    fun `reset clears everything`() {
        recorder.start("Test car", "test")
        drive(samples = 40, speedKmh = 50.0, rpm = 2200.0, mafGs = 6.0)
        recorder.reset()
        assertNull(recorder.end(TripRecorder.Config()))
        assertNull(recorder.liveLine())
    }
}
