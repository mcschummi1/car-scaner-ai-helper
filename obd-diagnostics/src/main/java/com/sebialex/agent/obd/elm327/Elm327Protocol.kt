package com.sebialex.agent.obd.elm327

/**
 * The ELM327 command layer, rebuilt from the behavior observed in Car Scanner 2.2.53
 * (localized settings strings and `libassembly-store.so` string tables):
 *
 *  - combined `ATZ;ATE0` warm-up (reset + echo off in one line; many clones only answer to this),
 *  - `ATSP 0` (auto protocol) with an explicit `ATSP 6` (ISO 15765-4 11-bit 500k) override,
 *  - `ATCRA` receive-address filtering, `ATST 32` request timeout, `ATR0` long responses off,
 *    `ATS0` spaces off — all confirmed as the app's defaults,
 *  - `ATTA` + `ATCER` recovery for "ELM327 v2.2 with faulty firmware" adapters,
 *  - functional addressing by default (`ATSH 7DF`) but **physical addressing** (`ATSH 7E0`,
 *    `ATCRA 7E8`) for ECUs that refuse functional requests — the very case the source app warns
 *    about for Renault/Nissan/Dacia, Hyundai/Kia 2015+ and Dodge.
 */
class Elm327Protocol(
    private val transport: Elm327Transport,
    private val log: (String) -> Unit = {},
) {

    /** Protocol hint from the active vehicle profile. */
    data class ProtocolHint(
        /** Auto-detect first ("0"), or force e.g. "6" (ISO 15765-4 CAN 11 bit 500 kbaud). */
        val sp: String = "0",
        /** Functional request header (usually 7DF) or physical ECU header (7E0 for engine). */
        val requestHeader: String = "7DF",
        /** Expected response header filter (`ATCRA`), empty to accept any. */
        val responseFilter: String = "",
        /** Flow-control header for multi-frame responses (`ATFCSH`), used by some adapters. */
        val flowControlHeader: String = "7E0",
        /** Flow-control data frame (`ATFCSD`), usually "300000" (CTS, no delay, block 0). */
        val flowControlData: String = "300000",
        /** Prefer physical addressing (7E0/7E8) instead of functional broadcast (7DF). */
        val physicalAddressing: Boolean = false,
    ) {
        companion object {
            /** Renault / Dacia ECUs answer physical requests much more reliably (7E0 -> 7E8). */
            val RENAULT_DACIA = ProtocolHint(
                sp = "6",
                requestHeader = "7E0",
                responseFilter = "7E8",
                flowControlHeader = "7E0",
                flowControlData = "300000",
                physicalAddressing = true,
            )
        }
    }

    private var initialized = false

    /**
     * Full adapter bring-up. Sent lines (in order):
     * `ATZ;ATE0`, `ATSP <sp>`, `ATCRA <filter>` (or `ATCRA` to clear), `ATSH <header>`,
     * `ATST 32`, `ATR0`, `ATS0`, `ATL0`, `ATH0`, and — when the adapter needs it —
     * `ATTA`/`ATCER` plus CAN flow-control setup.
     */
    suspend fun initialize(hint: ProtocolHint = ProtocolHint()) {
        val reset = request("ATZ;ATE0", timeout = 3000)
        if (reset == null) {
            // Faulty-firmware clones (ELM327 v2.2 rebrands): the recovery pair from the source app.
            request("ATTA", timeout = 3000)
            request("ATCER", timeout = 3000)
            request("ATZ;ATE0", timeout = 3000)
        }
        request("ATSP ${hint.sp}")
        if (hint.responseFilter.isBlank()) request("ATCRA") else request("ATCRA ${hint.responseFilter}")
        request("ATSH ${hint.requestHeader}")
        request("ATST 32")
        request("ATR0")
        request("ATS0")
        request("ATL0")
        request("ATH0")
        if (hint.physicalAddressing) {
            // Flow control only makes sense with a known responder; harmless elsewhere.
            request("ATFCSH ${hint.flowControlHeader}")
            request("ATFCSD ${hint.flowControlData}")
            request("ATFCSM1")
        }
        // The first PID usually wakes the vehicle bus; treat any answer as success.
        val probe = request("0100", timeout = 5000)
        if (probe == null || probe.contains("UNABLE", ignoreCase = true) || probe.contains("ERROR", ignoreCase = true)) {
            throw Elm327Exception("The adapter is connected but the car is not answering (ignition on?)")
        }
        initialized = true
    }

    val isInitialized: Boolean get() = initialized

    /** Sends one raw AT command and returns the cleaned response lines. */
    suspend fun command(raw: String, timeoutMs: Long = DEFAULT_TIMEOUT): List<String> =
        cleanResponse(request(raw, timeoutMs) ?: "", raw)

    /**
     * Sends one OBD request (e.g. `010D`) and returns the compacted hex payload of the first
     * data line (echo/search/headers stripped), or null on NO DATA / timeout / error.
     */
    suspend fun queryPid(modeAndPid: String, timeoutMs: Long = DEFAULT_TIMEOUT): String? {
        val raw = request(modeAndPid, timeoutMs) ?: return null
        val lines = cleanResponse(raw, modeAndPid)
        // The ELM echoes the service byte + 0x40 (01 -> 41, 22 -> 62) followed by the pid/did,
        // so only the first (service) byte is transformed, whatever the request length.
        val expectEcho = (modeAndPid.take(2).toIntOrNull(16)?.plus(0x40)?.let { "%02X".format(it) } ?: return null) +
            modeAndPid.drop(2).uppercase()
        val hex = lines.firstNotNullOfOrNull { line ->
            val h = line.compactHex()
            h.takeIf { it.length >= 4 && it.all { c -> c.isDigit() || c in 'A'..'F' } }
        } ?: return null
        if (hex.startsWith("NO", true) || hex.contains("ERROR", true) || hex.startsWith("7F", true)) return null
        // With headers off the payload starts with the mode echo (e.g. 41 0D): drop it.
        return if (hex.startsWith(expectEcho)) hex.drop(expectEcho.length) else hex
    }

    /** Reads stored DTCs: mode 03 (confirmed), 07 (pending) and 0A (permanent). */
    suspend fun readDtcs(): List<Dtc> {
        val all = ArrayList<Dtc>()
        all += readDtcMode("03", Dtc.Status.CONFIRMED)
        all += readDtcMode("07", Dtc.Status.PENDING)
        all += readDtcMode("0A", Dtc.Status.PERMANENT)
        return all
    }

    private suspend fun readDtcMode(mode: String, status: Dtc.Status): List<Dtc> {
        val raw = request(mode, DTC_TIMEOUT) ?: return emptyList()
        val hex = cleanResponse(raw, mode).joinToString("") { it.compactHex() }
        if (!hex.all { it.isDigit() || it in 'A'..'F' }) return emptyList()
        // Response starts with mode+0x40 (43/47/4A); a following byte is the DTC count.
        val body = when {
            hex.startsWith("43") -> hex.drop(2)
            hex.startsWith("47") -> hex.drop(2)
            hex.startsWith("4A") -> hex.drop(2)
            else -> return emptyList()
        }
        val codes = ArrayList<Dtc>()
        var i = 0
        // Each DTC is 2 bytes; count byte handling differs per adapter, so parse in pairs and
        // skip pairs that decode to 0000 (padding).
        while (i + 4 <= body.length) {
            val word = body.substring(i, i + 4)
            i += 4
            val code = decodeDtc(word)
            if (code != null) codes += Dtc(code, status)
        }
        return codes
    }

    /** Clears stored DTCs and freeze frames (mode 04). Returns true when accepted. */
    suspend fun clearDtcs(): Boolean {
        val raw = request("04", DTC_TIMEOUT) ?: return false
        return cleanResponse(raw, "04").any { it.compactHex().startsWith("44") }
    }

    /** Reads the control-module voltage reported by the adapter itself (`ATRV`). */
    suspend fun readVoltage(): Double? {
        val raw = request("ATRV", DEFAULT_TIMEOUT) ?: return null
        val m = Regex("(\\d+\\.\\d+)").find(raw) ?: return null
        return m.groupValues[1].toDoubleOrNull()
    }

    /** One request/response cycle, with one retry after a BUSY/STOPPED answer. */
    private suspend fun request(command: String, timeout: Long = DEFAULT_TIMEOUT): String? {
        repeat(2) { attempt ->
            transport.writeLine(command)
            val response = transport.readUntilPrompt(timeout)
            if (response == null) return@repeat
            val busy = response.contains("BUSY", true) || response.contains("STOPPED", true)
            val cleaned = cleanResponse(response, command)
            val meaningful = cleaned.any { it.isNotBlank() }
            if (busy && attempt == 0) {
                log("$command: adapter busy, retrying")
                return@repeat
            }
            if (meaningful || !busy) return response
        }
        return null
    }

    /**
     * Splits a raw response into logical lines and drops what is not data: the echoed command,
     * SEARCHING.../STOPPED notices, blank lines and the OK after AT commands.
     */
    private fun cleanResponse(raw: String?, command: String): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val cmd = command.trim().uppercase()
        return raw.split('\n')
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .filterNot { line ->
                val up = line.uppercase()
                up == cmd ||
                    up == "$cmd>" ||
                    up.startsWith("SEARCHING") ||
                    up.startsWith("STOPPED") ||
                    up.startsWith("BUS INIT") ||
                    up.startsWith("BUS INIT:") ||
                    up.startsWith("OK") ||
                    up == "?" ||
                    up.startsWith("ELM") ||
                    up.startsWith(">")
            }
    }

    data class Dtc(val code: String, val status: Status) {
        enum class Status { CONFIRMED, PENDING, PERMANENT }
    }

    companion object {
        const val DEFAULT_TIMEOUT = 1000L
        const val DTC_TIMEOUT = 5000L

        /** Decodes one 16-bit DTC word (e.g. "0421" -> P0421) per SAE J2012; null for 0000. */
        fun decodeDtc(word: String): String? {
            if (word.length != 4 || !word.all { it.isDigit() || it in 'A'..'F' }) return null
            val value = word.toInt(16)
            if (value == 0) return null
            val letters = "PCBU"
            val firstBits = (value shr 14) and 0b11
            val letter = letters[firstBits]
            val firstDigit = ((value shr 12) and 0b11).toString()
            val rest = "%03X".format(value and 0x0FFF)
            return "$letter$firstDigit$rest"
        }
    }
}
