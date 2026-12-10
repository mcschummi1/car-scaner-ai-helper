package com.sebialex.agent.data.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant

/**
 * Heart-rate access through Health Connect, where Samsung Health (and other watch apps) sync
 * the user's wearable data. The agent uses it as a physiological signal next to the OBD data:
 * a spike in pulse around a braking event or a misfire scare is real information, and a calm
 * cruise baseline makes the spikes stand out.
 *
 * Not "adrenaline" directly - pulse is the honest proxy, and the tool says so. Everything is
 * read-only, stays on the device, and every failure mode comes back as a sentence.
 */
object PulseBridge {

    const val READ_HEART_RATE = "android.permission.health.READ_HEART_RATE"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** Health Connect present (built-in on Android 14+, Play module on 9-13). */
    fun available(): Boolean {
        val ctx = appContext ?: return false
        return HealthConnectClient.getSdkStatus(ctx) == HealthConnectClient.SDK_AVAILABLE
    }

    /** True when the user already allowed heart-rate reads in Health Connect. */
    suspend fun granted(): Boolean = runCatching {
        val ctx = appContext ?: return false
        READ_HEART_RATE in HealthConnectClient.getOrCreate(ctx)
            .permissionController.getGrantedPermissions()
    }.getOrDefault(false)

    data class PulseSample(val bpm: Int, val atMs: Long)

    data class PulseSummary(
        val samples: List<PulseSample>,
        val minBpm: Int,
        val maxBpm: Int,
        val avgBpm: Int,
        val windowMinutes: Int,
    ) {
        fun describe(): String = buildString {
            append("Heart rate over the last ${windowMinutes} min: ")
            append("min $minBpm, avg $avgBpm, max $maxBpm bpm")
            append(" (${samples.size} readings; from the watch via Health Connect - a pulse spike")
            append(" is a stress/adrenaline proxy, not a measurement of it)")
        }
    }

    /**
     * Heart-rate samples from the last [minutes] minutes, oldest first. Null when Health
     * Connect is unavailable or the permission is missing - the tool phrases that difference.
     */
    suspend fun recent(minutes: Int = 10): List<PulseSample>? {
        val ctx = appContext ?: return null
        if (!available() || !granted()) return null
        return runCatching {
            val end = Instant.now()
            val start = end.minusSeconds(minutes * 60L)
            val response = HealthConnectClient.getOrCreate(ctx).readRecords(
                ReadRecordsRequest(
                    recordType = HeartRateRecord::class,
                    timeRangeFilter = TimeRangeFilter.between(start, end),
                ),
            )
            response.records
                .flatMap { it.samples }
                // alpha08 names the sample instant `time`; 1.1.0 renamed it to `timestamp`.
                .map { PulseSample(it.beatsPerMinute.toInt(), it.time.toEpochMilli()) }
                .sortedBy { it.atMs }
        }.getOrDefault(null) ?: emptyList()
    }

    /** min/avg/max summary, or null when there is nothing to summarise. */
    suspend fun summary(minutes: Int = 10): PulseSummary? {
        val samples = recent(minutes) ?: return null
        if (samples.isEmpty()) return null
        val bpms = samples.map { it.bpm }
        return PulseSummary(
            samples = samples,
            minBpm = bpms.min(),
            maxBpm = bpms.max(),
            avgBpm = bpms.sum() / bpms.size,
            windowMinutes = minutes,
        )
    }
}
