package com.sebialex.agent.obd.profile

import android.content.Context
import kotlinx.serialization.json.Json

/**
 * Loads vehicle profiles from `assets/profiles/`. Shipping profiles live in this module's
 * assets; a future import path can add user profiles from the same schema.
 */
class ProfileRepository(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true }
    private val cache = LinkedHashMap<String, ObdProfile>()

    /** All bundled profile ids (asset file names without .json). */
    fun listIds(): List<String> = context.assets.list(PROFILE_DIR)?.sorted().orEmpty()
        .filter { it.endsWith(".json") }
        .map { it.removeSuffix(".json") }

    fun all(): List<ObdProfile> = listIds().mapNotNull { load(it) }

    fun load(id: String): ObdProfile? {
        synchronized(cache) { cache[id] }?.let { return it }
        return runCatching {
            val text = context.assets.open("$PROFILE_DIR/$id.json").bufferedReader().use { it.readText() }
            val profile = json.decodeFromString<ObdProfile>(text)
            synchronized(cache) { cache[id] = profile }
            profile
        }.getOrNull()
    }

    companion object {
        const val PROFILE_DIR = "profiles"
    }
}
