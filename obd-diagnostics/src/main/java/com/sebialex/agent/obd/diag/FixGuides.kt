package com.sebialex.agent.obd.diag

/**
 * Offline DIY walkthroughs for the most common fault codes. Pure Kotlin, no I/O - the content
 * ships with the app and is always available without internet. Each guide is deliberately
 * generic-to-the-code (not to one engine): ordered zero-cost-first, with the exact post-fix
 * values that confirm the repair. The agent's car_data tool attaches the matching guide when a
 * stored DTC has one.
 */
object FixGuides {

    data class Guide(
        val code: String,
        val title: String,
        /** The one-line "what this code actually means". */
        val meaning: String,
        /** Ordered checks, cheapest/likeliest first. */
        val steps: List<String>,
        /** Post-fix verification targets. */
        val verify: List<String>,
    )

    private val guides: Map<String, Guide> = listOf(
        Guide(
            "P0171", "System too lean (bank 1)",
            "The ECU had to add a lot of fuel to keep the lambda happy - unmetered air is entering after the MAF/MAP sensor, or fuel delivery is weak.",
            listOf(
                "Inspect vacuum hoses and the intake boot for cracks/hisses (engine running, listen and feel) - brake booster hose and PCV are the classics.",
                "Clean the MAF sensor (MAF-specific cleaner, never touch the wire) or the MAP sensor + its passage; a dirty sensor under-reports air.",
                "Check the air filter box and intake ducts for loose clamps after any recent work.",
                "Check the PCV valve and dipstick/oil cap seals - a torn diaphragm leaks unmetered air.",
                "Watch live trims at warm idle: lean at idle but normal at 2500 rpm points to a vacuum leak; lean everywhere points to fuel delivery (pump/filter/injectors) or a lazy front O2 sensor.",
                "Check fuel pressure if the trim stays lean at all rpm (log fuel_rail_pressure on diesels).",
            ),
            listOf(
                "STFT at warm idle back inside ±8%",
                "LTFT trending back toward ±5% over a few drives",
                "Front O2 oscillating 0.1-0.9 V again",
            ),
        ),
        Guide(
            "P0299", "Turbocharger underboost",
            "The ECU asked for more boost than it saw - a leak, a stuck/wastegate issue, or a clogged air path.",
            listOf(
                "Inspect every intercooler hose and clamp for splits/oil traces (oil film marks the leak point).",
                "Check/clean the boost pressure solenoid (N75) and its vacuum lines; swap-test with a known-good hose.",
                "Inspect the wastegate actuator rod moves freely; check for a stuck-open VNT mechanism (diesel: carboned vanes).",
                "Check the air filter and DPF/cat for clogging (a blocked exhaust reads as underboost).",
                "Live check: log MAP at full load in 3rd gear - it should reach the ECU's target (usually 1800-2500 hPa absolute on these engines); a MAP that plateaus early = leak or stuck vanes.",
            ),
            listOf(
                "MAP reaches boost target at full load (watch live)",
                "No pending P0299 after a hard pull",
                "Boost solenoid duty cycle within normal range",
            ),
        ),
        Guide(
            "P0401", "EGR insufficient flow",
            "The commanded EGR opening did not produce the expected airflow change - carbon buildup, a stuck valve, or a clogged passage.",
            listOf(
                "Remove and clean the EGR valve + intake ports (carbon is normal; use carb cleaner, do not scratch the seat).",
                "Check the EGR vacuum solenoid/hoses (vacuum types) or the electrical connector (electronic types).",
                "Live check: command EGR at warm idle (or drive) and watch MAP/intake flow rise - no change = stuck closed.",
                "On diesels also check the DPF differential pressure lines for soot-blocked hoses.",
            ),
            listOf(
                "EGR error (mode 01 PID 2C) responding when commanded",
                "MAP rises ~5-10 kPa at idle when EGR opens",
                "No pending P0401 after mixed driving",
            ),
        ),
        Guide(
            "P0128", "Coolant thermostat below regulating temperature",
            "The engine did not reach the expected coolant temperature in the expected time - usually a thermostat stuck open.",
            listOf(
                "Compare coolant vs. ambient at cold start: warm-up should reach 80-90°C within ~10-15 min of city driving (a bit more in freezing weather).",
                "Feel the upper radiator hose: if it warms up immediately from cold start, the thermostat is stuck open.",
                "Verify coolant level and that the fan is not running constantly from cold (wiring/fault can fake this).",
                "Replace the thermostat (and gasket); use the correct temperature rating for the engine.",
            ),
            listOf(
                "Coolant 85-95°C maintained at cruise after ~10-15 min",
                "Upper radiator hose stays cold until the thermostat opens, then warms",
                "No pending P0128 on the next cold drive",
            ),
        ),
        Guide(
            "P0420", "Catalyst efficiency below threshold (bank 1)",
            "The rear O2 sensor tracks the front too closely - the catalyst is not storing oxygen. Sensors can also fake this.",
            listOf(
                "Rule out the cheap causes first: exhaust leaks before the rear sensor, a lazy/contaminated O2 sensor, and misfires (P030x codes) that overload the cat.",
                "Live check warm idle: rear O2 should sit steady ~0.6-0.8 V while the front oscillates. A rear that copies the front's swings = weak cat or lazy sensor.",
                "Check engine温度 and DTC history - prolonged rich running/misfires kill cats; fix the cause before the cat.",
                "If all checks pass and the cat is genuinely weak: replacement is the fix (OEM-grade, not the cheapest).",
            ),
            listOf(
                "Rear O2 steady at warm idle while front oscillates",
                "No pending P0420 after a full warm drive cycle",
            ),
        ),
        Guide(
            "P0300", "Random/multiple cylinder misfire",
            "Not one injector or coil - something shared: ignition power, fuel supply, vacuum, or (on diesels) compression/injector balance.",
            listOf(
                "Read all live data warm: which PIDs misbehave (trims, rail pressure, RPM smoothness)?",
                "Inspect spark plugs/coils (petrol): cracks, gaps, oil fouling; swap-test a coil onto another cylinder to see if the misfire follows.",
                "Check for vacuum leaks (lean misfire) and the PCV system.",
                "On diesels: run the injector correction values (CLIP/VCDS-level tool) - one outlier injector is the usual cause.",
                "Check compression if misfire follows one cylinder regardless of parts swapped.",
            ),
            listOf(
                "Steady idle RPM (no sawtooth) at warm idle",
                "No misfire counters advancing (mode 06 if supported)",
                "Trims inside ±8%",
            ),
        ),
        Guide(
            "P0087", "Fuel rail pressure too low",
            "The high-pressure pump or its supply is not keeping the requested rail pressure - filters, air leaks into the supply, or pump wear.",
            listOf(
                "Replace the fuel filter first (cheap, and clogging is the most common cause on diesels).",
                "Inspect the low-pressure supply lines and the primer pump for air leaks (air in diesel = pressure dips).",
                "Live check: log fuel_rail_pressure at idle and 2500 rpm - idle should sit in the profile's healthy band and track the ECU target at load.",
                "If low pressure persists with a fresh filter: pressure regulator/volume valve or HP pump wear - measured with a live pressure-vs-target comparison.",
            ),
            listOf(
                "Rail pressure at idle inside the profile's healthy range",
                "Rail pressure tracks the target under load (deviation < ~100 bar transient)",
                "No pending P0087 under full-load pulls",
            ),
        ),
        Guide(
            "P0234", "Turbocharger overboost",
            "Boost exceeded the safe target - usually a stuck-closed wastegate/VNT mechanism or a blocked/sticking boost solenoid.",
            listOf(
                "Check the wastegate/VNT mechanism moves freely (carbon jams diesel VNT vanes near closed = overboost spike).",
                "Inspect the boost control solenoid and hoses for blockage/melt.",
                "Live check: log MAP during acceleration - a spike past the target then the code = mechanical sticking.",
                "Clean or replace the solenoid; free the VNT (soak + work the linkage) before considering a turbo rebuild.",
            ),
            listOf(
                "MAP tracks target without spikes at full load",
                "No pending P0234 on hard acceleration",
            ),
        ),
        Guide(
            "P2002", "DPF efficiency below threshold",
            "The DPF is not filtering/regenerating as expected - often an over-frequent-short-trips pattern, a clogged filter, or differential-pressure sensor issues.",
            listOf(
                "Check the differential-pressure sensor hoses for soot/condensation blockage first (cheap and common).",
                "Live check: DPF differential pressure at warm idle should be low (a few tens of hPa); high idle pressure = soot-loaded DPF.",
                "Try a forced/active regeneration: a sustained highway drive at 2000-2500 rpm for 20-30 min (or the diagnostic tool's forced regen).",
                "If pressure stays high after regen attempts and ash load is old: DPF cleaning or replacement.",
            ),
            listOf(
                "Differential pressure at warm idle in the low tens of hPa",
                "Regeneration completes (soot mass estimate drops, exhaust temp spikes observed)",
                "No pending P2002 after mixed driving with a proper highway run weekly",
            ),
        ),
        Guide(
            "P0101", "MAF sensor range/performance",
            "The MAF reading does not match what the model expects - contamination, intake leak after the sensor, or wiring.",
            listOf(
                "Clean the MAF wire with MAF-specific cleaner (never touch or brush the wire).",
                "Inspect the intake tract after the MAF for cracks/loose clamps (unmetered air reads as MAF under-reporting).",
                "Live check: warm idle MAF should be ~1.5-5 g/s on a small petrol (diesel similar at idle); full load should scale with rpm (roughly 0.8-1 g/s per litre displacement per 1000 rpm at full load).",
                "Check the connector for corrosion/bent pins; wiggle-test while idle watching the reading.",
            ),
            listOf(
                "Idle MAF inside the profile's healthy range",
                "Trims back inside ±8% (a lying MAF forces trim corrections)",
                "No pending P0101",
            ),
        ),
        Guide(
            "P0135", "O2 sensor heater circuit (bank 1 sensor 1)",
            "The sensor's internal heater is not working - open heater, wiring, or the fuse/relay.",
            listOf(
                "Check the O2 heater fuse and the connector at the sensor (melted/-.greased pins are common near the exhaust).",
                "Measure the heater resistance at the sensor pins (typically a few ohms; open = dead sensor).",
                "Check for exhaust leaks around the sensor (they cook connectors).",
                "Replace the sensor if the heater is open; repair wiring if the fuse blows again.",
            ),
            listOf(
                "O2 sensor reaches oscillation within ~30 s of cold start",
                "Open-loop closes to closed-loop quickly after start",
                "No pending P0135",
            ),
        ),
        Guide(
            "DF053", "Rail pressure sensor value (Renault/Dacia diesel)",
            "The ECU sees rail pressure outside what it commanded - sensor drift, fuel supply issues, or regulator (IMV) sticking.",
            listOf(
                "Replace the fuel filter and prime properly (air in the system is the #1 cause on K9K).",
                "Live check: rail pressure at warm idle vs the profile's healthy band; watch for dips at idle that follow the fuel level dropping in the filter.",
                "Check the IMV/regulator connector and wiring (corrosion mimics sensor faults).",
                "If pressure is stable but the code returns with 'sensor' wording: compare rail pressure at idle to a known-good reading or a mechanical gauge before condemning the sensor.",
            ),
            listOf(
                "Rail pressure stable at idle inside the healthy band",
                "No dips when hot or at low fuel level",
                "No pending DF053 after mixed driving",
            ),
        ),
    ).associateBy { it.code }

    /** The walkthrough for a code, or null. Also resolves VAG 5-digit codes to their P-code. */
    fun guideFor(code: String): Guide? = guides[code.uppercase()] ?: guides[code.uppercase().replaceFirst("1", "P0", ignoreCase = false)]

    /** All bundled codes, for display. */
    fun codes(): Set<String> = guides.keys
}
