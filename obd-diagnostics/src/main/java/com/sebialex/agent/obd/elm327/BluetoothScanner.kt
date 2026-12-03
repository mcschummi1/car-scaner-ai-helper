package com.sebialex.agent.obd.elm327

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Finds likely ELM327 adapters around the phone. No hardcoded single UUID: classic devices are
 * matched by name (most v1.5 clones ship as "OBDII", "V-LINK", "vLinker", ...), BLE devices by
 * advertised name too, and the user can connect to any device manually by address anyway.
 */
object BluetoothScanner {

    private val OBD_NAME_HINTS = listOf(
        "obd", "elm327", "elm 327", "vlink", "v-link", "veepeak", "kie", "ancel",
        "ios-vlink", "vxdiag", "launch", "vgate", "icar", "wifi obd",
    )

    fun adapter(context: Context): BluetoothAdapter? {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter
    }

    fun hasConnectPermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else true

    fun hasScanPermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }

    /** Paired + currently-visible classic devices that look like OBD adapters. */
    fun classicCandidates(context: Context): List<Elm327Device> {
        val adapter = adapter(context) ?: return emptyList()
        if (!hasConnectPermission(context)) return emptyList()
        return onIo {
            adapter.bondedDevices.orEmpty()
                .filter { it.name?.lowercase()?.let { n -> looksLikeObd(n) } == true }
                .map { Elm327Device(it.name ?: "Unknown", it.address, ble = false) }
        }
    }

    fun looksLikeObd(name: String): Boolean {
        val n = name.lowercase()
        return OBD_NAME_HINTS.any { n.contains(it) }
    }
}
