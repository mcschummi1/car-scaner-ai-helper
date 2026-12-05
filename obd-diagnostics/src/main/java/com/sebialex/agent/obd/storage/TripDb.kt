package com.sebialex.agent.obd.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.sebialex.agent.obd.diag.TripRecorder

/**
 * Trip Journal storage, plain SQLite in its own file so trips never interact with the
 * diagnostic-memory DB.
 *
 *  - `trips`: one row per completed trip, columns mirror [TripRecorder.TripSummary].
 *  - `trip_series`: optional per-minute aggregates (pid_id, avg/min/max) so a long drive can be
 *    reviewed later without having kept every raw sample in memory. Raw samples never hit disk
 *    - only these compact aggregates - which is what keeps RAM and storage bounded on a long trip.
 *
 * Old trips are pruned automatically past [MAX_TRIPS] so the DB cannot grow forever.
 */
class TripDb(context: Context) : SQLiteOpenHelper(context, "obd_trips.db", null, DB_VERSION) {

    /** One per-minute aggregate point of a recorded trip. */
    data class SeriesPoint(val minute: Int, val pidId: String, val avg: Double, val min: Double, val max: Double)

    /** Stores a finished trip (and optionally its per-minute series). Returns the row id. */
    fun insertTrip(t: TripRecorder.TripSummary, series: List<SeriesPoint> = emptyList()): Long =
        writableDatabase.use { db ->
            val cv = ContentValues().apply {
                put("vehicle", t.vehicle)
                put("profile_id", t.profileId)
                put("started_at", t.startedAtMs)
                put("ended_at", t.endedAtMs)
                put("duration_s", t.durationS)
                put("distance_km", t.distanceKm)
                put("gps_distance_km", t.gpsDistanceKm)
                put("fuel_litres", t.fuelLitres)
                put("litres_per_100km", t.litresPer100km)
                put("cold_fuel_litres", t.coldFuelLitres)
                put("idle_pct", t.idlePct)
                put("urban_pct", t.urbanPct)
                put("mixed_pct", t.mixedPct)
                put("highway_pct", t.highwayPct)
                put("offroad_pct", t.offroadPct)
                put("stops", t.stops)
                put("smoothness", t.smoothness)
                put("wheelspin_s", t.wheelspinS)
                put("limiter_hits", t.limiterHits)
                put("fuel_source", t.fuelSource)
                put("speed_source", t.speedSource)
                put("ambient_temp_c", t.ambientTempC)
                put("notes", t.notes.joinToString("\n"))
                put("charging_pct", t.chargingPct)
            }
            val id = db.insert("trips", null, cv)
            if (id > 0 && series.isNotEmpty()) {
                db.beginTransaction()
                try {
                    val stmt = db.compileStatement(
                        "INSERT INTO trip_series (trip_id, minute, pid_id, avg, min, max) VALUES (?,?,?,?,?,?)"
                    )
                    for (p in series) {
                        stmt.bindLong(1, id)
                        stmt.bindLong(2, p.minute.toLong())
                        stmt.bindString(3, p.pidId)
                        stmt.bindDouble(4, p.avg)
                        stmt.bindDouble(5, p.min)
                        stmt.bindDouble(6, p.max)
                        stmt.executeInsert()
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            if (id > 0) prune(db)
            id
        }

    /** Newest trips first, capped at [limit]. */
    fun recentTrips(limit: Int = 50): List<TripRecorder.TripSummary> = readableDatabase.use { db ->
        db.rawQuery(
            "SELECT id, vehicle, profile_id, started_at, ended_at, duration_s, distance_km, gps_distance_km, " +
                "fuel_litres, litres_per_100km, cold_fuel_litres, idle_pct, urban_pct, mixed_pct, highway_pct, " +
                "offroad_pct, stops, smoothness, wheelspin_s, limiter_hits, fuel_source, speed_source, " +
                "ambient_temp_c, notes, charging_pct FROM trips ORDER BY started_at DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            val out = ArrayList<TripRecorder.TripSummary>()
            while (c.moveToNext()) {
                val notes = c.getString(23).orEmpty()
                out += TripRecorder.TripSummary(
                    vehicle = c.getString(1).orEmpty(),
                    profileId = c.getString(2).orEmpty(),
                    startedAtMs = c.getLong(3),
                    endedAtMs = c.getLong(4),
                    durationS = c.getLong(5),
                    distanceKm = c.getDouble(6),
                    gpsDistanceKm = if (c.isNull(7)) null else c.getDouble(7),
                    fuelLitres = c.getDouble(8),
                    litresPer100km = if (c.isNull(9)) null else c.getDouble(9),
                    coldFuelLitres = c.getDouble(10),
                    idlePct = c.getInt(11),
                    urbanPct = c.getInt(12),
                    mixedPct = c.getInt(13),
                    highwayPct = c.getInt(14),
                    offroadPct = c.getInt(15),
                    stops = c.getInt(16),
                    smoothness = c.getInt(17),
                    wheelspinS = c.getInt(18),
                    limiterHits = c.getInt(19),
                    fuelSource = c.getString(20).orEmpty(),
                    speedSource = c.getString(21).orEmpty(),
                    ambientTempC = if (c.isNull(22)) null else c.getDouble(22),
                    notes = if (notes.isBlank()) emptyList() else notes.split("\n"),
                    chargingPct = c.getInt(24),
                )
            }
            out
        }
    }

    fun tripCount(): Int = readableDatabase.use { db ->
        db.rawQuery("SELECT COUNT(*) FROM trips", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /** Per-minute series for one trip, pid-major then minute-major. */
    fun seriesFor(tripId: Long): List<SeriesPoint> = readableDatabase.use { db ->
        db.rawQuery(
            "SELECT minute, pid_id, avg, min, max FROM trip_series WHERE trip_id = ? ORDER BY pid_id, minute",
            arrayOf(tripId.toString()),
        ).use { c ->
            val out = ArrayList<SeriesPoint>()
            while (c.moveToNext()) {
                out += SeriesPoint(c.getInt(0), c.getString(1), c.getDouble(2), c.getDouble(3), c.getDouble(4))
            }
            out
        }
    }

    fun deleteTrip(id: Long) = writableDatabase.use { db ->
        db.delete("trip_series", "trip_id = ?", arrayOf(id.toString()))
        db.delete("trips", "id = ?", arrayOf(id.toString()))
    }

    fun clearTrips() = writableDatabase.use { db ->
        db.delete("trip_series", null, null)
        db.delete("trips", null, null)
    }

    /** Keeps only the newest [MAX_TRIPS] rows. */
    private fun prune(db: SQLiteDatabase) {
        db.execSQL(
            "DELETE FROM trips WHERE id NOT IN " +
                "(SELECT id FROM trips ORDER BY started_at DESC LIMIT $MAX_TRIPS)"
        )
        db.execSQL("DELETE FROM trip_series WHERE trip_id NOT IN (SELECT id FROM trips)")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE trips (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "vehicle TEXT NOT NULL, " +
                "profile_id TEXT NOT NULL, " +
                "started_at INTEGER NOT NULL, " +
                "ended_at INTEGER NOT NULL, " +
                "duration_s INTEGER NOT NULL, " +
                "distance_km REAL NOT NULL, " +
                "gps_distance_km REAL, " +
                "fuel_litres REAL NOT NULL, " +
                "litres_per_100km REAL, " +
                "cold_fuel_litres REAL NOT NULL, " +
                "idle_pct INTEGER NOT NULL, " +
                "urban_pct INTEGER NOT NULL, " +
                "mixed_pct INTEGER NOT NULL, " +
                "highway_pct INTEGER NOT NULL, " +
                "offroad_pct INTEGER NOT NULL, " +
                "stops INTEGER NOT NULL, " +
                "smoothness INTEGER NOT NULL, " +
                "wheelspin_s INTEGER NOT NULL, " +
                "limiter_hits INTEGER NOT NULL, " +
                "fuel_source TEXT NOT NULL, " +
                "speed_source TEXT NOT NULL, " +
                "ambient_temp_c REAL, " +
                "notes TEXT NOT NULL, " +
                "charging_pct INTEGER NOT NULL)"
        )
        db.execSQL("CREATE INDEX idx_trips_started ON trips (started_at)")
        db.execSQL(
            "CREATE TABLE trip_series (" +
                "trip_id INTEGER NOT NULL, " +
                "minute INTEGER NOT NULL, " +
                "pid_id TEXT NOT NULL, " +
                "avg REAL NOT NULL, " +
                "min REAL NOT NULL, " +
                "max REAL NOT NULL, " +
                "PRIMARY KEY (trip_id, minute, pid_id))"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 -> v2: only additive changes, trip history survives upgrades.
        if (oldVersion < 2) {
            db.execSQL("CREATE TABLE IF NOT EXISTS trip_series (" +
                "trip_id INTEGER NOT NULL, " +
                "minute INTEGER NOT NULL, " +
                "pid_id TEXT NOT NULL, " +
                "avg REAL NOT NULL, " +
                "min REAL NOT NULL, " +
                "max REAL NOT NULL, " +
                "PRIMARY KEY (trip_id, minute, pid_id))")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_trips_started ON trips (started_at)")
        }
    }

    private companion object {
        const val DB_VERSION = 1
        const val MAX_TRIPS = 200
    }
}
