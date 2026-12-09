package com.sebialex.agent.data.obd

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Direct GPS access for the agent's tools, independent of the Scanner tab. The Scanner's
 * listener keeps [CarBridge.lastFix] fresh only while the Scanner is open; this object fills
 * the gap: when the scanner is closed (or its fix is stale), [freshFix] asks the platform's
 * LocationManager for one fix on the agent's behalf, so car_location (and anything built on
 * it, like car_weather) works standalone.
 *
 * All failures come back as null and the tool turns them into a human sentence - never a
 * stack trace. The one-shot listeners are always removed in finally, so nothing keeps the
 * GPS radio awake after the call.
 */
object StandaloneGps {

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun hasPermission(): Boolean {
        val ctx = appContext ?: return false
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    /**
     * Requests one fresh GPS fix, waiting up to [timeoutMs]. Listens on GPS and network
     * providers in parallel (network is often the faster first fix indoors). Returns null
     * when there is no context, no permission, no enabled provider, or no fix in time.
     */
    fun freshFix(timeoutMs: Long = 10_000L): CarBridge.GpsFix? {
        val ctx = appContext ?: return null
        if (!hasPermission()) return null
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val gpsOn = runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)
        val netOn = runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)
        if (!gpsOn && !netOn) return null
        val latch = CountDownLatch(1)
        var fix: CarBridge.GpsFix? = null
        val listener = LocationListener { loc ->
            if (fix == null) {
                fix = toFix(loc)
                latch.countDown()
            }
        }
        try {
            // requestSingleUpdate is the form that spans API 28..37 without extra plumbing;
            // deprecated on 30+ in favour of getCurrentLocation, but still fully functional.
            @Suppress("DEPRECATION")
            if (gpsOn) lm.requestSingleUpdate(LocationManager.GPS_PROVIDER, listener, Looper.getMainLooper())
            @Suppress("DEPRECATION")
            if (netOn) lm.requestSingleUpdate(LocationManager.NETWORK_PROVIDER, listener, Looper.getMainLooper())
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: SecurityException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        } finally {
            runCatching { lm.removeUpdates(listener) }
        }
        return fix
    }

    /** Platform Location -> the app's fix record (same shape the Scanner listener produces). */
    fun toFix(loc: Location): CarBridge.GpsFix = CarBridge.GpsFix(
        latitude = loc.latitude,
        longitude = loc.longitude,
        accuracyM = if (loc.hasAccuracy()) loc.accuracy else null,
        speedKmh = if (loc.hasSpeed()) loc.speed * 3.6 else null,
        headingDeg = if (loc.hasBearing()) loc.bearing else null,
        altitudeM = if (loc.hasAltitude()) loc.altitude else null,
        atMs = System.currentTimeMillis(),
    )
}
