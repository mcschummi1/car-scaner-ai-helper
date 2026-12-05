package com.sebialex.agent.obd.profile

import android.content.Context
import java.io.File
import kotlinx.serialization.json.Json

/**
 * Loads vehicle profiles. Shipping profiles live in this module's `assets/profiles/`; profiles
 * created or imported in the app live in `filesDir/user_profiles/` with the same schema and
 * override a bundled profile with the same id. Saved profiles are plain JSON, so they can be
 * exported, shared and contributed back to the repository.
 */
class ProfileRepository(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val cache = LinkedHashMap<String, ObdProfile>()

    /** All profile ids: bundled assets plus this device's user profiles. */
    fun listIds(): List<String> = (assetIds() + userIds()).distinct().sorted()

    fun all(): List<ObdProfile> = listIds().mapNotNull { load(it) }

    fun load(id: String): ObdProfile? {
        synchronized(cache) { cache[id] }?.let { return it }
        return runCatching {
            val userFile = userFile(id)
            val text = if (userFile.isFile) userFile.readText()
            else context.assets.open("$PROFILE_DIR/$id.json").bufferedReader().use { it.readText() }
            val profile = json.decodeFromString<ObdProfile>(text)
            synchronized(cache) { cache[id] = profile }
            profile
        }.getOrNull()
    }

    /** True when [id] is a profile created or imported on this device (not a bundled asset). */
    fun isUser(id: String): Boolean = userFile(id).isFile

    /** Ids of the profiles created or imported on this device. */
    fun userIds(): List<String> = runCatching {
        userDir().listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
            .map { it.name.removeSuffix(".json") }
    }.getOrDefault(emptyList())

    /** The profile as pretty JSON (same format as [exportJson], without file lookup). */
    fun toJson(profile: ObdProfile): String = json.encodeToString(ObdProfile.serializer(), profile)

    /** Writes or updates a user profile (`filesDir/user_profiles/<id>.json`). */
    fun save(profile: ObdProfile): Boolean = runCatching {
        userDir().mkdirs()
        userFile(profile.id).writeText(json.encodeToString(ObdProfile.serializer(), profile))
        synchronized(cache) { cache.remove(profile.id) }
        true
    }.getOrDefault(false)

    /** Removes a user profile; bundled assets cannot be deleted. */
    fun delete(id: String): Boolean {
        val removed = userFile(id).delete()
        synchronized(cache) { cache.remove(id) }
        return removed
    }

    /** The profile as pretty JSON, ready to paste into `assets/profiles/` or share. */
    fun exportJson(id: String): String? = runCatching {
        val userFile = userFile(id)
        if (userFile.isFile) return userFile.readText()
        val profile = load(id) ?: return null
        json.encodeToString(ObdProfile.serializer(), profile)
    }.getOrNull()

    /** Parses and stores a profile JSON; returns the profile, or null when invalid. */
    fun importJson(text: String): ObdProfile? = runCatching {
        val profile = json.decodeFromString<ObdProfile>(text.trim())
        require(profile.id.isNotBlank()) { "profile id missing" }
        if (save(profile)) profile else null
    }.getOrNull()

    /** A unique slug id for a new profile, e.g. `dacia_duster_1.6_k4m`. */
    fun newId(make: String, model: String, engineCode: String): String {
        val base = listOf(make, model, engineCode).joinToString("_") { part ->
            part.lowercase().filter { it.isLetterOrDigit() }.take(24).ifBlank { "x" }
        }
        var id = base
        var n = 2
        while (listIds().contains(id)) {
            id = "${base}_$n"
            n++
        }
        return id
    }

    private fun assetIds(): List<String> = runCatching {
        context.assets.list(PROFILE_DIR).orEmpty()
            .filter { it.endsWith(".json") }
            .map { it.removeSuffix(".json") }
    }.getOrDefault(emptyList())

    private fun userDir() = File(context.filesDir, USER_DIR)

    private fun userFile(id: String) = File(userDir(), "$id.json")

    companion object {
        const val PROFILE_DIR = "profiles"
        const val USER_DIR = "user_profiles"
    }
}
