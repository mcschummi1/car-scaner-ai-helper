package com.sebialex.agent.data.obd

/**
 * Bridge between the Scanner UI layer and the agent's car tools. The Scanner writes the
 * latest GPS fix and registers suspend readers for adapter-bound reads (fault codes, VIN);
 * [com.sebialex.agent.domain.tools.ToolExecutor] consumes them from any thread.
 *
 * Everything is nullable and volatile: when the Scanner tab has never been opened, or the
 * adapter is not connected, the tools answer with a sentence instead of crashing.
 */
object CarBridge {

    /** One GPS fix (the Scanner's location listener refreshes this at ~2 Hz while enabled). */
    data class GpsFix(
        val latitude: Double,
        val longitude: Double,
        /** GPS-reported horizontal accuracy in metres. */
        val accuracyM: Float?,
        val speedKmh: Double?,
        val headingDeg: Float?,
        val altitudeM: Double?,
        /** When the fix was taken (epoch ms), so tools can report its age. */
        val atMs: Long,
    )

    @Volatile
    var lastFix: GpsFix? = null

    /**
     * Reads fault codes + freeze frame + repair hints from the connected adapter and returns
     * them as text. Set by the Scanner; null when the Scanner tab has not been opened.
     * Must return an "ERROR: ..." string rather than throw when the adapter is unreachable.
     */
    @Volatile
    var codeReader: (suspend () -> String)? = null

    /** Same contract as [codeReader], for the VIN (mode 09). */
    @Volatile
    var vinReader: (suspend () -> String)? = null
}
