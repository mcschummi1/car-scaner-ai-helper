package com.sebialex.agent.obd.diag

import kotlin.math.abs
import kotlin.math.max

/**
 * Trip Journal recorder: pure logic, no Android imports (unit-testable).
 *
 * Feed it one sample per second-ish while the adapter is connected; [end] produces the trip
 * summary. Everything is captured continuously, no button. Design notes:
 *
 *  - Road classification uses speed + throttle + RPM patterns, never fuel. Four classes:
 *    urban, mixed, highway, off-road/heavy-load (low speed + high throttle + RPM near the
 *    limiter - the "rev-limiter in a field" fingerprint that speed alone misreads as city).
 *  - Speed has two sources: the ECU's wheelspeed (OBD 011D) and GPS. They disagree when the
 *    wheels spin or the car slides - the delta is itself recorded as a feature.
 *  - Fuel comes from MAF when the car has one, otherwise estimated from MAP + IAT + RPM
 *    (speed-density), always labeled as an estimate. Cold-engine enrichment (coolant below
 *    70 C) is tracked separately so winter trips don't read as "suddenly drinks more".
 *  - Weather (ambient temp via OBD 0146, optionally an online snapshot) is attached to the
 *    trip so warm-up behavior and consumption get the right expectations.
 */
class TripRecorder(
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    data class Sample(
        val timeMs: Long,
        val readings: Map<String, Double>,
        val state: String?,
        /** GPS speed in km/h, null when GPS is off/denied. */
        val gpsSpeedKmh: Double? = null,
        /** Outside temperature C (OBD 0146 ambient or a weather report), null when unknown. */
        val ambientTempC: Double? = null,
        val charging: Boolean = false,
    )

    data class TripSummary(
        val vehicle: String,
        val profileId: String,
        val startedAtMs: Long,
        val endedAtMs: Long,
        val durationS: Long,
        /** OBD (wheelspeed) distance. */
        val distanceKm: Double,
        /** GPS distance, null without GPS. */
        val gpsDistanceKm: Double? = null,
        val fuelLitres: Double,
        /** Litres/100km from warm-engine fuel only; null when no distance. */
        val litresPer100km: Double?,
        /** Litres burned while the engine was cold (coolant < 70 C). */
        val coldFuelLitres: Double,
        val idlePct: Int,
        val urbanPct: Int,
        val mixedPct: Int,
        val highwayPct: Int,
        val offroadPct: Int,
        val stops: Int,
        /** 0-100 engine smoothness score over the whole trip. */
        val smoothness: Int,
        /** Seconds of wheelspin-like OBD-vs-GPS speed divergence. */
        val wheelspinS: Int = 0,
        /** RPM near-limiter events (the "ding ding ding" counter). */
        val limiterHits: Int = 0,
        /** Fuel source description: "MAF" or "MAP estimate". */
        val fuelSource: String = "MAF",
        val speedSource: String = "OBD",
        val ambientTempC: Double?,
        /** Detector findings, human sentences. */
        val notes: List<String>,
        /** Charging fraction of the trip (0-100) - phone plugged in while driving. */
        val chargingPct: Int = 0,
    ) {
        /** One-paragraph human view of a stored trip (trip list, agent car_trips output). */
        fun describe(): String = buildString {
            append(vehicle)
            append(": ")
            append(fmt(distanceKm)).append(" km in ")
            val m = durationS / 60
            append(m / 60).append("h ").append(m % 60).append("m")
            append(", ").append(fmt(fuelLitres)).append(" L")
            litresPer100km?.let { append(" (").append(fmt(it)).append(" L/100km warm)") }
            append("; smoothness ").append(smoothness).append("/100")
            append("\nRoad: ").append(idlePct).append("% idle, ").append(urbanPct).append("% urban, ")
            append(mixedPct).append("% mixed, ").append(highwayPct).append("% highway")
            if (offroadPct > 0) append(", ").append(offroadPct).append("% off-road/heavy")
            append("; ").append(stops).append(" stops; fuel: ").append(fuelSource)
            append("; speed: ").append(speedSource)
            if (wheelspinS > 0) append("; wheelspin ").append(wheelspinS).append("s")
            if (limiterHits > 0) append("; ").append(limiterHits).append(" limiter events")
            if (chargingPct > 50) append("; phone charging")
            ambientTempC?.let { append("\nAmbient ").append(fmt(it)).append("\u00b0C") }
            if (notes.isNotEmpty()) {
                append("\nNotes: ")
                notes.forEachIndexed { i, n -> if (i > 0) append("; "); append(n) }
            }
        }
    }

    data class Config(
        /** Fuel: air-fuel ratio and density per fuel type. */
        val afr: Double = 14.7,
        val fuelDensityGL: Double = 745.0,
        /** Volumetric efficiency for the MAP speed-density fallback. */
        val volumetricEfficiency: Double = 0.85,
        /** Engine displacement in litres (for the MAP fallback); null = no MAP estimate. */
        val displacementL: Double? = null,
        /** RPM treated as "bouncing off the limiter" (the ding-ding-ding counter). */
        val limiterRpm: Double = 6000.0,
        /** Fuel-cost per litre, for the money view (null = not configured). */
        val fuelPricePerLitre: Double? = null,
    )

    private var startedAtMs = 0L
    private var lastSampleMs = 0L
    private var vehicle = ""
    private var profileId = ""

    private var obdDistanceKm = 0.0
    private var gpsDistanceKm = 0.0
    private var gpsSamples = 0
    private var warmFuelG = 0.0
    private var coldFuelG = 0.0
    private var idleSamples = 0
    private var urbanSamples = 0
    private var mixedSamples = 0
    private var highwaySamples = 0
    private var offroadSamples = 0
    private var stops = 0
    private var wasMoving = false
    private var wheelspinSamples = 0
    private var limiterHits = 0
    private var chargingSamples = 0
    private var totalSamples = 0
    private var usedMaf = false
    private var usedMapEstimate = false
    private var lastGpsSpeed: Double? = null
    private var lastObdSpeed: Double? = null
    private var ambient: Double? = null
    private val idleRpms = ArrayList<Double>()
    private val trims = ArrayList<Double>()
    private var throttleWasHigh = false
    private var throttleDropMs = -1L
    private val throttleSettleTimes = ArrayList<Long>()
    private var coldStartCoolant: Double? = null
    private var warmupS: Long = -1
    private var maxRpmSeen = 0.0
    private var wasAtLimiter = false

    @Synchronized
    fun start(vehicle: String, profileId: String) {
        this.vehicle = vehicle
        this.profileId = profileId
        startedAtMs = clock()
        lastSampleMs = 0
    }

    @Synchronized
    fun onSample(s: Sample, config: Config) {
        if (startedAtMs == 0L) return
        val dtS = if (lastSampleMs == 0L) 1.0 else (s.timeMs - lastSampleMs) / 1000.0
        if (dtS <= 0 || dtS > 30) { // clock jump or resume: do not integrate across it
            lastSampleMs = s.timeMs
            return
        }
        lastSampleMs = s.timeMs
        totalSamples++

        val rpm = s.readings["Engine RPM"]
        val speed = s.readings["Vehicle speed"] // OBD wheelspeed
        val throttle = s.readings["Throttle (accelerator) position"] ?: s.readings["Accelerator pedal position"]
            ?: s.readings["Throttle (accelerator)"] ?: s.readings["Accelerator position"]
            ?: s.readings["Accelerator pedal"] ?: s.readings["Throttle position"]
        val coolant = s.readings["Coolant temperature"]
        val mapKpa = s.readings["Intake manifold pressure"]
        val iat = s.readings["Intake air temperature"]
        val maf = s.readings["Air flow (MAF)"]
        s.ambientTempC?.let { ambient = it } ?: iat?.let { if (speed == null || speed < 5.0) ambient = it }

        // ---- speeds: OBD wheelspeed vs GPS
        val gpsSpeed = s.gpsSpeedKmh
        if (gpsSpeed != null) gpsSamples++
        if (speed != null && gpsSpeed != null) {
            val delta = abs(speed - gpsSpeed)
            if (delta > WHEELSPIN_DELTA_KMH) wheelspinSamples++
        }
        val movingSpeed = gpsSpeed ?: speed
        if (movingSpeed != null) {
            obdDistanceKm += (speed ?: 0.0) * dtS / 3600.0
            gpsDistanceKm += gpsSpeed?.let { it * dtS / 3600.0 } ?: 0.0
            lastObdSpeed = speed
            lastGpsSpeed = gpsSpeed
        }

        // ---- stops
        if ((movingSpeed ?: 0.0) >= MOVING_KMH) {
            if (!wasMoving && totalSamples > 1) stops++
            wasMoving = true
        } else {
            wasMoving = false
        }

        // ---- road classification (speed + throttle + rpm, never fuel)
        val spd = movingSpeed ?: 0.0
        val thr = throttle ?: 0.0
        val isOffroadish = spd < 20.0 && thr > 45.0 && rpm != null && rpm > 2000.0
        when {
            spd < MOVING_KMH -> idleSamples++
            isOffroadish -> offroadSamples++
            spd <= 50.0 -> urbanSamples++
            spd <= 90.0 -> mixedSamples++
            else -> highwaySamples++
        }
        // Limiter detection with hysteresis: one hit per bounce, not one per sample held at redline.
        if (rpm != null) {
            if (rpm >= config.limiterRpm && !wasAtLimiter) limiterHits++
            wasAtLimiter = rpm >= config.limiterRpm - LIMITER_HYSTERESIS_RPM
        }
        if (rpm != null && rpm > maxRpmSeen) maxRpmSeen = rpm

        // ---- fuel
        val fuelGs = when {
            maf != null -> { usedMaf = true; maf / config.afr }
            mapKpa != null && iat != null && rpm != null && config.displacementL != null -> {
                usedMapEstimate = true
                val tK = iat + 273.15
                val airGs = (mapKpa * 1000.0) * (config.displacementL / 1000.0) * config.volumetricEfficiency /
                    (287.0 * tK) * 1000.0 * rpm / 120.0
                airGs / config.afr
            }
            else -> null
        }
        if (fuelGs != null) {
            val grams = fuelGs * dtS
            val cold = (coolant ?: 80.0) < COLD_ENGINE_C
            if (cold) coldFuelG += grams else warmFuelG += grams
        }

        // ---- smoothness inputs
        if (rpm != null && (spd ?: 0.0) < MOVING_KMH && throttle != null && throttle < 3.0) idleRpms.add(rpm)
        listOf("Short term fuel trim", "Long term fuel trim").forEach { t ->
            s.readings[t]?.let { trims.add(it) }
        }

        // ---- sticky throttle detector: high throttle -> release, time for RPM to settle
        if (throttle != null && rpm != null) {
            if (throttle > 10.0) {
                throttleWasHigh = true
                throttleDropMs = -1
            } else if (throttleWasHigh && throttle < 2.0) {
                if (throttleDropMs < 0) throttleDropMs = s.timeMs
                if (rpm <= (lastIdleRpm + SETTLE_RPM_MARGIN)) {
                    val settleMs = s.timeMs - throttleDropMs
                    if (settleMs in 1..5000) throttleSettleTimes.add(settleMs)
                    throttleWasHigh = false
                }
            }
        }
        if (spd == 0.0 && rpm != null) lastIdleRpm = rpm

        // ---- warm-up
        if (coldStartCoolant == null && coolant != null) coldStartCoolant = coolant
        if (warmupS < 0 && coolant != null && coolant >= 80.0 && (coldStartCoolant ?: 99.0) < 70.0) {
            warmupS = ((s.timeMs - startedAtMs) / 1000).toInt().toLong()
        }

        if (s.charging) chargingSamples++
    }

    private var lastIdleRpm = 800.0

    /** Live banner text while recording ("recording - 12.4 km, 0.8 L"), null before data. */
    @Synchronized
    fun liveLine(): String? {
        if (startedAtMs == 0L || totalSamples == 0) return null
        return "recording - ${fmt(obdDistanceKm)} km, ${fmt((warmFuelG + coldFuelG) / 1000.0)} L"
    }

    /** Ends the trip and returns the summary (null when there was essentially nothing recorded). */
    @Synchronized
    fun end(config: Config): TripSummary? {
        if (totalSamples < MIN_SAMPLES) return null
        val endedAt = clock()
        val durationS = ((endedAt - startedAtMs) / 1000).coerceAtLeast(1)
        val n = totalSamples.coerceAtLeast(1)
        val fuelL = (warmFuelG + coldFuelG) / 1000.0
        val distance = obdDistanceKm
        val l100 = if (distance >= 0.5 && warmFuelG > 0) warmFuelG / 1000.0 / distance * 100.0 else null

        val idlePct = idleSamples * 100 / n
        val urbanPct = urbanSamples * 100 / n
        val mixedPct = mixedSamples * 100 / n
        val highwayPct = highwaySamples * 100 / n
        val offroadPct = offroadSamples * 100 / n

        // smoothness: idle RPM coefficient of variation + trim deviation + limiter hits
        val cv = if (idleRpms.size >= 10) {
            val mean = idleRpms.sum() / idleRpms.size
            val variance = idleRpms.sumOf { (it - mean) * (it - mean) } / idleRpms.size
            kotlin.math.sqrt(variance) / mean
        } else 0.0
        val worstTrim = trims.maxOrNull()?.let { max(it, -it) } ?: 0.0
        val smoothness = (100 - (cv * 400).toInt() - (max(0.0, worstTrim - 8.0) * 3).toInt() -
            limiterHits * 2 - wheelspinSamples * 100 / n).coerceIn(0, 100)

        val notes = ArrayList<String>()
        if (idleRpms.size >= 10 && cv > 0.06) notes += "Idle hunts (RPM varies ±${(cv * 100).toInt()}% at idle)"
        val slowSettles = throttleSettleTimes.count { it > STICKY_THROTTLE_MS }
        if (slowSettles >= 3) notes += "Throttle returns slowly: $slowSettles lifts took >${STICKY_THROTTLE_MS / 1000}s to settle RPM"
        val worst = trims.maxOrNull()
        if (worst != null && abs(worst) > 12.0) notes += "Fuel trim peaked at ${fmt(worst)}% - check for vacuum leaks or fuel delivery"
        if (warmupS > 0 && warmupS > (if ((ambient ?: 20.0) < 5.0) 480 else 300)) {
            notes += "Warm-up took ${warmupS}s at ~${ambient?.let { fmt(it) } ?: "?"}°C ambient - thermostat may be stuck open"
        }
        if (wheelspinSamples * 100 / n >= 2) {
            notes += "OBD and GPS speed diverged for ${wheelspinSamples}s - wheelspin/sliding or speed-sensor issue"
        }
        if (limiterHits >= 3) notes += "$limiterHits near-limiter events at low speed (off-road / heavy load driving)"
        if (usedMapEstimate && !usedMaf) notes += "Fuel consumption estimated from MAP (no MAF on this engine) - treat as approximate"
        if (coldFuelG > warmFuelG * 0.5 && warmFuelG > 0) {
            notes += "Significant cold-engine enrichment (${fmt(coldFuelG / 1000.0)} L of ${fmt(fuelL)} L total)"
        }

        val speedSource = when {
            gpsSamples > n / 2 && lastObdSpeed != null -> "OBD+GPS"
            gpsSamples > n / 2 -> "GPS"
            else -> "OBD"
        }
        return TripSummary(
            vehicle = vehicle,
            profileId = profileId,
            startedAtMs = startedAtMs,
            endedAtMs = endedAt,
            durationS = durationS,
            distanceKm = distance,
            gpsDistanceKm = if (gpsSamples > 0) gpsDistanceKm else null,
            fuelLitres = fuelL,
            litresPer100km = l100,
            coldFuelLitres = coldFuelG / 1000.0,
            idlePct = idlePct,
            urbanPct = urbanPct,
            mixedPct = mixedPct,
            highwayPct = highwayPct,
            offroadPct = offroadPct,
            stops = stops,
            smoothness = smoothness,
            wheelspinS = wheelspinSamples,
            limiterHits = limiterHits,
            fuelSource = if (usedMapEstimate && !usedMaf) "MAP estimate" else "MAF",
            speedSource = speedSource,
            ambientTempC = ambient,
            notes = notes,
            chargingPct = chargingSamples * 100 / n,
        )
    }

    @Synchronized
    fun reset() {
        startedAtMs = 0; lastSampleMs = 0; vehicle = ""; profileId = ""
        obdDistanceKm = 0.0; gpsDistanceKm = 0.0; gpsSamples = 0
        warmFuelG = 0.0; coldFuelG = 0.0
        idleSamples = 0; urbanSamples = 0; mixedSamples = 0; highwaySamples = 0; offroadSamples = 0
        stops = 0; wasMoving = false; wheelspinSamples = 0; limiterHits = 0
        chargingSamples = 0; totalSamples = 0
        usedMaf = false; usedMapEstimate = false
        lastGpsSpeed = null; lastObdSpeed = null; ambient = null
        idleRpms.clear(); trims.clear(); throttleSettleTimes.clear()
        throttleWasHigh = false; throttleDropMs = -1
        coldStartCoolant = null; warmupS = -1; maxRpmSeen = 0.0; lastIdleRpm = 800.0
        wasAtLimiter = false
    }

    companion object {
        const val MOVING_KMH = 3.0
        const val COLD_ENGINE_C = 70.0
        const val WHEELSPIN_DELTA_KMH = 12.0
        const val SETTLE_RPM_MARGIN = 150.0
        const val STICKY_THROTTLE_MS = 1200L
        const val MIN_SAMPLES = 30 // ~30 s of data minimum for a meaningful trip
        /** Below this distance past the limiter the throttle is still considered pinned there. */
        const val LIMITER_HYSTERESIS_RPM = 500.0

        private fun fmt(v: Double): String =
            if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(v).trimEnd('0').trimEnd('.')
    }
}
