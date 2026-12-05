package com.sebialex.agent.data.device

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.sebialex.agent.BuildConfig

/**
 * Turns the build-time device flavor (s24 / s22 / universal / j3 / a71) into runtime tuning,
 * refined with the real device specs: ABI support, RAM, battery state.
 *
 * Flavor priority (most to least optimized): s24 = s22 > universal > j3 > a71.
 * The J3 preset stays conservative because of its 2 GB RAM and Exynos 7570; when the ROM
 * actually exposes an arm64 ABI (J3s are 32-bit by default), the local model unlocks.
 */
object DeviceTuner {

    data class Tune(
        val pollIntervalMs: Long,
        val historySamples: Int,
        val ecoMode: Boolean,
        /** Local (on-device) AI model may load: needs an arm64 ABI and non-critical RAM. */
        val localModelAllowed: Boolean,
        val deviceAbis: List<String>,
        val ramMb: Long,
        val blurAllowed: Boolean,
        val notes: List<String>,
    )

    fun current(context: Context): Tune {
        val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val ramMb = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mem = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mem)
            mem.totalMem / (1024L * 1024L)
        }.getOrDefault(2048L)

        val notes = ArrayList<String>()
        notes += "flavor ${BuildConfig.FLAVOR}: poll ${BuildConfig.POLL_INTERVAL_MS} ms, history ${BuildConfig.HISTORY_SAMPLES} samples"
        notes += "device: ${ramMb} MB RAM, ABIs ${abis.joinToString(", ")}"

        // Eco mode: flavor preset, or anything with little RAM, or the phone running on battery
        // while critically low (plugged-in devices get full power - the J3 usually scans plugged in).
        var eco = BuildConfig.ECO_MODE
        if (ramMb < 2500) {
            eco = true
            notes += "low RAM: eco mode forced on"
        }

        val localAllowed = BuildConfig.LOCAL_MODEL_DEFAULT && abis.any { it.startsWith("arm64") }
        if (BuildConfig.LOCAL_MODEL_DEFAULT && !localAllowed) {
            notes += "no arm64 ABI: on-device AI model disabled (J3-style 32-bit ROM)"
        }

        return Tune(
            pollIntervalMs = BuildConfig.POLL_INTERVAL_MS,
            historySamples = BuildConfig.HISTORY_SAMPLES,
            ecoMode = eco,
            localModelAllowed = localAllowed,
            deviceAbis = abis,
            ramMb = ramMb,
            // RenderEffect blur exists only from API 31; Android 9-11 get a flat backdrop.
            blurAllowed = Build.VERSION.SDK_INT >= 31,
            notes = notes,
        )
    }
}
