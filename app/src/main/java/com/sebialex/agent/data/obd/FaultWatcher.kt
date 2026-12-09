package com.sebialex.agent.data.obd

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sebialex.agent.R
import com.sebialex.agent.obd.analysis.Band

/**
 * Fault watcher: while the Scanner is connected, notify when a value enters the CRITICAL band or
 * a fault code appears - even when the engine feels fine, because modern ECUs compensate early
 * faults for months. Silent, deduplicated (one notification per finding until it clears), and
 * best-effort: without the POST_NOTIFICATIONS grant (Android 13+) it does nothing.
 */
object FaultWatcher {

    private const val CHANNEL_ID = "car_faults"
    private const val NOTIFICATION_ID = 4201

    /** Findings already notified since the last clear, so a persistent red doesn't spam. */
    private val notified = LinkedHashSet<String>()

    /** New findings worth notifying about; empty when everything is already known.
     *  Synchronized: the poll loop runs on its own thread, clear() comes from disconnect on the
     *  main thread. */
    @Synchronized
    fun onFindings(criticalMessages: List<String>, dtcCodes: List<String>): List<String> {
        val findings = criticalMessages.map { "CRITICAL: $it" } + dtcCodes.map { "Fault code $it stored" }
        val fresh = findings.filter { it !in notified }
        notified.addAll(fresh)
        return fresh
    }

    /** Called on disconnect: the car session ended, so dedup memory resets. */
    @Synchronized
    fun clear() = notified.clear()

    fun notify(context: Context, vehicle: String, findings: List<String>) {
        if (findings.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Car fault watcher", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Notifies when live data enters the critical band or a fault code is stored"
                },
            )
        }
        val text = findings.take(4).joinToString("\n")
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_car)
            .setContentTitle(vehicle.ifBlank { "Car scanner" })
            .setContentText(findings.first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    /** Bands to findings: only RED rows become watcher candidates. */
    fun criticals(readings: Map<String, String>, bands: Map<String, String>): List<String> =
        bands.filter { it.value == Band.RED.name }
            .keys
            .mapNotNull { pidId -> readings[pidId] }
            .take(4)
}
