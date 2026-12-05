package com.sebialex.agent.obd.diag

/**
 * Process-wide bridge from the car scanner to the chat agent: the scanner stores its latest
 * diagnostic snapshot here, and the agent's `car_data` tool reads it. Not persisted - the data
 * lives as long as the process (a fresh scan refreshes it).
 */
object CarDataHub {
    @Volatile
    var latest: DiagnosticSnapshot? = null
        private set

    fun update(snapshot: DiagnosticSnapshot?) {
        if (snapshot != null) latest = snapshot
    }

    /** Forgets the stored snapshot (used between test runs; not called by the app). */
    fun clear() {
        latest = null
    }

    /** Plain-text summary for the agent's car_data tool, or null when nothing was scanned yet. */
    fun report(): String? {
        val s = latest ?: return null
        val ageMin = (System.currentTimeMillis() - s.takenAtMs) / 60000
        return buildString {
            appendLine("Latest scan: ${s.vehicle}, engine ${s.engineCode} (${s.fuel}), taken $ageMin min ago")
            appendLine("Operating state: ${s.stateLabel}")
            s.batteryVoltage?.let { appendLine("Battery/adapter voltage: %.1f V".format(it)) }
            if (s.readings.isNotEmpty()) {
                appendLine("Readings:")
                s.readings.forEach { appendLine("- $it") }
            }
            if (s.anomalies.isNotEmpty()) {
                appendLine("Anomalies:")
                s.anomalies.forEach { appendLine("- $it") }
            }
            if (s.dtcs.isEmpty()) appendLine("Fault codes: none stored")
            else {
                appendLine("Fault codes:")
                s.dtcs.forEach { d ->
                    val desc = s.dtcDescriptions[d.code]
                    appendLine("- ${d.code} (${d.status})" + (desc?.let { " - $it" } ?: ""))
                }
            }
            if (s.alreadyReplaced.isNotEmpty()) {
                appendLine("Already replaced by the user (exclude as causes):")
                s.alreadyReplaced.forEach { appendLine("- $it") }
            }
            if (s.cachedNotes.isNotEmpty()) {
                appendLine("Notes from earlier diagnosis sessions:")
                s.cachedNotes.forEach { appendLine("- $it") }
            }
        }.trimEnd()
    }
}
