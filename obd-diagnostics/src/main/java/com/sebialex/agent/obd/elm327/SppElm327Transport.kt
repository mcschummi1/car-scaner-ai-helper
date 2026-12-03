package com.sebialex.agent.obd.elm327

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Classic Bluetooth (SPP/RFCOMM) transport, the standard path of USB-less ELM327 v1.5 clones:
 * the well-known Serial Port Profile UUID 00001101-0000-1000-8000-00805F9B34FB, a raw socket,
 * and prompt-terminated reads from its stream.
 */
@SuppressLint("MissingPermission")
class SppElm327Transport(
    @Suppress("unused") private val context: Context,
    private val device: BluetoothDevice,
) : Elm327Transport {

    override val deviceName: String = device.name ?: device.address

    override var connected: Boolean = false
        private set

    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    override suspend fun connect() = onIo {
        if (!BluetoothScanner.hasConnectPermission(context)) {
            throw Elm327Exception("Bluetooth CONNECT permission not granted")
        }
        val adapter = BluetoothAdapter.getDefaultAdapter()
            ?: throw Elm327Exception("This device has no Bluetooth adapter")
        if (!adapter.isEnabled) throw Elm327Exception("Bluetooth is turned off")

        val s = runCatching {
            device.createRfcommSocketToServiceRecord(SPP_UUID)
        }.getOrElse { throw Elm327Exception("RFCOMM not supported by $deviceName", it) }
        // A just-scanned remote may still be channel-negotiating: one retry after a pause.
        var last: Exception? = null
        for (attempt in 0 until 2) {
            try {
                adapter.cancelDiscovery()
                s.connect()
                last = null
                break
            } catch (e: Exception) {
                last = e
                runCatching { s.close() }
                if (attempt == 0) {
                    try {
                        TimeUnit.SECONDS.sleep(2)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            }
        }
        last?.let { throw Elm327Exception("Could not connect to $deviceName over Bluetooth", it) }

        socket = s
        input = s.inputStream
        output = s.outputStream
        connected = true
    }

    override suspend fun writeLine(command: String) = onIo {
        val out = output ?: throw Elm327Exception("SPP transport not connected")
        out.write((command + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    override suspend fun readUntilPrompt(timeoutMs: Long): String? = onIo {
        val stream = input ?: throw Elm327Exception("SPP transport not connected")
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            while (stream.available() > 0) {
                val c = stream.read().toChar()
                when (c) {
                    '\r' -> sb.append('\n')
                    else -> sb.append(c)
                }
                if (sb.endsWith(PROMPT)) {
                    return@onIo sb.dropLast(PROMPT.length).joinToString("")
                }
            }
            if (!connected) return@onIo sb.toString().ifEmpty { null }
            Thread.sleep(10)
        }
        sb.toString().ifEmpty { null }
    }

    override fun disconnect() {
        connected = false
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
    }

    private companion object {
        const val PROMPT = ">"
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
