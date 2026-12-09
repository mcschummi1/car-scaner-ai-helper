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

    /**
     * Freeze frame (mode 02): the ECU's own snapshot of the conditions at the moment the
     * first stored fault fired. Standard OBD2, works on every compliant car. Individual
     * values are null when that PID is unsupported or the frame is empty.
     */
    data class FreezeFrame(
        /** The fault code that created the frame (mode 02 PID 02). */
        val dtc: String?,
        val rpm: Double?,
        val speedKmh: Double?,
        val loadPct: Double?,
        val coolantC: Double?,
        val intakeTempC: Double?,
        val mapKpa: Double?,
        val throttlePct: Double?,
        val mafGs: Double?,
        val shortTermTrimPct: Double?,
        val longTermTrimPct: Double?,
    ) {
        /** One-line summary for prompts and reports. */
        fun describe(): String {
            val parts = ArrayList<String>()
            dtc?.let { parts.add("fault $it") }
            rpm?.let { parts.add("${it.toInt()} rpm") }
            speedKmh?.let { parts.add("${it.toInt()} km/h") }
            coolantC?.let { parts.add("coolant ${it.toInt()}\u00b0C") }
            intakeTempC?.let { parts.add("IAT ${it.toInt()}\u00b0C") }
            mapKpa?.let { parts.add("MAP ${it.toInt()} kPa") }
            throttlePct?.let { parts.add("throttle ${it.toInt()}%") }
            loadPct?.let { parts.add("load ${it.toInt()}%") }
            mafGs?.let { parts.add("MAF %.1f g/s".format(it)) }
            shortTermTrimPct?.let { parts.add("STFT %.0f%%".format(it)) }
            longTermTrimPct?.let { parts.add("LTFT %.0f%%".format(it)) }
            return if (parts.isEmpty()) "empty freeze frame" else parts.joinToString(", ")
        }
    }

    suspend fun readFreezeFrame(): FreezeFrame? {
        suspend fun pid(hex: String): Double? = queryPid("02$hex")?.let { body ->
            when (hex) {
                "04" -> body.take(2).toIntOrNull(16)?.let { it * 100.0 / 255.0 }
                "05", "0F" -> body.take(2).toIntOrNull(16)?.let { it - 40.0 }
                "0B" -> body.take(2).toIntOrNull(16)?.toDouble()
                "0C" -> body.take(4).toIntOrNull(16)?.let { it / 4.0 }
                "0D" -> body.take(2).toIntOrNull(16)?.toDouble()
                "10" -> body.take(4).toIntOrNull(16)?.let { it / 100.0 }
                "11" -> body.take(2).toIntOrNull(16)?.let { it * 100.0 / 255.0 }
                "06", "07" -> body.take(2).toIntOrNull(16)?.let { (it - 128) * 100.0 / 128.0 }
                else -> null
            }
        }
        val dtcWord = queryPid("0202")
        val dtc = dtcWord?.take(4)?.let { decodeDtc(it) }
        val frame = FreezeFrame(
            dtc = dtc,
            rpm = pid("0C"),
            speedKmh = pid("0D"),
            loadPct = pid("04"),
            coolantC = pid("05"),
            intakeTempC = pid("0F"),
            mapKpa = pid("0B"),
            throttlePct = pid("11"),
            mafGs = pid("10"),
            shortTermTrimPct = pid("06"),
            longTermTrimPct = pid("07"),
        )
        // A frame with neither a code nor a single value is just "NO DATA" noise.
        return if (dtc == null && frame.rpm == null && frame.speedKmh == null) null else frame
    }

    /**
     * Reads the 17-character VIN (mode 09 PID 02). The answer is multi-line, hex-coded ASCII,
     * and its framing differs per adapter (ISO-TP numbered lines or plain consecutive frames),
     * so the parser tolerates both and extracts the VIN with the standard alphabet
     * (no I/O/Q). Returns null when the ECU or adapter does not answer.
     */
    suspend fun readVin(): String? {
        val raw = request("0902", DTC_TIMEOUT) ?: return null
        val hex = StringBuilder()
        for (line in cleanResponse(raw, "0902")) {
            // Drop an ISO-TP frame index ("0:", "1:") if the adapter numbers its lines.
            val colon = line.indexOf(':')
            val data = if (colon in 0..2) line.substring(colon + 1) else line
            hex.append(data.filter { it.isDigit() || it in 'A'..'F' || it in 'a'..'f' }.uppercase())
        }
        val all = hex.toString()
        if (all.length < 34) return null
        // The first frame echoes service+PID+count ("490201"); later repeats are padding.
        val body = all.replace("490201", "")
        // Hex-decode and look for the VIN on both alignments (a stray length byte can shift pairs).
        for (offset in 0..1) {
            val chars = StringBuilder()
            var i = offset
            while (i + 2 <= body.length) {
                body.substring(i, i + 2).toIntOrNull(16)?.let { chars.append(((it and 0xFF).toChar())) }
                i += 2
            }
            Regex("[A-HJ-NPR-Z0-9]{17}").find(chars.toString())?.let { return it.value }
        }
        return null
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
