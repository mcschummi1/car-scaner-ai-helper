package com.sebialex.agent.obd.diag

import com.sebialex.agent.obd.elm327.Elm327Protocol
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Builds the mechanic report: a plain-text, print-ready summary of everything the app knows
 * about the car - snapshot with bands, fault codes with fix guides, the frozen frame, recent
 * trips and the replaced-parts memory. Hand-off is a plain share intent; no account, no cloud.
 */
object ReportBuilder {

    fun build(
        snapshot: DiagnosticSnapshot?,
        dtcs: List<Elm327Protocol.Dtc>,
        freezeFrame: Elm327Protocol.FreezeFrame?,
        trips: List<TripRecorder.TripSummary>,
        replacedParts: List<String>,
    ): String = buildString {
        appendLine("=== CAR DIAGNOSTIC REPORT ===")
        appendLine("Generated: ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())}")
        appendLine("App: Car Scanner AI Helper")
        appendLine()
        if (snapshot == null) {
            appendLine("No diagnostic snapshot available - connect the scanner and run Diagnose & Fix first.")
            return@buildString
        }
        appendLine("Vehicle: ${snapshot.vehicle}")
        appendLine("Engine: ${snapshot.engineCode} (${snapshot.fuel})")
        appendLine("State: ${snapshot.stateLabel}")
        snapshot.batteryVoltage?.let { appendLine("Battery/adapter: %.1f V".format(it)) }
        appendLine("Taken: ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(snapshot.takenAtMs))}")
        appendLine()

        appendLine("--- LIVE READINGS ---")
        snapshot.readings.forEach { appendLine("  $it") }
        appendLine()

        if (snapshot.anomalies.isNotEmpty()) {
            appendLine("--- FINDINGS (critical listed even when the engine runs fine) ---")
            snapshot.anomalies.forEach { appendLine("  ! $it") }
            appendLine()
        }

        appendLine("--- FAULT CODES ---")
        if (dtcs.isEmpty() && snapshot.dtcs.isEmpty()) {
            appendLine("  none stored")
        } else {
            val codes = dtcs.ifEmpty {
                snapshot.dtcs.map { entry ->
                    Elm327Protocol.Dtc(
                        entry.code,
                        Elm327Protocol.Dtc.Status.entries.firstOrNull { it.name.equals(entry.status, true) }
                            ?: Elm327Protocol.Dtc.Status.CONFIRMED,
                    )
                }
            }
            codes.forEach { code ->
                appendLine("  ${code.code} (${code.status.name.lowercase()})")
                snapshot.dtcDescriptions[code.code]?.let {
                    appendLine("    meaning: $it")
                }
                    FixGuides.guideFor(code.code)?.let { guide ->
                        appendLine("    fix guide: ${guide.title}")
                        guide.steps.forEachIndexed { i, step -> appendLine("      ${i + 1}. $step") }
                        appendLine("    verify: ${guide.verify.joinToString("; ")}")
                    }
                }
        }
        appendLine()

        freezeFrame?.let {
            appendLine("--- FREEZE FRAME (conditions when the fault stored) ---")
            it.describe().lines().forEach { line -> appendLine("  $line") }
            appendLine()
        }

        if (trips.isNotEmpty()) {
            appendLine("--- TRIP JOURNAL (newest first) ---")
            trips.take(5).forEach { trip ->
                trip.describe().lines().forEach { line -> appendLine("  $line") }
                appendLine()
            }
        }

        appendLine("--- PARTS ALREADY REPLACED ---")
        if (replacedParts.isEmpty()) appendLine("  (none recorded)")
        else replacedParts.forEach { appendLine("  - $it") }
        appendLine()

        appendLine("--- END OF REPORT ---")
    }
}
