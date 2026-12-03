package com.sebialex.agent.obd.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * One OpenAI-compatible `/chat/completions` client with BYOK presets. Used by the scanner's
 * diagnose step when the user configured a cloud provider here; the app's own chat pipeline
 * (OpenRouter and friends) stays untouched.
 *
 * Deliberately plain HttpURLConnection: one endpoint, one response shape, zero dependencies.
 */
class OpenAiCompatClient(private val preset: Preset, private val apiKey: String) {

    @Serializable
    data class Preset(val id: String, val label: String, val baseUrl: String, val defaultModel: String) {
        companion object {
            val OPENROUTER = Preset("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", "openrouter/auto")
            val NVIDIA_NIM = Preset("nvidia", "NVIDIA NIM", "https://integrate.api.nvidia.com/v1", "meta/llama-3.1-8b-instruct")
            val GROQ = Preset("groq", "Groq", "https://api.groq.com/openai/v1", "llama-3.1-8b-instant")
            val ALL = listOf(OPENROUTER, NVIDIA_NIM, GROQ)
            fun byId(id: String): Preset? = ALL.firstOrNull { it.id == id }
        }
    }

    @Serializable
    data class Message(val role: String, val content: String)

    data class Completion(val text: String, val model: String?)

    /**
     * Non-streaming chat completion. [temperature] stays low: the deterministic analyzer did
     * the math, the model only interprets.
     */
    suspend fun complete(
        messages: List<Message>,
        model: String = preset.defaultModel,
        temperature: Double = 0.2,
        timeoutMs: Int = 60000,
    ): Completion = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(
            Request.serializer(),
            Request(model = model, messages = messages.map { ReqMessage(it.role, it.content) }, temperature = temperature),
        )
        val body = postJson(preset.baseUrl.trimEnd('/') + "/chat/completions", payload, timeoutMs)
        val response = runCatching { json.decodeFromString(Response.serializer(), body) }.getOrNull()
            ?: throw IOException("Unexpected answer shape from ${preset.label}")
        Completion(
            text = response.choices.firstOrNull()?.message?.content.orEmpty(),
            model = response.model,
        )
    }

    @Serializable
    internal data class Request(val model: String, val messages: List<ReqMessage>, val temperature: Double)

    @Serializable
    internal data class ReqMessage(val role: String, val content: String)

    @Serializable
    internal data class Response(val model: String? = null, val choices: List<Choice> = emptyList())

    @Serializable
    internal data class Choice(val message: RespMessage? = null)

    @Serializable
    internal data class RespMessage(val content: String? = null)

    private val json = Json { ignoreUnknownKeys = true }

    private fun postJson(url: String, payload: String, timeoutMs: Int): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10000
            conn.readTimeout = timeoutMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
            if (preset.id == "openrouter") {
                conn.setRequestProperty("X-Title", "CarScannerAiHelper")
            }
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IOException("${preset.label} $code: ${text.take(200)}")
            return text
        } finally {
            conn.disconnect()
        }
    }
}
