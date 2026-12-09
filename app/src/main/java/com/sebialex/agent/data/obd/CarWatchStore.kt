package com.sebialex.agent.data.obd

import java.util.ArrayDeque

/**
 * Unlimited-duration live watch behind the agent's `car_watch` tool. The Scanner's poll loop
 * appends one merged row per second while recording (OBD readings + GPS speed + position);
 * the agent starts the watch, checks in on it any time, and stops it — the whole window then
 * lands in the workspace as a CSV it can analyze with Python.
 *
 * "Unlimited" refers to duration: rows roll at 2 hours of 1 Hz samples so RAM stays flat on
 * the J3 too (7200 rows × a few hundred bytes ≈ 2 MB worst case).
 */
object CarWatchStore {

    /** One merged sample: whatever OBD PIDs the profile provides, plus the GPS side. */
    data class Row(
        val timeMs: Long,
        val values: Map<String, Double?>,
        val gpsSpeedKmh: Double?,
        val latitude: Double?,
        val longitude: Double?,
    )

    @Volatile
    var recording: Boolean = false
        private set

    @Volatile
    var startedAtMs: Long = 0L
        private set

    /** One-line weather snapshot taken when the watch started (car_weather keeps it current). */
    @Volatile
    var weatherNote: String? = null

    /** True while the engine is off (RPM < 300): rows pause, the watch itself stays armed. */
    @Volatile
    var paused: Boolean = false

    private const val MAX_ROWS = 7200 // 2 h at 1 Hz

    private val rows = ArrayDeque<Row>()

    @Synchronized
    fun start(weather: String?) {
        synchronized(rows) { rows.clear() }
        startedAtMs = System.currentTimeMillis()
        weatherNote = weather
        recording = true
    }

    @Synchronized
    fun stop(): Boolean {
        val was = recording
        recording = false
        return was
    }

    @Synchronized
    fun append(row: Row) {
        if (!recording) return
        rows.addLast(row)
        while (rows.size > MAX_ROWS) rows.removeFirst()
    }

    @Synchronized
    fun count(): Int = rows.size

    /** Most recent [limit] rows, oldest first. */
    @Synchronized
    fun recent(limit: Int): List<Row> = rows.toList().takeLast(limit)

    @Synchronized
    fun all(): List<Row> = rows.toList()

    /** Elapsed watch time in ms (wall clock, keeps running through connection drops). */
    fun elapsedMs(): Long = if (startedAtMs == 0L) 0L else System.currentTimeMillis() - startedAtMs
}
