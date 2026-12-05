package com.sebialex.agent.ui.scanner

import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sebialex.agent.AgentApplication
import com.sebialex.agent.data.secure.SecureSettings
import com.sebialex.agent.obd.analysis.DiagnosticAnalyzer
import com.sebialex.agent.obd.analysis.OperatingState
import com.sebialex.agent.obd.analysis.Reading
import com.sebialex.agent.obd.diag.DiagnosticSnapshot
import com.sebialex.agent.obd.elm327.BleElm327Transport
import com.sebialex.agent.obd.elm327.BluetoothScanner
import com.sebialex.agent.obd.elm327.Elm327Device
import com.sebialex.agent.obd.elm327.Elm327Protocol
import com.sebialex.agent.obd.elm327.Elm327Transport
import com.sebialex.agent.obd.elm327.SppElm327Transport
import com.sebialex.agent.obd.net.TinyFishGrounding
import com.sebialex.agent.obd.profile.ObdProfile
import com.sebialex.agent.obd.profile.ObdFormula
import com.sebialex.agent.obd.storage.ObdDb
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Everything the scanner screen shows. */
data class ScannerUiState(
    /** Connection/polling status line for the header. */
    val status: String = "Not connected",
    val busy: Boolean = false,
    val foundDevices: List<Elm327Device> = emptyList(),
    val connectedDevice: Elm327Device? = null,
    val connected: Boolean = false,
    val polling: Boolean = false,
    val profile: ObdProfile? = null,
    val operatingState: String? = null,
    /** pid id -> "12.5 kPa". */
    val readings: Map<String, String> = emptyMap(),
    val anomalies: List<String> = emptyList(),
    val dtcs: List<Elm327Protocol.Dtc> = emptyList(),
    val batteryVoltage: Double? = null,
    val lastError: String? = null,
)

/**
 * Live OBD scanner: BLE or classic SPP ELM327 -> profile-driven PID polling -> deterministic
 * analysis. "Diagnose & Fix" builds a [DiagnosticSnapshot] and hands the formatted prompt to
 * the chat ([sendDiagnosis]), where the app's own AI pipeline takes over (online with web
 * tools, or offline through the on-device model — both preserved).
 */
