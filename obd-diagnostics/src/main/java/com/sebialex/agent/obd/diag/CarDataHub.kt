package com.sebialex.agent.obd.diag

/**
 * Process-wide bridge from the car scanner to the chat agent:
 *
 *  - `latest` holds the newest full diagnostic snapshot (as before).
 *  - `addSample` collects a lightweight ~1-per-second history of all readings while the scanner
 *    polls - no button, no tool call, it just accumulates while the screen is open. The agent's
 *    `car_live_data` tool reads this buffer to report trends over a chosen window.
 *  - The history is in-memory only (a rolling window); long-term storage is the Trip Journal's
 *    job (disk-backed).
 */
object CarDataHub {
    /** One lightweight sample: all current readings by PID label, plus the operating state. */
    class Sample(
        val timeMs: Long,
        /** PID label -> decoded value (labels are stable per profile). */
        val readings: Map<String, Double>,
        /** Operating-state label at sample time ("Warm idle (...)"), null when unknown. */
        val state: String?,
    )

    @Volatile
    var latest: DiagnosticSnapshot? = null
        private set

    /** Injected clock for tests; production uses the system clock. */
    internal var clock: () -> Long = { System.currentTimeMillis() }

    private val history = ArrayDeque<Sample>()
    private val units = HashMap<String, String>()
    private var lastStoredMs = 0L

    /** Keep at most this many samples (~20 min at 1 Hz) and nothing older than the window.
     *  Overridden at runtime by the device flavor (weak phones keep fewer). */
    @Volatile
    var maxSamples: Int = 1200
    private const val MAX_AGE_MS = 20 * 60_000L

    /** Throttle: store at most one sample per second. */
    private const val MIN_INTERVAL_MS = 1000L

    fun update(snapshot: DiagnosticSnapshot?) {
        if (snapshot != null) latest = snapshot
    }

    /**
     * Stores one polling cycle into the history (throttled to 1 Hz, oldest evicted first).
     * [unitOf] maps PID label -> unit string and refreshes the known units for formatting.
     */
    fun addSample(readings: Map<String, Double>, unitOf: Map<String, String>, state: String?) {
        if (readings.isEmpty()) return
        val now = clock()
        synchronized(history) {
            if (history.isNotEmpty() && now - lastStoredMs < MIN_INTERVAL_MS) return
            lastStoredMs = now
            history.addLast(Sample(now, readings, state))
            while (history.size > maxSamples || (history.isNotEmpty() && history.first().timeMs < now - MAX_AGE_MS)) {
                history.removeFirst()
            }
            units.putAll(unitOf)
        }
    }

    /** Units by PID label, as seen in recent samples (for trend formatting). */
    fun knownUnits(): Map<String, String> = synchronized(units) { units.toMap() }

    /** Age of the newest sample, or null when the history is empty. */
    fun lastSampleAgeMs(): Long? = synchronized(history) {
        history.lastOrNull()?.let { clock() - it.timeMs }
    }

    fun sampleCount(): Int = synchronized(history) { history.size }

    /** Forgets everything (used between test runs; the app never calls this). */
    fun clear() {
        latest = null
        maxSamples = 1200
        clock = { System.currentTimeMillis() }
        synchronized(history) {
            history.clear()
            units.clear()
            lastStoredMs = 0
        }
    }

    /** Plain-text summary for the agent's car_data tool, or null when nothing was scanned yet.
     *  Restored after the history rewrite accidentally dropped it (ToolExecutor depends on it). */
    fun report(): String? {
        val s = latest ?: return null
        val ageMin = (clock() - s.takenAtMs) / 60000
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

    /**
     * Trend report for the last [windowSeconds] of collected samples, or null when fewer than
     * two samples exist in the window (nothing to compare). Compact text for the agent.
     */
    fun trends(windowSeconds: Int): String? {
        val now = clock()
        val cutoff = now - windowSeconds * 1000L
        val samples = synchronized(history) { history.filter { it.timeMs >= cutoff } }
        if (samples.size < 2) return null

        val perPid = HashMap<String, MutableList<Double>>()
        val states = LinkedHashMap<String, Pair<Int, Int>>() // state -> (firstSeenOffsetSec, count)
        for (s in samples) {
            val offset = ((s.timeMs - samples.first().timeMs) / 1000).toInt()
            for ((label, v) in s.readings) perPid.getOrPut(label) { ArrayList() }.add(v)
            s.state?.let { st -> states.merge(st, offset to 1) { (o, _), (_, c) -> o to c + 1 } }
        }
        val unitOf = knownUnits()
        return buildString {
            appendLine("Live window: ${samples.size} samples over " +
                "${(samples.last().timeMs - samples.first().timeMs + 999) / 1000} s")
            if (states.isNotEmpty()) {
                appendLine("States: " + states.entries.joinToString("; ") { (st, meta) ->
                    "$st, first seen at +${meta.first}s, ${meta.second} samples"
                })
            }
            for ((label, vs) in perPid.entries.sortedBy { it.key }) {
                if (vs.size < 2) continue
                val t = trendsOf(vs)
                val unit = unitOf[label]?.let { " $it" } ?: ""
                appendLine("- $label: ${fmt(t.first)} -> ${fmt(t.last)}$unit, min ${fmt(t.min)}, max ${fmt(t.max)}, avg ${fmt(t.avg)}, ${t.dir}")
            }
        }.trimEnd()
    }

    private fun trendsOf(v: List<Double>): Trends {
        val first = v.first()
        val last = v.last()
        val min = v.min()
        val max = v.max()
        val avg = v.sum() / v.size
        val span = max - min
        val delta = last - first
        val absAvg = if (avg < 0) -avg else avg
        val absDelta = if (delta < 0) -delta else delta
        val dir = when {
            span <= absAvg * 0.05 -> "stable"
            absDelta < span * 0.35 -> "fluctuating"
            delta > 0 -> "rising"
            else -> "falling"
        }
        return Trends(first, last, min, max, avg, dir)
    }

    private data class Trends(
        val first: Double, val last: Double, val min: Double, val max: Double, val avg: Double, val dir: String,
    )

    private fun fmt(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(v).trimEnd('0').trimEnd('.')
}
