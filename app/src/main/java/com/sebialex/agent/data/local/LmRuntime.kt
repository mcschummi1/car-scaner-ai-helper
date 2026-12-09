package com.sebialex.agent.data.local

import com.google.ai.edge.litertlm.ActivationDataType
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.LogSeverity
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.ModelInfo

/**
 * Sampling overrides for a local model; null fields keep the runtime's own value. Stored as a
 * plain setting, so it is backed up and applied on the next engine load.
 */
@kotlinx.serialization.Serializable
data class SamplerSpec(
    val temperature: Float,
    val topK: Int,
    val topP: Float,
    val seed: Int = 0,
)

/** The activation data types the engine can be asked to run with. */
val ACTIVATION_TYPES = listOf("" to "Default", "float32" to "Float32", "float16" to "Float16", "int16" to "Int16", "int8" to "Int8")

internal fun activationDataType(id: String): ActivationDataType? = when (id) {
    "float32" -> ActivationDataType.FLOAT32
    "float16" -> ActivationDataType.FLOAT16
    "int16" -> ActivationDataType.INT16
    "int8" -> ActivationDataType.INT8
    else -> null
}

/**
 * The CPU thread cap for engine loads. Prefers the performance cores: reads each core's max
 * frequency from the kernel and threads the decode across the fast cluster(s) only, so the
 * efficiency cores stay free for the UI and every AI thread runs on a fast core. On a deca-core
 * flagship (S24's Exynos 2400) that is 6 fast threads instead of the old half-of-all-cores 5
 * that mixed in slow cores; an octa-core gets its 4 big cores. Falls back to three quarters of
 * the cores when the kernel does not expose per-core frequencies. Clamped so tiny and huge
 * phones stay sane. Only the CPU backend is capped — the GPU offloads on its own.
 */
internal fun cpuThreadCap(cores: Int): Int {
    val fast = performanceCoreCount()
    return (if (fast >= 2) fast else cores * 3 / 4).coerceIn(2, 8)
}

/** Cores whose max frequency is at least 75% of the fastest core's (the big + mid clusters). */
internal fun performanceCoreCount(): Int = runCatching {
    val n = Runtime.getRuntime().availableProcessors()
    val freqs = (0 until n).mapNotNull { i ->
        runCatching {
            java.io.File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                .readText().trim().toIntOrNull()
        }.getOrNull()
    }
    val max = freqs.maxOrNull() ?: return 0
    freqs.count { it >= max * 3 / 4 }
}.getOrDefault(0)

/**
 * The fakeable boundary to LiteRT-LM. Everything that touches the native runtime — opening an
 * engine, reading a model file's self-description, sending a message, cancelling or closing —
 * goes through these interfaces, so plain-JVM tests can stand in for the native layer with
 * counting fakes. Only [LiteRtLmRuntime] knows the real classes.
 */
interface LmRuntime {
    /**
     * The model file's self-description, or null when it cannot be read. The real call reads
     * the file (LiteRT-LM issue #3878: it can be slow), so callers cache the result.
     */
    fun modelInfo(path: String): ModelCapabilities?

    /**
     * Opens an engine for the model at [path]. [gpu] selects the OpenCL backend; [speculative]
     * is multi-token prediction (only requested when the file says it has it); [sampler] and
     * [activation] are the user's runtime overrides (null: the runtime's own defaults); [cpuThreads]
     * caps the CPU backend's threads so a load or CPU decode leaves cores for the UI (null: the
     * runtime's own default, all cores). Throws when the backend cannot start; the caller
     * classifies the failure.
     */
    fun openEngine(
        path: String,
        gpu: Boolean,
        contextTokens: Int,
        speculative: Boolean,
        cacheDir: String,
        sampler: SamplerSpec? = null,
        activation: String = "",
        cpuThreads: Int? = null,
    ): LmEngine
}

/** A loaded model: creates conversations and frees the model's memory on [close]. */
interface LmEngine {
    fun createConversation(config: ConversationConfig): LmConversation
    fun close()
}

/** One conversation of an engine. [sendMessageAsync] streams the answer through [MessageCallback]. */
interface LmConversation {
    fun sendMessageAsync(message: Message, callback: MessageCallback, extraContext: Map<String, Any>)
    fun cancelProcess()
    fun close()
}

/** The real LiteRT-LM: a stateless object over the AAR, safe to share. */
object LiteRtLmRuntime : LmRuntime {

    /** The native library is only loaded when a model is first opened, never at app start. */
    private var quietLogs = false

    override fun modelInfo(path: String): ModelCapabilities? = runCatching {
        ModelInfo.from(path).use { info ->
            val llm = info as? ModelInfo.Llm
            ModelCapabilities(
                functionCalling = llm?.let { runCatching { it.supportsFunctionCalling() }.getOrNull() },
                thinking = llm?.let { runCatching { it.supportsThinking() }.getOrNull() },
                speculativeDecoding = llm?.let { runCatching { it.hasSpeculativeDecodingSupport() }.getOrNull() },
                maxContext = runCatching { info.maxContextTokens() }.getOrNull(),
            )
        }
    }.getOrNull()

    @OptIn(ExperimentalApi::class)
    override fun openEngine(
        path: String,
        gpu: Boolean,
        contextTokens: Int,
        speculative: Boolean,
        cacheDir: String,
        sampler: SamplerSpec?,
        activation: String,
        cpuThreads: Int?,
    ): LmEngine {
        if (!quietLogs) {
            quietLogs = true
            runCatching { Engine.setNativeMinLogSeverity(LogSeverity.ERROR) }
        }
        // Read once by the Engine constructor/initialize; reset right after, as the flag is global.
        ExperimentalFlags.enableSpeculativeDecoding = speculative
        try {
            val e = Engine(
                EngineConfig(
                    modelPath = path,
                    backend = if (gpu) Backend.GPU() else Backend.CPU(threadCount = cpuThreads),
                    maxNumTokens = contextTokens,
                    cacheDir = cacheDir,
                    activationDataType = activationDataType(activation),
                ),
            )
            try {
                e.initialize()
            } catch (t: Throwable) {
                runCatching { e.close() }
                throw t
            }
            return object : LmEngine {
                override fun createConversation(config: ConversationConfig): LmConversation {
                    val c = e.createConversation(config)
                    return object : LmConversation {
                        override fun sendMessageAsync(message: Message, callback: MessageCallback, extraContext: Map<String, Any>) =
                            c.sendMessageAsync(message, callback, extraContext)

                        override fun cancelProcess() = c.cancelProcess()
                        override fun close() {
                            runCatching { c.close() }
                        }
                    }
                }

                override fun close() {
                    runCatching { e.close() }
                }
            }
        } finally {
            ExperimentalFlags.enableSpeculativeDecoding = false
        }
    }
}
