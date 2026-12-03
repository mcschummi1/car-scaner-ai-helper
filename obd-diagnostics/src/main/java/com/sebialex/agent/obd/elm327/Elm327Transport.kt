package com.sebialex.agent.obd.elm327

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One ELM327 adapter discovered by a scan, connectable through BLE or classic SPP. */
data class Elm327Device(
    val name: String,
    val address: String,
    /** true when the adapter advertises over Bluetooth LE (BLE 4.0 adapters). */
    val ble: Boolean,
)

/**
 * Line-oriented transport to an ELM327 interpreter. Implementations are responsible for the
 * physical link only; command framing, retries and response cleaning live in [Elm327Protocol].
 */
interface Elm327Transport {
    val deviceName: String

    /** Opens the link and waits until the adapter answers (or throws [Elm327Exception]). */
    suspend fun connect()

    /** Writes one command line (without the terminating CR; the transport appends it). */
    suspend fun writeLine(command: String)

    /**
     * Reads characters until the ELM327 prompt `>` is seen and returns everything before it
     * with CR/LF normalized to `\n`. Returns null on timeout with no data at all.
     */
    suspend fun readUntilPrompt(timeoutMs: Long): String?

    fun disconnect()

    /** True between a successful [connect] and [disconnect]. */
    val connected: Boolean
}

class Elm327Exception(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Strips whitespace so hex tokens can be parsed regardless of how the adapter formatted them. */
fun String.compactHex(): String = filterNot { it.isWhitespace() }

suspend fun <T> onIo(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }
