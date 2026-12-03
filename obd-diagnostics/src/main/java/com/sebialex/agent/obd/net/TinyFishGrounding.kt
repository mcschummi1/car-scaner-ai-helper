package com.sebialex.agent.obd.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * TinyFish search + fetch, used to ground diagnoses with real repair information.
 *
 *  - search: `https://api.search.tinyfish.ai` with `X-API-Key`
 *  - fetch:  `https://api.fetch.tinyfish.ai` -> clean Markdown of the top hits
 *
 * Results are cached by [com.sebialex.agent.obd.storage.ObdDb.cacheNote] under
 * `engine_code+fault_code`, so the same fault is answerable offline later.
 */
class TinyFishGrounding(private val apiKey: String) {

    data class GroundedGuide(val query: String, val markdown: String, val sources: List<String>)

    /**
     * Searches for the query, fetches the top [maxPages] pages as Markdown and joins them.
     * Returns null (never throws) when anything fails: grounding is best-effort.
     */
    suspend fun searchAndFetch(
        query: String,
        maxPages: Int = 3,
        timeoutMs: Int = 15000,
    ): GroundedGuide? = withContext(Dispatchers.IO) {
        val urls = runCatching { search(query, timeoutMs) }.getOrNull().orEmpty()
        if (urls.isEmpty()) return@withContext null
        val parts = urls.take(maxPages).mapNotNull { url ->
            runCatching { fetch(url, timeoutMs) }.getOrNull()
        }
        if (parts.isEmpty()) return@withContext null
        GroundedGuide(
            query = query,
            markdown = parts.joinToString("\n\n---\n\n") { it.second },
            sources = parts.map { it.first },
        )
    }

    /** Returns result URLs, best first. Tolerates both {results:[{url}]} and {organic:[{link}]}. */
    suspend fun search(query: String, timeoutMs: Int = 15000): List<String> = withContext(Dispatchers.IO) {
        val body = postJson(SEARCH_URL, """{"query": ${jsonString(query)}}""", timeoutMs)
        val urls = Regex("\"(?:url|link)\"\\s*:\\s*\"(https?://[^\"]+)\"").findAll(body)
            .map { it.groupValues[1].replace("\\/", "/") }
            .filter { !it.contains("tinyfish.ai") }
            .toList()
        urls.distinctBy { it.substringBefore('#') }
    }

    /** Fetches one URL as clean Markdown (the service strips ads/navbars server-side). */
    suspend fun fetch(url: String, timeoutMs: Int = 15000): Pair<String, String> = withContext(Dispatchers.IO) {
        val body = postJson(FETCH_URL, """{"url": ${jsonString(url)}}""", timeoutMs)
        val markdown = Regex("\"(?:markdown|content|text)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
            .findAll(body).firstOrNull()?.groupValues?.get(1)?.let(::unquote)
            ?: body
        url to markdown
    }

    private fun postJson(url: String, json: String, timeoutMs: Int): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("X-API-Key", apiKey)
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IOException("TinyFish $code: ${text.take(200)}")
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun jsonString(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    private fun unquote(s: String): String = s
        .replace("\\n", "\n")
        .replace("\\t", "\t")
        .replace("\\\"", "\"")
        .replace("\\\\", "\\")

    companion object {
        const val SEARCH_URL = "https://api.search.tinyfish.ai"
        const val FETCH_URL = "https://api.fetch.tinyfish.ai"

        /** `<Car Model> <Engine Code> <DTC/DF Code> <Top Sensor Anomaly>` */
        fun buildQuery(vehicle: String, engineCode: String, faultCode: String?, topAnomaly: String?): String =
            listOf(vehicle, engineCode, faultCode, topAnomaly?.substringBefore('[')?.trim())
                .filterNotNull()
                .filter { it.isNotBlank() }
                .joinToString(" ")
    }
}
