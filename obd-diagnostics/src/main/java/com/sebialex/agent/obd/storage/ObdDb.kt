package com.sebialex.agent.obd.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Diagnostic memory, plain SQLite (no Room, no codegen):
 *
 *  - `maintenance`: per-vehicle "already replaced" parts list (vehicle = profile id),
 *  - `fix_cache`: TinyFish grounding + AI diagnoses cached by `engine_code + fault_code`,
 *    readable offline by the compact prompt and the deterministic path,
 *  - `garage`: which profile belongs to which physical adapter (MAC), so the right car is
 *    selected automatically when the adapter connects.
 */
class ObdDb(context: Context) : SQLiteOpenHelper(context, "obd_diagnostics.db", null, DB_VERSION) {

    fun addReplacedPart(vehicleId: String, part: String) = writableDatabase.use { db ->
        val cv = ContentValues().apply {
            put("vehicle_id", vehicleId)
            put("part", part.trim())
            put("replaced_at", System.currentTimeMillis())
        }
        db.insertWithOnConflict("maintenance", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun removeReplacedPart(vehicleId: String, part: String) = writableDatabase.use { db ->
        db.delete("maintenance", "vehicle_id = ? AND part = ?", arrayOf(vehicleId, part.trim()))
    }

    fun replacedParts(vehicleId: String): List<String> = readableDatabase.use { db ->
        db.rawQuery(
            "SELECT part FROM maintenance WHERE vehicle_id = ? ORDER BY replaced_at DESC",
            arrayOf(vehicleId),
        ).use { c ->
            val out = ArrayList<String>()
            while (c.moveToNext()) out += c.getString(0)
            out
        }
    }

    /** Caches one diagnosis/grounding entry. [key] is `engine_code+fault_code`. */
    fun cacheNote(key: String, query: String, answer: String, sources: List<String>) = writableDatabase.use { db ->
        val cv = ContentValues().apply {
            put("cache_key", key)
            put("query", query)
            put("answer", answer)
            put("sources", sources.joinToString("\n"))
            put("created_at", System.currentTimeMillis())
        }
        db.insertWithOnConflict("fix_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Newest notes for a cache key, capped so prompts stay compact. */
    fun cachedNotes(key: String, limit: Int = 5): List<String> = readableDatabase.use { db ->
        db.rawQuery(
            "SELECT answer, sources FROM fix_cache WHERE cache_key = ? ORDER BY created_at DESC LIMIT ?",
            arrayOf(key, limit.toString()),
        ).use { c ->
            val out = ArrayList<String>()
            while (c.moveToNext()) {
                val answer = c.getString(0) ?: continue
                val sources = c.getString(1).orEmpty()
                out += if (sources.isBlank()) answer else "$answer\n(sources: ${sources.replace("\n", ", ")})"
            }
            out
        }
    }

    /** Clears every cached grounding/diagnosis note (Settings > Car scanner). */
    fun clearFixCache() = writableDatabase.use { db ->
        db.delete("fix_cache", null, null)
    }

    // ---- garage: adapter MAC -> profile binding

    /** Binds (or rebinds) an adapter to a profile; pass a null/blank profile to unbind. */
    fun setGarageBinding(mac: String, profileId: String?) = writableDatabase.use { db ->
        if (profileId.isNullOrBlank()) {
            db.delete("garage", "mac = ?", arrayOf(mac))
        } else {
            val cv = ContentValues().apply {
                put("mac", mac)
                put("profile_id", profileId)
                put("bound_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("garage", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun garageProfileFor(mac: String): String? = readableDatabase.use { db ->
        db.rawQuery("SELECT profile_id FROM garage WHERE mac = ?", arrayOf(mac)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }

    /** All bindings, oldest binding first. */
    fun garageBindings(): List<Pair<String, String>> = readableDatabase.use { db ->
        db.rawQuery("SELECT mac, profile_id FROM garage ORDER BY bound_at", null).use { c ->
            val out = ArrayList<Pair<String, String>>()
            while (c.moveToNext()) out += c.getString(0) to c.getString(1)
            out
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE maintenance (" +
                "vehicle_id TEXT NOT NULL, " +
                "part TEXT NOT NULL, " +
                "replaced_at INTEGER NOT NULL, " +
                "PRIMARY KEY (vehicle_id, part))"
        )
        db.execSQL(
            "CREATE TABLE fix_cache (" +
                "cache_key TEXT NOT NULL, " +
                "query TEXT NOT NULL, " +
                "answer TEXT NOT NULL, " +
                "sources TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL, " +
                "PRIMARY KEY (cache_key, query))"
        )
        db.execSQL(
            "CREATE TABLE garage (" +
                "mac TEXT PRIMARY KEY NOT NULL, " +
                "profile_id TEXT NOT NULL, " +
                "bound_at INTEGER NOT NULL)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 -> v2 adds the garage table only - existing maintenance and fix_cache rows survive.
        if (oldVersion < 2) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS garage (" +
                    "mac TEXT PRIMARY KEY NOT NULL, " +
                    "profile_id TEXT NOT NULL, " +
                    "bound_at INTEGER NOT NULL)"
            )
        }
    }

    private companion object {
        const val DB_VERSION = 2
    }
}