class ScannerViewModel(
    private val context: Context,
    private val settings: SecureSettings,
    private val obdDb: ObdDb,
) : ViewModel() {

    private val profiles get() = (context.applicationContext as AgentApplication).container.obdProfiles

    private val _state = MutableStateFlow(ScannerUiState())
    val state: StateFlow<ScannerUiState> = _state.asStateFlow()

    private var transport: Elm327Transport? = null
    private var protocol: Elm327Protocol? = null
    private val analyzer = DiagnosticAnalyzer()
    private val requestMutex = Mutex()
    private var pollJob: Job? = null
    private var bleJob: Job? = null
    private var lastSnapshot: DiagnosticSnapshot? = null

    /** Latest readings as values, kept for state detection between UI updates. */
    private val latest = HashMap<String, Reading>()

    val availableProfiles: List<ObdProfile> by lazy { profiles.all() }

    fun activeProfile(): ObdProfile? {
        val id = settings.obdProfileId()
        return availableProfiles.firstOrNull { it.id == id } ?: availableProfiles.firstOrNull()
    }

    fun selectProfile(id: String) {
        settings.setObdProfileId(id)
        _state.value = _state.value.copy(profile = activeProfile())
    }

    fun stopBleScan() {
        runCatching {
            BluetoothScanner.adapter(context)?.bluetoothLeScanner?.stopScan(bleCallback)
        }
        bleJob?.cancel()
    }

    /**
     * Finds connectable adapters: BLE advertisements (never a hardcoded UUID — any device whose
     * advertised name looks like an adapter) plus already-paired classic SPP devices.
     */
    fun scanForDevices() {
        val adapter = BluetoothScanner.adapter(context) ?: run {
            _state.value = _state.value.copy(lastError = "This device has no Bluetooth adapter")
            return
        }
        if (!BluetoothScanner.hasScanPermission(context) || !BluetoothScanner.hasConnectPermission(context)) {
            _state.value = _state.value.copy(lastError = "Grant Nearby devices / Bluetooth permissions first")
            return
        }
        _state.value = _state.value.copy(busy = true, status = "Scanning…", lastError = null)
        val found = LinkedHashMap<String, Elm327Device>()
        BluetoothScanner.classicCandidates(context).forEach { found[it.address] = it }

        val scanner = runCatching { adapter.bluetoothLeScanner }.getOrNull()
        if (scanner != null) {
            runCatching { scanner.startScan(bleCallback) }
            bleJob = viewModelScope.launch {
                delay(BLE_SCAN_MS)
                stopBleScan()
                if (found.isEmpty()) {
                    _state.value = _state.value.copy(
                        status = "No adapter found",
                        busy = false,
                        lastError = "Turn the adapter on (ignition on) and scan again. Paired classic adapters also appear here.",
                    )
                } else {
                    _state.value = _state.value.copy(
                        status = "${found.size} adapter(s) found",
                        foundDevices = found.values.toList(),
                        busy = false,
                    )
                }
            }
        } else {
            _state.value = _state.value.copy(
                status = "${found.size} paired adapter(s)",
                foundDevices = found.values.toList(),
                busy = false,
                lastError = if (found.isEmpty()) "BLE scanning unavailable; pair the adapter in Android Bluetooth settings first" else null,
            )
        }
        // Publish the classic candidates immediately; BLE results arrive via callback.
        if (found.isNotEmpty()) _state.value = _state.value.copy(foundDevices = found.values.toList())
    }

    private val bleCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name ?: return
            if (!BluetoothScanner.looksLikeObd(name)) return
            val device = Elm327Device(name, result.device.address, ble = true)
            synchronized(_state) {
                val current = _state.value
                if (current.foundDevices.none { it.address == device.address }) {
                    _state.value = current.copy(foundDevices = current.foundDevices + device)
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            _state.value = _state.value.copy(lastError = "BLE scan failed (code $errorCode)")
        }
    }

    /** Connects and runs the profile's ELM327 init sequence. */
    fun connect(device: Elm327Device) {
        val profile = activeProfile() ?: run {
            _state.value = _state.value.copy(lastError = "No vehicle profile available")
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true, status = "Connecting to ${device.name}…", lastError = null)
            val adapter = BluetoothScanner.adapter(context)
            val remote = adapter?.getRemoteDevice(device.address)
            val t: Elm327Transport = when {
                device.ble && remote != null -> BleElm327Transport(context, remote)
                remote != null -> SppElm327Transport(context, remote)
                else -> run {
                    _state.value = _state.value.copy(busy = false, status = "Not connected", lastError = "Unknown device")
                    return@launch
                }
            }
            try {
                t.connect()
                val p = Elm327Protocol(t) { line -> _state.value = _state.value.copy(status = line) }
                _state.value = _state.value.copy(status = "Initializing ELM327 (${profile.make} ${profile.model})…")
                val hint = Elm327Protocol.ProtocolHint(
                    sp = profile.protocol.sp,
                    requestHeader = profile.protocol.requestHeader,
                    responseFilter = profile.protocol.responseFilter,
                    flowControlHeader = profile.protocol.flowControlHeader,
                    flowControlData = profile.protocol.flowControlData,
                    physicalAddressing = profile.protocol.physicalAddressing,
                )
                p.initialize(hint)
                transport = t
                protocol = p
                analyzer.reset()
                latest.clear()
                _state.value = _state.value.copy(
                    busy = false,
                    connected = true,
                    connectedDevice = device,
                    status = "Connected to ${device.name}",
                    profile = profile,
                )
                startPolling()
            } catch (e: Exception) {
                runCatching { t.disconnect() }
                _state.value = _state.value.copy(
                    busy = false,
                    connected = false,
                    connectedDevice = null,
                    status = "Not connected",
                    lastError = e.message ?: "Connection failed",
                )
            }
        }
    }

    fun disconnect() {
        stopPolling()
        transport?.disconnect()
        transport = null
        protocol = null
        _state.value = _state.value.copy(
            connected = false,
            polling = false,
            connectedDevice = null,
            status = "Not connected",
        )
    }

    fun startPolling() {
        val profile = _state.value.profile ?: activeProfile() ?: return
        if (pollJob?.isActive == true) return
        _state.value = _state.value.copy(polling = true)
        pollJob = viewModelScope.launch {
            while (true) {
                pollOnce(profile)
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
        _state.value = _state.value.copy(polling = false)
    }

    private suspend fun pollOnce(profile: ObdProfile) {
        val p = protocol ?: return
        requestMutex.withLock {
            val readings = ArrayList<Reading>()
            for (pid in profile.pids) {
                val raw = p.queryPid(pid.request) ?: continue
                val value = decode(pid, raw) ?: continue
                val reading = Reading(pid.id, pid.label, pid.unit, value)
                readings += reading
                latest[pid.id] = reading
            }
            if (readings.isEmpty()) return
            val rpm = latest["rpm"]?.value
            val coolant = latest["coolant"]?.value
            val throttle = latest["throttle"]?.value ?: latest["engine_load"]?.value ?: 0.0
            val speed = latest["speed"]?.value
            val opState = if (rpm != null && coolant != null) {
                OperatingState.detect(rpm, coolant, throttle, speed)
            } else null
            val anomalies = if (opState != null) analyzer.analyze(opState, readings, profile) else emptyList()
            _state.value = _state.value.copy(
                readings = readings.associate { it.pidId to fmt(it.value) + " " + it.unit },
                operatingState = opState?.label,
                anomalies = anomalies.map { it.bullet() },
            )
        }
    }

    private fun decode(pid: ObdProfile.PidSpec, hex: String): Double? {
        if (pid.bytes <= 0) return null
        val bytes = DoubleArray(pid.bytes) { i ->
            hex.drop(i * 2).take(2).toIntOrNull(16)?.toDouble() ?: return null
        }
        val f = runCatching { ObdFormula.compile(pid.formula) }.getOrElse { return null }
        val v = runCatching { f(bytes) }.getOrNull() ?: return null
        val min = pid.plausibilityMin
        val max = pid.plausibilityMax
        if (min != null && v < min) return null
        if (max != null && v > max) return null
        return v
    }

    /** Manual "Read fault codes" button. */
    fun readDtcs() {
        val p = protocol ?: return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true, status = "Reading fault codes…")
            val codes = runCatching { p.readDtcs() }.getOrDefault(emptyList())
            _state.value = _state.value.copy(busy = false, dtcs = codes, status = "${codes.size} fault code(s)")
        }
    }

    /** Adapter-side battery voltage (ATRV). */
    fun readVoltage() {
        val p = protocol ?: return
        viewModelScope.launch {
            val v = runCatching { p.readVoltage() }.getOrNull()
            if (v != null) _state.value = _state.value.copy(batteryVoltage = v)
        }
    }

    /**
     * Diagnose & Fix, step one: build the snapshot from the latest data (deterministic path),
     * optionally ground it via TinyFish (when a key is configured) and cache everything under
     * `engine_code+fault_code` for offline reuse. Step two ([sendDiagnosis]) hands the prompt
     * to the chat AI.
     */
    suspend fun buildSnapshot(): DiagnosticSnapshot? {
        val profile = _state.value.profile ?: activeProfile() ?: return null
        val p = protocol ?: return null
        val dtcs = _state.value.dtcs.ifEmpty { runCatching { p.readDtcs() }.getOrDefault(emptyList()) }
        val battery = runCatching { p.readVoltage() }.getOrNull()
        val snapshot = DiagnosticSnapshot.of(
            profile = profile,
            state = OperatingState.entries.firstOrNull { it.label == _state.value.operatingState } ?: OperatingState.TRANSIENT,
            readings = latest.values.toList(),
            anomalies = _state.value.anomalies.map { a ->
                com.sebialex.agent.obd.analysis.Anomaly("", a, com.sebialex.agent.obd.analysis.Anomaly.Severity.HIGH)
            },
            dtcs = dtcs,
            batteryVoltage = battery ?: _state.value.batteryVoltage,
            alreadyReplaced = obdDb.replacedParts(profile.id),
            cachedNotes = obdDb.cachedNotes(cacheKeyFor(profile, dtcs)),
            takenAtMs = System.currentTimeMillis(),
        )
        lastSnapshot = snapshot
        com.sebialex.agent.obd.diag.CarDataHub.update(snapshot)
        _state.value = _state.value.copy(dtcs = dtcs, batteryVoltage = snapshot.batteryVoltage)
        // Web grounding is best-effort and only with a key; failures never block the handoff.
        settings.tinyFishKey()?.let { key ->
            if (snapshot.anomalies.isNotEmpty() || snapshot.dtcs.isNotEmpty()) {
                val query = TinyFishGrounding.buildQuery(
                    snapshot.vehicle,
                    snapshot.engineCode,
                    snapshot.dtcs.firstOrNull()?.code,
                    snapshot.topAnomaly,
                )
                viewModelScope.launch {
                    val guide = TinyFishGrounding(key).searchAndFetch(query)
                    if (guide != null) {
                        obdDb.cacheNote(snapshot.cacheKey(), query, guide.markdown.take(4000), guide.sources)
                    }
                }
            }
        }
        return snapshot
    }

    fun promptFor(snapshot: DiagnosticSnapshot?): String? = snapshot?.toPrompt()

    fun lastDiagnosis(): DiagnosticSnapshot? = lastSnapshot

    private fun cacheKeyFor(profile: ObdProfile, dtcs: List<Elm327Protocol.Dtc>): String =
        profile.engineCode.replace(" ", "").uppercase() + "+" +
            (dtcs.map { it.code }.sorted().joinToString("|").ifEmpty { "NODTC" })

    override fun onCleared() {
        stopPolling()
        stopBleScan()
        transport?.disconnect()
        super.onCleared()
    }

    companion object {
        const val POLL_INTERVAL_MS = 250L
        const val BLE_SCAN_MS = 6000L

        fun fmt(v: Double): String =
            if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(v).trimEnd('0').trimEnd('.')
    }
}
