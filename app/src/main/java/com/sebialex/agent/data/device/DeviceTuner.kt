package com.sebialex.agent.data.device

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.sebialex.agent.BuildConfig

/**
 * Turns the device tuning preset into runtime values, refined with the real device specs:
 * ABI support, RAM, battery state.
 *
 * One APK ships for every device: the preset is either detected automatically from the real
 * specs (AUTO) or picked by the user in Settings > Car scanner > Performance preset.
 * Preset priority (most to least optimized): s24 = s22 > universal > j3 > a71.
 * The J3 preset stays conservative because of its 2 GB RAM and Exynos 7570; when the ROM
 * actually exposes an arm64 ABI (J3s are 32-bit by default), the local model unlocks.
 */
object DeviceTuner {

    /**
     * Tuning presets. AUTO keeps the automatic spec-based detection (formerly the build-time
     * device flavors); the others are the manual equivalents of the old per-device APKs.
     */
    enum class Preset(
        val label: String,
        val pollIntervalMs: Long,
        val historySamples: Int,
        val ecoMode: Boolean,
        val localModelDefault: Boolean,
    ) {
        AUTO("Auto (detect)", 0, 0, false, false),
        S24("Galaxy S24", 250, 1200, false, true),
        S22("Galaxy S22", 250, 1200, false, true),
        UNIVERSAL("Universal", 300, 900, false, true),
        J3("Galaxy J3 2017", 500, 400, true, false),
        A71("Galaxy A71", 400, 700, true, false),
    }

    private const val PREFS = "device_tuner"
    private const val KEY_PRESET = "preset"

    /** The preset the user picked (AUTO until they change it in Settings). */
    fun preset(context: Context): Preset =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PRESET, null)
            ?.let { runCatching { Preset.valueOf(it) }.getOrNull() }
            ?: Preset.AUTO

    /** Stores the preset picked in Settings; applies next time the scanner opens. */
    fun setPreset(context: Context, preset: Preset) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PRESET, preset.name).apply()
    }

    private var thermalCheckedMs = 0L
    private var thermalCached = 1f

    /**
     * Multiplier for the scanner's poll delay when the phone nears thermal throttling: Exynos
     * flagships (S24's 2400, S22's 2200) throttle hard under sustained Bluetooth + screen + AI
     * load, and a throttled device drops BLE packets and janks. Slowing the poll instead of
     * hammering keeps sessions alive. 1.0 = normal, up to 3.0 when already at the limit.
     * Uses PowerManager.getThermalHeadroom (API 31+, both presets are well above), cached 10 s
     * because it is a binder call; devices that do not report it get no backoff.
     */
    fun thermalBackoff(context: Context): Float {
        if (Build.VERSION.SDK_INT < 31) return 1f
        val now = System.currentTimeMillis()
        if (now - thermalCheckedMs < 10_000) return thermalCached
        thermalCheckedMs = now
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val headroom = pm?.let { runCatching { it.getThermalHeadroom(2) }.getOrNull() } ?: Float.NaN
        thermalCached = when {
            headroom.isNaN() || headroom < 0f -> 1f // unsupported: no backoff, never slow down on guesses
            headroom <= 0.1f -> 3f // at the throttling edge right now
            headroom <= 0.5f -> 2f // heating up
            headroom <= 1.5f -> 1.5f
            else -> 1f
        }
        return thermalCached
    }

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

        val chosen = preset(context)
        // AUTO = automatic detection (the old build-flavor values from BuildConfig); any other
        // preset is the user's manual pick of what used to be a separate APK.
        val poll = if (chosen == Preset.AUTO) BuildConfig.POLL_INTERVAL_MS else chosen.pollIntervalMs
        val history = if (chosen == Preset.AUTO) BuildConfig.HISTORY_SAMPLES else chosen.historySamples
        val ecoPreset = if (chosen == Preset.AUTO) BuildConfig.ECO_MODE else chosen.ecoMode
        val localDefault = if (chosen == Preset.AUTO) BuildConfig.LOCAL_MODEL_DEFAULT else chosen.localModelDefault

        val notes = ArrayList<String>()
        if (chosen == Preset.AUTO) {
            notes += "preset auto: poll $poll ms, history $history samples"
        } else {
            notes += "preset ${chosen.label} (manual): poll $poll ms, history $history samples"
        }
        notes += "device: ${ramMb} MB RAM, ABIs ${abis.joinToString(", ")}"

        // Eco mode: preset value, or anything with little RAM (plugged-in devices get full power -
        // the J3 usually scans plugged in).
        var eco = ecoPreset
        if (ramMb < 2500) {
            eco = true
            if (!ecoPreset) notes += "low RAM: eco mode forced on"
        }

        val localAllowed = localDefault && abis.any { it.startsWith("arm64") }
        if (localDefault && !localAllowed) {
            notes += "no arm64 ABI: on-device AI model disabled (J3-style 32-bit ROM)"
        }

        return Tune(
            pollIntervalMs = poll,
            historySamples = history,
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
