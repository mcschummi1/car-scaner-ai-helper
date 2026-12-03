package com.sebialex.agent.obd.elm327

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay

/**
 * BLE 4.0 ELM327 transport. BLE adapters expose one or two custom services holding a write
 * characteristic and a notify characteristic, with wildly different UUIDs between brands, so
 * nothing is hardcoded: after connecting we walk every service and pick
 *  - the notify characteristic: first with PROPERTY_NOTIFY (plus a CCCD 2902 descriptor), and
 *  - the write characteristic: first with PROPERTY_WRITE or PROPERTY_WRITE_NO_RESPONSE,
 * each time skipping the generic GATT services (1800/1801/180a) and their characteristics.
 */
@SuppressLint("MissingPermission")
class BleElm327Transport(
    private val context: Context,
    private val device: BluetoothDevice,
) : Elm327Transport {

    override val deviceName: String = device.name ?: device.address

    override var connected: Boolean = false
        private set

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null

    private val buffer = StringBuilder()
    private val incoming = LinkedBlockingQueue<String>()

    override suspend fun connect() = onIo {
        if (!BluetoothScanner.hasConnectPermission(context)) {
            throw Elm327Exception("Bluetooth CONNECT permission not granted")
        }
        buffer.clear()
        incoming.clear()
        val opened = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw Elm327Exception("Could not open GATT connection to $deviceName")
        gatt = opened
        if (!connectedLatch.await(12, TimeUnit.SECONDS)) {
            runCatching { opened.close() }
            connected = false
            throw Elm327Exception("Timed out connecting to $deviceName over BLE")
        }
        // The adapter needs a moment after GATT setup before it answers ATZ reliably.
        delay(300)
    }

    private val connectedLatch = java.util.concurrent.CountDownLatch(1)

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> g.discoverServices()
                BluetoothProfile.STATE_DISCONNECTED -> {
                    connected = false
                    connectedLatch.countDown()
                    incoming.offer("")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                incoming.offer("")
                connectedLatch.countDown()
                return
            }
            var notify: BluetoothGattCharacteristic? = null
            var write: BluetoothGattCharacteristic? = null
            val generic = setOf(
                UUID.fromString("00001800-0000-1000-8000-00805f9b34fb"),
                UUID.fromString("00001801-0000-1000-8000-00805f9b34fb"),
                UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb"),
            )
            outer@ for (service in g.services) {
                if (service.uuid in generic) continue
                for (c in service.characteristics) {
                    val props = c.properties
                    if (notify == null &&
                        (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 &&
                        c.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")) != null
                    ) {
                        notify = c
                    }
                    if (write == null &&
                        ((props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ||
                            (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                    ) {
                        write = c
                    }
                }
                if (notify != null && write != null) break@outer
            }
            if (notify == null || write == null) {
                incoming.offer("")
                connectedLatch.countDown()
                return
            }
            writeChar = write
            g.setCharacteristicNotification(notify, true)
            notify.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))?.let { cccd ->
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            }
            connected = true
            connectedLatch.countDown()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            synchronized(writeLock) {
                writeBusy = false
                writeLock.notifyAll()
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            append(value)
        }

        @Deprecated("Pre-T callback")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) append(c.value ?: return)
        }
    }

    private fun append(value: ByteArray) {
        val text = String(value, Charsets.ISO_8859_1)
        synchronized(buffer) {
            buffer.append(text)
            // A complete response always ends with the ELM327 prompt.
            var idx: Int
            while (buffer.indexOf(PROMPT).also { idx = it } >= 0) {
                val chunk = buffer.substring(0, idx).replace('\r', '\n')
                buffer.delete(0, idx + PROMPT.length)
                incoming.offer(chunk)
            }
        }
    }

    private val writeLock = Object()
    private var writeBusy = false

    override suspend fun writeLine(command: String) = onIo {
        val g = gatt ?: throw Elm327Exception("BLE transport not connected")
        val c = writeChar ?: throw Elm327Exception("BLE write characteristic not discovered")
        val payload = (command + "\r").toByteArray(Charsets.US_ASCII)
        // GATT MTU-safe chunking (default 20 bytes; keep a small margin).
        var offset = 0
        while (offset < payload.size) {
            val end = minOf(offset + 18, payload.size)
            val chunk = payload.copyOfRange(offset, end)
            synchronized(writeLock) {
                writeBusy = true
                // The post-T overload returns the status Int; the pre-T one a Boolean.
                val success = if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(c, chunk, writeTypeFor(c)) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    c.value = chunk
                    @Suppress("DEPRECATION")
                    c.writeType = writeTypeFor(c)
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(c)
                }
                if (!success) {
                    writeBusy = false
                    throw Elm327Exception("BLE write rejected by the adapter")
                }
                // One write in flight at a time: wait for onCharacteristicWrite (2 s cap so a
                // silent clone still makes progress).
                val deadline = System.currentTimeMillis() + 2000
                while (writeBusy && System.currentTimeMillis() < deadline) {
                    writeLock.wait(200)
                }
                writeBusy = false
            }
            offset = end
        }
    }

    private fun writeTypeFor(c: BluetoothGattCharacteristic): Int =
        if ((c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }

    override suspend fun readUntilPrompt(timeoutMs: Long): String? = onIo {
        val first = incoming.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return@onIo null
        if (first.isEmpty() && !connected) return@onIo null
        first
    }

    override fun disconnect() {
        connected = false
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        incoming.offer("")
    }

    private companion object {
        const val PROMPT = ">"
    }
}
