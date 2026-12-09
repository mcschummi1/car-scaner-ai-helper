package com.sebialex.agent.ui.scanner

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sebialex.agent.AgentApplication
import com.sebialex.agent.data.secure.SecureSettings
import com.sebialex.agent.obd.analysis.Bands
import com.sebialex.agent.obd.analysis.DiagnosticAnalyzer
import com.sebialex.agent.obd.analysis.OperatingState
import com.sebialex.agent.obd.analysis.Reading
import com.sebialex.agent.obd.diag.DiagnosticSnapshot
import com.sebialex.agent.obd.diag.TripRecorder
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
    /** Frozen frame stored alongside the current fault codes (mode 02), null when none. */
    val freezeFrame: Elm327Protocol.FreezeFrame? = null,
    val batteryVoltage: Double? = null,
    val lastError: String? = null,
    /** pid id -> Band.name (GREEN/YELLOW/RED) for value coloring in the dashboard. */
    val bands: Map<String, String> = emptyMap(),
    /** Trip Journal: true while a trip is being recorded (adapter connected). */
    val tripRecording: Boolean = false,
    /** One-line live trip banner, e.g. "recording - 12.4 km, 0.8 L". */
    val tripLive: String? = null,
    /** The trip that just ended (shown once until the next connection). */
    val lastTrip: TripRecorder.TripSummary? = null,
    val gpsSpeedKmh: Double? = null,
    val charging: Boolean = false,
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

    /** Device flavor tuning (poll rate, history size, local-AI availability). */
    private val tune by lazy {
        com.sebialex.agent.data.device.DeviceTuner.current(context.applicationContext).also {
            com.sebialex.agent.obd.diag.CarDataHub.maxSamples = it.historySamples
        }
    }

    private val _state = MutableStateFlow(ScannerUiState())
    val state: StateFlow<ScannerUiState> = _state.asStateFlow()

    @Volatile private var transport: Elm327Transport? = null
    @Volatile private var protocol: Elm327Protocol? = null
    private val analyzer = DiagnosticAnalyzer()
    private val requestMutex = Mutex()
    private var pollJob: Job? = null
    private var bleJob: Job? = null
    private var lastSnapshot: DiagnosticSnapshot? = null

    // ---- Trip Journal
    private val tripDb get() = (context.applicationContext as AgentApplication).container.tripDb
    private val tripRecorder = TripRecorder()
    private var tripActive = false
    private var lastTripSampleMs = 0L
    private var lastWatchRowMs = 0L

    // ---- GPS speed (second speed source; wheelspin detector needs the delta)
    @Volatile private var gpsSpeedKmh: Double? = null
    private var gpsListener: LocationListener? = null

    init {
        // The agent's car tools (car_codes / car_vin) reach the adapter through this bridge;
        // the closures run the same request path as the UI, serialized on requestMutex.
        com.sebialex.agent.data.obd.CarBridge.codeReader = { readCodesBlocking() }
        com.sebialex.agent.data.obd.CarBridge.vinReader = { readVinBlocking() }
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun startGps() {
        if (!settings.obdGpsEnabled()) return
        if (!hasLocationPermission() || gpsListener != null) return
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val listener = LocationListener { loc ->
            if (loc.hasSpeed()) gpsSpeedKmh = loc.speed * 3.6
            // Full fix for the agent's car_location / car_weather tools.
            com.sebialex.agent.data.obd.CarBridge.lastFix = com.sebialex.agent.data.obd.CarBridge.GpsFix(
                latitude = loc.latitude,
                longitude = loc.longitude,
                accuracyM = if (loc.hasAccuracy()) loc.accuracy else null,
                speedKmh = if (loc.hasSpeed()) loc.speed * 3.6 else null,
                headingDeg = if (loc.hasBearing()) loc.bearing else null,
                altitudeM = if (loc.hasAltitude()) loc.altitude else null,
                atMs = System.currentTimeMillis(),
            )
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, listener, context.mainLooper)
            gpsListener = listener
        } catch (_: SecurityException) {
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun stopGps() {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        gpsListener?.let { listener -> runCatching { lm?.removeUpdates(listener) } }
        gpsListener = null
        gpsSpeedKmh = null
    }

    private fun isCharging(): Boolean = runCatching {
        (context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager)?.isCharging ?: false
    }.getOrDefault(false)

    /** Starts (or restarts) the trip recording for this connection. */
    private fun startTrip(profile: ObdProfile) {
        tripRecorder.reset()
        tripRecorder.start("${profile.make} ${profile.model}", profile.id)
        tripActive = true
        lastTripSampleMs = 0
        startGps()
        _state.value = _state.value.copy(tripRecording = true, tripLive = null, lastTrip = null)
    }

    /** Ends and stores the current trip (no-op when nothing was recorded). */
    private fun endTrip() {
        if (!tripActive) return
        tripActive = false
        stopGps()
        com.sebialex.agent.data.obd.FaultWatcher.clear()
        val profile = _state.value.profile ?: activeProfile() ?: return
        val summary = tripRecorder.end(tripConfig(profile)) ?: return
        // The insert (trip + per-minute series rows + prune to 200) goes to IO: it fired exactly
        // on disconnect, and a main-thread SQLite write there stalled the UI while the user was
        // scrolling the fresh journal. The in-memory summary drives the UI immediately.
        ioScope.launch { runCatching { tripDb.insertTrip(summary) } }
        _state.value = _state.value.copy(tripRecording = false, tripLive = null, lastTrip = summary)
    }

    /** Fire-and-forget IO scope for disk writes; survives onCleared (viewModelScope does not). */
    private val ioScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )

    /** Fuel constants follow the fuel type; displacement parsed from the engine name for the MAP fallback. */
    private fun tripConfig(profile: ObdProfile): TripRecorder.Config = TripRecorder.Config(
        afr = if (profile.fuel == ObdProfile.Fuel.DIESEL) 14.5 else 14.7,
        fuelDensityGL = if (profile.fuel == ObdProfile.Fuel.DIESEL) 840.0 else 745.0,
        displacementL = displacementOf(profile),
    )

    private fun displacementOf(profile: ObdProfile): Double? =
    // "1.4 8V MPI", "0.9 TCe", "2.0 TDI" -> 1.4 / 0.9 / 2.0 litres
        Regex("[0-9]\\.[0-9]").find(profile.engineName)?.value?.toDoubleOrNull()

    /** Trips for the journal list (newest first); SQLite stays off the main thread. */
    suspend fun recentTrips(): List<TripRecorder.TripSummary> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { tripDb.recentTrips(30) }.getOrDefault(emptyList())
        }

    fun deleteTrip(id: Long) = runCatching { tripDb.deleteTrip(id) }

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
        // Remember the binding so this adapter selects this car automatically next time.
        _state.value.connectedDevice?.let { dev ->
            runCatching { obdDb.setGarageBinding(dev.address, id) }
        }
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
        // Garage: this adapter was bound to a car before - select that profile automatically.
        val boundId = runCatching { obdDb.garageProfileFor(device.address) }.getOrNull()
        val profile = (boundId?.let { bound -> availableProfiles.firstOrNull { it.id == bound } }
            ?: activeProfile()) ?: run {
            _state.value = _state.value.copy(lastError = "No vehicle profile available")
            return
        }
        if (boundId != null && boundId != settings.obdProfileId()) settings.setObdProfileId(boundId)
        viewModelScope.launch {
            if (!openSession(device, profile)) return@launch
            // Bind this adapter to this car (unless it already is) and start the trip journal.
            if (boundId != profile.id) runCatching { obdDb.setGarageBinding(device.address, profile.id) }
            startTrip(profile)
            startPolling()
        }
    }

    /**
     * Opens the transport, runs the ELM327 init sequence and flips the UI to connected.
     * Returns false when the session could not be established. With [showErrors] false
     * (reconnect attempts) failures stay quiet: the reconnect loop owns the status line.
     */
    private suspend fun openSession(device: Elm327Device, profile: ObdProfile, showErrors: Boolean = true): Boolean {
        _state.value = _state.value.copy(busy = true, status = "Connecting to ${device.name}…", lastError = null)
        val adapter = BluetoothScanner.adapter(context)
        val remote = adapter?.getRemoteDevice(device.address)
        val t: Elm327Transport = when {
            device.ble && remote != null -> BleElm327Transport(context, remote)
            remote != null -> SppElm327Transport(context, remote)
            else -> {
                _state.value = _state.value.copy(busy = false, status = "Not connected", lastError = "Unknown device")
                return false
            }
        }
        return try {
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
            true
        } catch (e: Exception) {
            runCatching { t.disconnect() }
            if (showErrors) {
                _state.value = _state.value.copy(
                    busy = false,
                    connected = false,
                    connectedDevice = null,
                    status = "Not connected",
                    lastError = e.message ?: "Connection failed",
                )
            }
            false
        }
    }

    fun disconnect() {
        cancelReconnect()
        stopPolling()
        endTrip()
        transport?.disconnect()
        transport = null
        protocol = null
        _state.value = _state.value.copy(
            busy = false,
            connected = false,
            polling = false,
            connectedDevice = null,
            status = "Not connected",
            freezeFrame = null,
        )
    }

    fun startPolling() {
        val profile = _state.value.profile ?: activeProfile() ?: return
        if (pollJob?.isActive == true) return
        _state.value = _state.value.copy(polling = true)
        // The poll loop runs on its own background-priority thread: the BLE/decode work is real
        // CPU work, and marking it background lets the scheduler keep it on the efficiency cores
        // while the AI's threads own the performance cores (EAS places by priority). The thread
        // is dedicated, so the priority sticks and shared state stays single-writer.
        pollJob = viewModelScope.launch(pollDispatcher) {
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            while (true) {
                // A dropped adapter throws out of the transport (BLE write rejected, link gone);
                // the loop must survive it and let the reconnect bring the session back.
                try {
                    pollOnce(profile)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    notePollFailure()
                }
                delay(nextPollDelayMs())
            }
        }
    }

    /** Dedicated poll thread; closed in [onCleared]. */
    private val pollDispatcher = kotlinx.coroutines.newSingleThreadContext("obd-poll")

    private var lastPollRpm = Double.NaN
    private var calmPolls = 0
    private var thermalMs = 0L
    private var thermalFactor = 1f

    /**
     * Adaptive poll delay. The device preset's interval ([Tune.pollIntervalMs], 250 ms on the
     * S24/S22 presets) is used only while it matters: the car is moving or the RPM is swinging.
     * Parked at a stable idle the delay relaxes up to 3x - less BLE traffic, less heat, same
     * insight (the data hub throttles to 1 Hz inside anyway). On top sits a thermal backoff for
     * phones near throttling (Exynos flagships run hot), so a hot device slows down instead of
     * dropping packets or timing out. Thermal is re-read at most every 10 s (binder call).
     */
    private fun nextPollDelayMs(): Long {
        val base = tune.pollIntervalMs
        val rpm = latest["rpm"]?.value
        val moving = (_state.value.gpsSpeedKmh ?: 0.0) > 3.0 ||
            (rpm != null && !lastPollRpm.isNaN() && kotlin.math.abs(rpm - lastPollRpm) > 120.0)
        lastPollRpm = rpm ?: lastPollRpm
        val activity = if (moving) {
            calmPolls = 0
            1.0
        } else {
            calmPolls = (calmPolls + 1).coerceAtMost(4)
            1.0 + calmPolls * 0.5 // 1.5x .. 3.0x while calm
        }
        val now = System.currentTimeMillis()
        if (now - thermalMs > 10_000) {
            thermalMs = now
            thermalFactor = com.sebialex.agent.data.device.DeviceTuner.thermalBackoff(context.applicationContext)
        }
        return (base * activity * thermalFactor).toLong().coerceAtLeast(base)
    }

    fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
        _state.value = _state.value.copy(polling = false)
    }

    // ---- Auto-reconnect ----
    // BLE adapters drop when the ignition blips, the adapter sleeps or the phone wanders out
    // of range. A dropped GATT link is visible on the transport; a wedged adapter (SPP or a
    // silent clone) shows up as polls that return nothing at all. Either way, quietly bring
    // the session back with a growing delay instead of leaving a dead dashboard that says
    // "connected". The trip journal keeps running through the gap.

    /** Consecutive polls that produced no readings at all. */
    private var failedPolls = 0

    /** True while a reconnect attempt loop is running (also read from the poll thread). */
    @Volatile
    private var reconnecting = false

    private var reconnectJob: kotlinx.coroutines.Job? = null

    private fun notePollFailure() {
        failedPolls++
        // A dead GATT link is definitive; otherwise wait for several empty polls before
        // concluding the adapter is gone (a parked car with the ignition off also answers
        // nothing, and there is no point re-initializing the ELM327 for that).
        val dead = transport?.connected == false
        if (dead || failedPolls >= 10) scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (reconnecting) return
        val device = _state.value.connectedDevice ?: return
        val profile = _state.value.profile ?: activeProfile() ?: return
        reconnecting = true
        reconnectJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            var waitMs = 1_000L
            var attempt = 0
            while (attempt < 6) {
                attempt++
                _state.value = _state.value.copy(
                    busy = true,
                    status = "Connection lost — reconnecting to ${device.name} (attempt $attempt of 6)…",
                )
                delay(waitMs)
                waitMs = (waitMs * 2).coerceAtMost(30_000L)
                val ok = runCatching { openSession(device, profile, showErrors = false) }.getOrDefault(false)
                if (ok) {
                    reconnecting = false
                    failedPolls = 0
                    _state.value = _state.value.copy(status = "Reconnected to ${device.name}", lastError = null)
                    // Idempotent: the poll loop never died, this just re-arms it if it did.
                    startPolling()
                    return@launch
                }
            }
            // Gave up: close the session out the way a manual disconnect would.
            reconnecting = false
            runCatching { transport?.disconnect() }
            transport = null
            protocol = null
            _state.value = _state.value.copy(
                busy = false,
                connected = false,
                polling = false,
                connectedDevice = null,
                status = "Not connected",
                lastError = "Lost ${device.name} and could not reconnect — tap it to connect again.",
            )
            endTrip()
        }
    }

    private fun cancelReconnect() {
        reconnectJob?.cancel()
        reconnectJob = null
        reconnecting = false
        failedPolls = 0
    }

    private suspend fun pollOnce(profile: ObdProfile) {
        if (reconnecting) return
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
            if (readings.isEmpty()) {
                notePollFailure()
                return
            }
            failedPolls = 0
            val rpm = latest["rpm"]?.value
            val coolant = latest["coolant"]?.value
            val throttle = latest["throttle"]?.value ?: latest["engine_load"]?.value ?: 0.0
            val speed = latest["speed"]?.value
            val opState = if (rpm != null && coolant != null) {
                OperatingState.detect(rpm, coolant, throttle, speed)
            } else null
            val anomalies = if (opState != null) analyzer.analyze(opState, readings, profile) else emptyList()

            // Per-value band for the dashboard colors (GREEN/YELLOW/RED against healthy ranges).
            val bands = if (opState != null) {
                val ranges = profile.healthyRanges[opState.name].orEmpty()
                val out = LinkedHashMap<String, String>()
                for (r in readings) {
                    val range = ranges[r.pidId] ?: continue
                    out[r.pidId] = Bands.classify(r.value, range).name
                }
                out
            } else emptyMap()

            // Live-data hub for the agent's car_data / car_live_data tools (throttled to 1 Hz inside).
            com.sebialex.agent.obd.diag.CarDataHub.addSample(
                readings.associate { it.label to it.value },
                profile.pids.associate { it.label to it.unit },
                opState?.label,
            )

            // car_watch: while a watch runs, append the merged OBD+GPS row at ~1 Hz.
            // Engine off (RPM < 300) does NOT pause anything: rows keep flowing (GPS and the
            // position stay live) and carry an engine_off flag so the agent knows. Only after
            // 5 continuous minutes of engine off do rows pause entirely (a parked car for the
            // afternoon needs no rows); they resume by themselves when the engine restarts.
            val watchNow = System.currentTimeMillis()
            if (com.sebialex.agent.data.obd.CarWatchStore.recording && watchNow - lastWatchRowMs >= 1000) {
                lastWatchRowMs = watchNow
                val byId = readings.associate { it.pidId to it.value }
                fun value(id: String, labelPart: String): Double? =
                    byId[id] ?: readings.firstOrNull { it.label.lowercase().contains(labelPart) }?.value
                val watchRpm = byId["rpm"]
                val engineOff = watchRpm != null && watchRpm < 300.0
                val watch = com.sebialex.agent.data.obd.CarWatchStore
                if (!engineOff) {
                    watch.engineOff = false
                    watch.engineOffSinceMs = 0L
                    watch.paused = false
                } else {
                    if (!watch.engineOff) {
                        watch.engineOff = true
                        watch.engineOffSinceMs = watchNow
                    }
                    watch.paused = watchNow - watch.engineOffSinceMs >= 300_000L
                }
                if (!watch.paused) {
                    com.sebialex.agent.data.obd.CarWatchStore.append(
                        com.sebialex.agent.data.obd.CarWatchStore.Row(
                            timeMs = watchNow,
                            values = mapOf(
                                "rpm" to byId["rpm"],
                                "speed" to byId["speed"],
                                "coolant" to byId["coolant"],
                                "map" to byId["map"],
                                "maf" to byId["maf"],
                                "throttle" to (byId["throttle"] ?: byId["engine_load"]),
                                "stft" to value("stft", "short term"),
                                "ltft" to value("ltft", "long term"),
                            ),
                            gpsSpeedKmh = gpsSpeedKmh,
                            latitude = com.sebialex.agent.data.obd.CarBridge.lastFix?.latitude,
                            longitude = com.sebialex.agent.data.obd.CarBridge.lastFix?.longitude,
                            engineOff = engineOff,
                        ),
                    )
                }
            }

            // Trip Journal sampling at ~1 Hz; aggregates only, so RAM stays flat on long drives.
            var tripLive: String? = _state.value.tripLive
            var gps = _state.value.gpsSpeedKmh
            var charging = _state.value.charging
            if (tripActive) {
                val now = System.currentTimeMillis()
                if (now - lastTripSampleMs >= 1000) {
                    lastTripSampleMs = now
                    charging = isCharging()
                    gps = gpsSpeedKmh
                    tripRecorder.onSample(
                        TripRecorder.Sample(
                            timeMs = now,
                            readings = readings.associate { it.label to it.value },
                            state = opState?.label,
                            gpsSpeedKmh = gpsSpeedKmh,
                            ambientTempC = latest["ambient"]?.value,
                            charging = charging,
                        ),
                        tripConfig(profile),
                    )
                    tripLive = tripRecorder.liveLine()
                }
            }

            _state.value = _state.value.copy(
                readings = readings.associate { it.pidId to fmt(it.value) + " " + it.unit },
                operatingState = opState?.label,
                anomalies = anomalies.map { it.bullet() },
                bands = bands,
                tripLive = tripLive,
                gpsSpeedKmh = gps,
                charging = charging,
            )

            // Fault watcher: notify once per new critical finding / stored fault code.
            if (settings.obdFaultWatcher()) {
                val texts = readings.associate { it.pidId to fmt(it.value) + " " + it.unit }
                val fresh = com.sebialex.agent.data.obd.FaultWatcher.onFindings(
                    com.sebialex.agent.data.obd.FaultWatcher.criticals(texts, bands),
                    _state.value.dtcs.map { it.code },
                )
                if (fresh.isNotEmpty()) {
                    com.sebialex.agent.data.obd.FaultWatcher.notify(
                        context,
                        "${profile.make} ${profile.model}",
                        fresh,
                    )
                }
            }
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
            // A fault with its frozen frame (what the engine was doing when it triggered).
            val frame = if (codes.isNotEmpty()) runCatching { p.readFreezeFrame() }.getOrNull() else null
            _state.value = _state.value.copy(
                busy = false,
                dtcs = codes,
                freezeFrame = frame,
                status = "${codes.size} fault code(s)" + if (frame != null) " - freeze frame captured" else "",
            )
        }
    }

    /**
     * Live fault-code read for the agent's car_codes tool: stored/pending/permanent DTCs with
     * meanings, repair hints and the freeze frame. Serialized against the poll loop so the
     * adapter never gets two questions at once. Never throws — returns an ERROR sentence.
     */
    private suspend fun readCodesBlocking(): String {
        val p = protocol
            ?: return "ERROR: no adapter connected - the Scanner tab is not connected to an ELM327 adapter right now."
        return try {
            requestMutex.withLock {
                val codes = p.readDtcs()
                val frame = if (codes.isNotEmpty()) runCatching { p.readFreezeFrame() }.getOrNull() else null
                if (codes.isEmpty()) {
                    "No stored, pending or permanent fault codes - the ECU reports a clean memory."
                } else {
                    buildString {
                        append("${codes.size} fault code(s), read live from the adapter:")
                        for (c in codes) {
                            append("\n- ${c.code} (${c.status.name.lowercase()})")
                            com.sebialex.agent.obd.diag.FixGuides.guideFor(c.code)?.let { g ->
                                append("\n  Meaning: ${g.title} - ${g.meaning}")
                                if (g.steps.isNotEmpty()) append("\n  Cheap checks first: ${g.steps.take(3).joinToString("; ")}")
                            }
                        }
                        frame?.let { append("\n\nFreeze frame (engine state when the code stored): ${it.describe()}") }
                    }
                }
            }
        } catch (e: Exception) {
            "ERROR: fault-code read failed (${e.message ?: "adapter unreachable"}). The connection may have dropped; " +
                "the auto-reconnect will bring it back, or ask the user to reconnect."
        }
    }

    /** Live VIN read (mode 09) for the agent's car_vin tool. Same contract as [readCodesBlocking]. */
    private suspend fun readVinBlocking(): String {
        val p = protocol
            ?: return "ERROR: no adapter connected - the Scanner tab is not connected to an ELM327 adapter right now."
        return try {
            requestMutex.withLock {
                val vin = p.readVin()
                    ?: return@withLock "ERROR: the adapter did not return a VIN - some older adapters or ECUs refuse mode 09. " +
                        "Ask the user to read it from the windshield or registration instead."
                "VIN read from the adapter:\n" + com.sebialex.agent.obd.diag.VinDecode.decode(vin)
            }
        } catch (e: Exception) {
            "ERROR: VIN read failed (${e.message ?: "adapter unreachable"})."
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

    /**
     * Prompt for the chat AI, scaled to the selected model: tiny local models (135M-350M) get a
     * short, strict prompt, 0.6-1.2B models a medium one, everything else the full snapshot.
     */
    fun promptFor(snapshot: DiagnosticSnapshot?): String? {
        snapshot ?: return null
        val tier = when (settings.model()) {
            "local/smollm2-135m-instruct", "local/lfm2.5-230m", "local/lfm2.5-350m", "local/smollm2-360m-instruct" ->
                DiagnosticSnapshot.PromptTier.TINY
            "local/qwen3-0.6b", "local/qwen3.5-0.8b", "local/lfm2.5-1.2b-instruct", "local/gemma-4-e2b-it" ->
                DiagnosticSnapshot.PromptTier.SMALL
            else -> DiagnosticSnapshot.PromptTier.FULL
        }
        return snapshot.toPrompt(tier)
    }

    fun lastDiagnosis(): DiagnosticSnapshot? = lastSnapshot

    /** Mechanic report over everything known so far (runs on IO; share via ACTION_SEND). */
    suspend fun buildReport(): String = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val profile = _state.value.profile ?: activeProfile()
        com.sebialex.agent.obd.diag.ReportBuilder.build(
            snapshot = lastSnapshot,
            dtcs = _state.value.dtcs,
            freezeFrame = _state.value.freezeFrame,
            trips = recentTrips(),
            replacedParts = profile?.let { runCatching { obdDb.replacedParts(it.id) }.getOrDefault(emptyList()) } ?: emptyList(),
        )
    }

    private fun cacheKeyFor(profile: ObdProfile, dtcs: List<Elm327Protocol.Dtc>): String =
        profile.engineCode.replace(" ", "").uppercase() + "+" +
            (dtcs.map { it.code }.sorted().joinToString("|").ifEmpty { "NODTC" })

    override fun onCleared() {
        cancelReconnect()
        stopPolling()
        endTrip()
        stopBleScan()
        transport?.disconnect()
        pollDispatcher.close()
        super.onCleared()
    }

    companion object {
        const val POLL_INTERVAL_MS = 250L
        const val BLE_SCAN_MS = 6000L

        fun fmt(v: Double): String =
            if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(v).trimEnd('0').trimEnd('.')
    }
}
