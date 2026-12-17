package com.example.adas

import android.app.Application
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.adas.dms.DmsSourceState
import com.example.adas.dms.DmsState
import com.example.adas.dms.DrowsinessAnalyzer
import com.example.adas.dms.FaceLandmarkSource
import com.example.adas.dms.FaceLandmarks
import com.example.adas.dms.SimulatedFaceLandmarkSource
import com.example.adas.fcw.Box
import com.example.adas.fcw.CollisionAssessment
import com.example.adas.fcw.CollisionEstimator
import com.example.adas.fcw.FcwConfig
import com.example.adas.fcw.ScoredDetection
import com.example.adas.fcw.ThreatLevel
import com.example.adas.geo.GeoLocation
import com.example.adas.geo.GnssLocationProvider
import com.example.adas.guard.AdasGuard
import com.example.adas.guard.DOER_ALIVE_MS
import com.example.adas.guard.createAdasGuard
import com.example.adas.guard.guardGate
import com.example.adas.lane.LaneDepartureTracker
import com.example.adas.lane.LaneLine
import com.example.adas.lane.LaneState
import com.example.adas.obd.ObdBleManager
import com.example.adas.obd.ObdConnectionState
import com.example.adas.obd.SimulatedTelemetrySource
import com.example.adas.obd.TelemetrySource
import com.example.adas.rec.EventRecorder
import com.example.adas.upload.AnomalyPacket
import com.example.adas.upload.DetectionSummary
import com.example.adas.upload.UploadClient
import java.io.File
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Central state holder for the entire ADAS app.
 * Holds live detection results, HUD metrics, alert state, and UI toggles.
 * All composables read from this ViewModel to avoid state duplication.
 */
class AdasViewModel(app: Application) : AndroidViewModel(app) {

    // ── Detection Results ─────────────────────────────────────────────────────

    private val _detections = MutableStateFlow<List<Detection>>(emptyList())
    val detections: StateFlow<List<Detection>> = _detections.asStateFlow()

    // Aspect ratio (width/height) of the upright camera frame; 0 = unknown.
    // Lets the overlay map boxes into the FIT_CENTER letterbox rect.
    private val _frameAspect = MutableStateFlow(0f)
    val frameAspect: StateFlow<Float> = _frameAspect.asStateFlow()

    private val _health = MutableStateFlow(DetectorHealth.OFF)
    val health = _health.asStateFlow()
    private var sessionCounter = 0L
    private var session: Long? = null
    private var watchdog: Job? = null

    fun startCamera(): Long {
        session?.let(::stopCamera)
        val id = ++sessionCounter
        session = id
        val start = SystemClock.elapsedRealtime()
        _health.value = DetectorHealth.STARTING
        eventRecorder.begin(id)
        watchdog = viewModelScope.launch {
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                refreshSpeed(now)
                if (_location.value?.let { now - it.elapsedMs > 10_000L } == true) _location.value = null
                if (isStalled(_health.value, now, start, lastDoerOutputMs)) {
                    clearReadings(DetectorHealth.STALLED)
                }
                if (_liveDms.value) {
                    when (_dmsSourceState.value) {
                        DmsSourceState.STARTING -> if (now - start > 8_000L) driverUnavailable(id)
                        DmsSourceState.RUNNING -> if (now - lastDriverSample > 2_000L) driverUnavailable(id)
                        else -> Unit
                    }
                }
                delay(250)
            }
        }
        return id
    }

    fun stopCamera(id: Long) {
        if (session != id) return
        session = null
        watchdog?.cancel()
        eventRecorder.end(id, SystemClock.elapsedRealtime())
        clearReadings(DetectorHealth.OFF)
        if (_liveDms.value) {
            drowsinessAnalyzer.reset()
            _dmsState.value = DmsState()
            _dmsSourceState.value = DmsSourceState.STOPPED
        }
    }

    private fun clearReadings(state: DetectorHealth) {
        if (_health.value == DetectorHealth.RUNNING) {
            session?.let { eventRecorder.interrupt(it, SystemClock.elapsedRealtime()) }
        }
        _health.value = state
        lastDoerOutputMs = Long.MIN_VALUE / 2
        _detections.value = emptyList()
        _objectCount.value = 0
        _faceBoxes.value = emptyList()
        _frameAspect.value = 0f
        _fps.value = 0
        frameTimestamps.clear()
        collisionEstimator.reset()
        _collisionAssessment.value = CollisionAssessment()
        laneTracker.reset()
        _laneState.value = LaneState()
        rawAlert = AlertState()
        _alertState.value = guardGate(rawAlert, guard.verdict.value)
    }

    fun cameraFailed(id: Long) {
        if (id == session) clearReadings(DetectorHealth.UNAVAILABLE)
    }

    fun onDetection(
        id: Long,
        time: Long,
        aspect: Float,
        results: List<Detection>,
        lowConfidenceResults: List<Detection> = emptyList()
    ) {
        if (session != id) return
        val now = SystemClock.elapsedRealtime()
        if (now - time > MAX_FRAME_AGE_MS) {
            clearReadings(DetectorHealth.STALLED)
            return
        }
        refreshSpeed(now)
        _health.value = DetectorHealth.RUNNING
        _frameAspect.value = aspect
        _detections.value = results
        _objectCount.value = results.size
        updateAlertState(results, lowConfidenceResults, time)
        lastDoerOutputMs = time
        frameTimestamps.addLast(time)
        while (frameTimestamps.isNotEmpty() && now - frameTimestamps.first() > 1000L) {
            frameTimestamps.removeFirst()
        }
        _fps.value = frameTimestamps.size
    }

    // ── HUD Metrics ───────────────────────────────────────────────────────────

    private val _fps = MutableStateFlow(0)
    val fps: StateFlow<Int> = _fps.asStateFlow()

    private val _objectCount = MutableStateFlow(0)
    val objectCount: StateFlow<Int> = _objectCount.asStateFlow()

    private val frameTimestamps = ArrayDeque<Long>()

    // ── Alert State ───────────────────────────────────────────────────────────

    /** UNAVAILABLE: ADAS-Guard rejected this phone's output, so alerts are off (see guardGate). */
    enum class AlertLevel { NONE, CAUTION, DANGER, UNAVAILABLE }
    data class AlertState(
        val level: AlertLevel = AlertLevel.NONE,
        val message: String = ""
    )

    private val _alertState = MutableStateFlow(AlertState())
    val alertState: StateFlow<AlertState> = _alertState.asStateFlow()

    // Ticks once per analyzed frame, so spoken warnings (WarningSpeech.kt) can re-read
    // the current state.
    // No replay: resuming the camera must never announce a previous session's hazard.
    private val _warningFrames = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    internal val warningFrames = _warningFrames.asSharedFlow()

    /**
     * Forward collision warning.
     *
     * This used to be a presence test: "is a box of an interesting class sitting
     * in the middle 40 % of the frame?" That fires identically for a parked car
     * 50 m ahead and a pedestrian stepping out at 3 m — it measures where things
     * are, not whether we are going to hit them. It is now a real estimate:
     * objects are tracked across frames and alerts are driven by time-to-collision
     * from bounding-box scale expansion. See `fcw/CollisionSignals.kt`.
     *
     * The vulnerable-road-user taxonomy that used to live here as `dangerLabels`
     * now lives in [com.example.adas.fcw.VULNERABLE_LABELS], where it earns those
     * classes a longer warning threshold rather than an unconditional alert.
     */
    private val fcwConfig = FcwConfig()
    private val collisionEstimator = CollisionEstimator(fcwConfig)

    private val _collisionAssessment = MutableStateFlow(CollisionAssessment())
    val collisionAssessment: StateFlow<CollisionAssessment> = _collisionAssessment.asStateFlow()

    private fun updateAlertState(
        detections: List<Detection>,
        lowConfidenceDetections: List<Detection>,
        time: Long
    ) {
        val highFloor = fcwConfig.highConfidenceThreshold
        val lowCeiling = (highFloor - 1e-4f).coerceAtLeast(fcwConfig.lowConfidenceThreshold)
        val scored = ArrayList<ScoredDetection>(detections.size + lowConfidenceDetections.size)
        for (d in detections) {
            scored.add(
                ScoredDetection(
                    label = d.label,
                    box = Box(d.boundingBox.left, d.boundingBox.top, d.boundingBox.right, d.boundingBox.bottom),
                    // Detections here already cleared InferenceEngine's per-class threshold.
                    confidence = maxOf(d.confidence, highFloor)
                )
            )
        }
        for (d in lowConfidenceDetections) {
            if (d.confidence < fcwConfig.lowConfidenceThreshold) continue
            scored.add(
                ScoredDetection(
                    label = d.label,
                    box = Box(d.boundingBox.left, d.boundingBox.top, d.boundingBox.right, d.boundingBox.bottom),
                    // Low-confidence detections may only recover existing active tracks.
                    confidence = minOf(d.confidence, lowCeiling)
                )
            )
        }

        // elapsedRealtime, not currentTimeMillis: TTC is a derivative, so a wall
        // clock correction mid-drive would fabricate a collision.
        // A simulated stop must never suppress a real camera warning.
        val lane = _laneState.value
        val assessment = collisionEstimator.updateScored(
            detections = scored,
            nowMs = time,
            egoSpeedKmh = _speedKmh.value.takeUnless { _isObdSimulated.value },
            leftLane = lane.left,
            rightLane = lane.right
        )
        _collisionAssessment.value = assessment

        // A DANGER assessment is the primary recording trigger. The buffer owns
        // cooldown and clip-extension policy, so calling this every frame during a
        // sustained hazard yields one clip, not a burst.
        if (assessment.level == ThreatLevel.DANGER) {
            eventRecorder.trigger(assessment.message, time)
        }

        val speed = _speedKmh.value.takeUnless { _isObdSimulated.value }
        val speedSuffix = if (speed != null) "  ·  $speed km/h" else ""
        rawAlert = when (assessment.level) {
            ThreatLevel.DANGER -> AlertState(AlertLevel.DANGER, assessment.message + speedSuffix)
            ThreatLevel.CAUTION -> AlertState(AlertLevel.CAUTION, assessment.message + speedSuffix)
            ThreatLevel.NONE -> AlertState(AlertLevel.NONE, "")
        }
        _alertState.value = guardGate(rawAlert, guard.verdict.value)
        _warningFrames.tryEmit(Unit)
    }

    // ── ADAS-Guard (RA6E2 trust monitor) ──────────────────────────────────────
    // An independent board decides whether this phone's output can be trusted and
    // drives its own LEDs and buzzer. Off by default; when on, its verdict gates the
    // alert banner (guard/AdasGuard.kt). Heartbeats are sent only while detection
    // frames keep finishing, so a hung pipeline makes the board alarm by itself.

    /** The collision alert before the guard policy is applied. */
    private var rawAlert = AlertState()

    // Capture time of the last successful frame, on the elapsedRealtime clock.
    private var lastDoerOutputMs = Long.MIN_VALUE / 2

    val guard: AdasGuard = createAdasGuard(app, viewModelScope) {
        SystemClock.elapsedRealtime() - lastDoerOutputMs < DOER_ALIVE_MS
    }

    init {
        viewModelScope.launch {
            guard.verdict.collect { _alertState.value = guardGate(rawAlert, it) }
        }
    }

    // ── Lane departure warning (AIS-188) ──────────────────────────────────────
    // Classical CV, no model — firewall-clean like dms/. The speed gate means this
    // stays quiet in city traffic and only speaks up at highway speeds, per
    // UNECE R130, which AIS-188 follows.

    private val laneTracker = LaneDepartureTracker()

    private val _laneState = MutableStateFlow(LaneState())
    val laneState: StateFlow<LaneState> = _laneState.asStateFlow()

    /** Fitted lane boundaries from the analyzer; either may be null. */
    fun updateLane(id: Long, left: LaneLine?, right: LaneLine?) {
        if (id != session || _health.value != DetectorHealth.RUNNING) return
        _laneState.value = laneTracker.update(left, right, _speedKmh.value)
    }

    // ── Event recording (REC) ─────────────────────────────────────────────────
    internal val eventRecorder = EventRecorder(app)
    val recorderState = eventRecorder.state

    fun toggleRecording() {
        eventRecorder.toggleManual(SystemClock.elapsedRealtime())
    }

    // ── OBD Telemetry (vehicle speed via ELM327) ──────────────────────────────
    // Model-agnostic infrastructure: none of this touches the detector or the IDD
    // model. A TelemetrySource (real BLE or simulated) feeds live vehicle data to
    // the HUD. The ViewModel owns stable flows and mirrors whichever source is
    // active, so the UI is unaffected when the source is swapped.

    private val _obdState = MutableStateFlow(ObdConnectionState.DISCONNECTED)
    val obdConnectionState: StateFlow<ObdConnectionState> = _obdState.asStateFlow()

    private val _speedKmh = MutableStateFlow<Int?>(null)
    val speedKmh: StateFlow<Int?> = _speedKmh.asStateFlow()

    private val _speedSource = MutableStateFlow(SpeedSource.UNKNOWN)
    val speedSource = _speedSource.asStateFlow()

    private fun refreshSpeed(now: Long = SystemClock.elapsedRealtime()) {
        val source = telemetrySource
        val sample = source?.telemetry?.value
        val fix = _location.value
        val best = selectSpeed(now, source?.connectionState?.value == ObdConnectionState.CONNECTED,
            _isObdSimulated.value, sample?.speedKmh, sample?.speedElapsedMs, fix?.speedKmh, fix?.elapsedMs)
        _speedKmh.value = best.kmh
        _speedSource.value = best.source
    }

    private val _rpm = MutableStateFlow<Int?>(null)
    val rpm: StateFlow<Int?> = _rpm.asStateFlow()

    private val _coolantC = MutableStateFlow<Int?>(null)
    val coolantC: StateFlow<Int?> = _coolantC.asStateFlow()

    private val _throttlePct = MutableStateFlow<Int?>(null)
    val throttlePct: StateFlow<Int?> = _throttlePct.asStateFlow()

    private val _obdError = MutableStateFlow<String?>(null)
    val obdError: StateFlow<String?> = _obdError.asStateFlow()

    private val _isObdSimulated = MutableStateFlow(false)
    val isObdSimulated: StateFlow<Boolean> = _isObdSimulated.asStateFlow()

    private var telemetrySource: TelemetrySource? = null
    private var telemetryJob: Job? = null

    /** Connect to a real ELM327 BLE adapter. Caller must already hold BT permissions. */
    fun connectObd() {
        _isObdSimulated.value = false
        activateSource(ObdBleManager(getApplication()))
    }

    /** Toggle the bench simulator (synthetic speed curve, no hardware). */
    fun setObdSimulated(enabled: Boolean) {
        if (enabled) {
            _isObdSimulated.value = true
            activateSource(SimulatedTelemetrySource())
        } else {
            disconnectObd()
        }
    }

    /** Stop any active source and reset telemetry to disconnected. */
    fun disconnectObd() {
        telemetryJob?.cancel()
        telemetryJob = null
        telemetrySource?.stop()
        telemetrySource = null
        _isObdSimulated.value = false
        _obdState.value = ObdConnectionState.DISCONNECTED
        refreshSpeed()
        _rpm.value = null
        _coolantC.value = null
        _throttlePct.value = null
    }

    private fun activateSource(source: TelemetrySource) {
        telemetryJob?.cancel()
        telemetrySource?.stop()
        telemetrySource = source
        telemetryJob = viewModelScope.launch {
            launch {
                source.connectionState.collect {
                    _obdState.value = it
                    refreshSpeed()
                }
            }
            launch {
                source.telemetry.collect {
                    refreshSpeed()
                    _rpm.value = it.rpm
                    _coolantC.value = it.coolantC
                    _throttlePct.value = it.throttlePct
                }
            }
            launch { source.lastError.collect { _obdError.value = it } }
        }
        source.start()
    }

    // ── GNSS geolocation (position + speed fallback) ──────────────────────────
    // Model-agnostic infra. Provides a live location fix for anomaly tagging, and
    // — since a GPS fix carries speed-over-ground — feeds the HUD speed when no OBD
    // adapter is connected (real speed with zero extra hardware).

    private val gnss by lazy { GnssLocationProvider(getApplication()) }
    private var gnssJob: Job? = null

    private val _location = MutableStateFlow<GeoLocation?>(null)
    val location: StateFlow<GeoLocation?> = _location.asStateFlow()

    /** Start GNSS updates. Caller must already hold a location permission. */
    fun startGnss() {
        if (gnssJob != null) return
        gnss.start()
        gnssJob = viewModelScope.launch {
            gnss.location.collect { fix ->
                val now = SystemClock.elapsedRealtime()
                _location.value = fix?.takeIf { now - it.elapsedMs in 0L..10_000L }
                refreshSpeed(now)
            }
        }
    }

    fun stopGnss() {
        gnssJob?.cancel()
        gnssJob = null
        gnss.stop()
        _location.value = null
        refreshSpeed()
    }

    // ── PII redaction (on-device face blur) ───────────────────────────────────
    // Best-effort rectangles from the latest analyzed frame.

    private val _faceBoxes = MutableStateFlow<List<RectF>>(emptyList())
    val faceBoxes: StateFlow<List<RectF>> = _faceBoxes.asStateFlow()

    fun updateFaceBoxes(id: Long, boxes: List<RectF>) {
        if (session != id || _health.value != DetectorHealth.RUNNING) return
        _faceBoxes.value = boxes
    }

    // ── DDAWS: driver drowsiness & attention (AIS-184) ────────────────────────
    // Model-agnostic infra, same shape as the OBD wiring above: a FaceLandmarkSource
    // (front camera or the bench simulator) feeds DrowsinessAnalyzer, and the HUD
    // renders whatever comes out. Nothing here touches InferenceEngine, so it stays
    // outside the IDD licence firewall — see dms/DrowsinessSignals.kt.

    private val drowsinessAnalyzer = DrowsinessAnalyzer()

    private val _dmsState = MutableStateFlow(DmsState())
    val dmsState: StateFlow<DmsState> = _dmsState.asStateFlow()

    private val _dmsSourceState = MutableStateFlow(DmsSourceState.STOPPED)
    val dmsSourceState: StateFlow<DmsSourceState> = _dmsSourceState.asStateFlow()

    private val _isDmsSimulated = MutableStateFlow(false)
    val isDmsSimulated: StateFlow<Boolean> = _isDmsSimulated.asStateFlow()

    private val _liveDms = MutableStateFlow(false)
    val liveDms = _liveDms.asStateFlow()
    private var lastDriverSample = 0L

    fun setLiveDms(enabled: Boolean) {
        stopDms()
        _liveDms.value = enabled
    }

    fun driverStarting(id: Long) {
        if (session == id && _liveDms.value) _dmsSourceState.value = DmsSourceState.STARTING
    }

    fun driverUnavailable(id: Long) {
        if (session != id || !_liveDms.value) return
        drowsinessAnalyzer.reset()
        _dmsSourceState.value = DmsSourceState.ERROR
        _dmsState.value = DmsState()
    }

    fun onDriverFace(id: Long, face: FaceLandmarks?, time: Long) {
        if (session != id || !_liveDms.value) return
        if (SystemClock.elapsedRealtime() - time > MAX_FRAME_AGE_MS) return driverUnavailable(id)
        _dmsSourceState.value = DmsSourceState.RUNNING
        lastDriverSample = time
        _dmsState.value = drowsinessAnalyzer.update(face, time)
    }

    private var dmsSource: FaceLandmarkSource? = null
    private var dmsJob: Job? = null

    /** Toggle the bench simulator (scripted drowsy driver, no camera). */
    fun setDmsSimulated(enabled: Boolean) {
        if (enabled) {
            stopDms()
            _isDmsSimulated.value = true
            activateDmsSource(SimulatedFaceLandmarkSource())
        } else {
            stopDms()
        }
    }

    /** Stop the active source and reset the driver-state readout. */
    fun stopDms() {
        _liveDms.value = false
        dmsJob?.cancel()
        dmsJob = null
        dmsSource?.stop()
        dmsSource = null
        drowsinessAnalyzer.reset()
        _isDmsSimulated.value = false
        _dmsSourceState.value = DmsSourceState.STOPPED
        _dmsState.value = DmsState()
    }

    private fun activateDmsSource(source: FaceLandmarkSource) {
        dmsJob?.cancel()
        dmsSource?.stop()
        dmsSource = source
        dmsJob = viewModelScope.launch {
            launch { source.sourceState.collect { _dmsSourceState.value = it } }
            launch {
                source.landmarks.collect { face ->
                    // elapsedRealtime, not currentTimeMillis: PERCLOS and the
                    // microsleep timer must not jump if the wall clock is corrected.
                    _dmsState.value =
                        drowsinessAnalyzer.update(face, SystemClock.elapsedRealtime())
                }
            }
        }
        source.start()
    }

    override fun onCleared() {
        super.onCleared()
        telemetrySource?.stop()
        dmsSource?.stop()
        guard.stop()
        session?.let(::stopCamera)
        eventRecorder.close()
        stopGnss()
    }

    // ── Settings ──────────────────────────────────────────────────────────────

    data class InferenceRuntimeInfo(
        val modelVersion: String = ModelLoader.BUNDLED_MODEL_VERSION,
        val accelerator: InferenceEngine.Accelerator = InferenceEngine.Accelerator.CPU,
        val isQuantized: Boolean = true,
        val inputWidth: Int = 320,
        val inputHeight: Int = 320,
        val avgInferenceMs: Float = 0f
    )

    private val _inferenceInfo = MutableStateFlow(InferenceRuntimeInfo())
    val inferenceInfo: StateFlow<InferenceRuntimeInfo> = _inferenceInfo.asStateFlow()

    fun updateInferenceInfo(id: Long, info: InferenceRuntimeInfo) {
        if (session == id) _inferenceInfo.value = info
    }

    private val preferences = app.getSharedPreferences("appearance", Application.MODE_PRIVATE)
    private val _isDarkTheme = MutableStateFlow(preferences.getBoolean("dark", true))
    val isDarkTheme: StateFlow<Boolean> = _isDarkTheme.asStateFlow()

    private val _useGpuDelegate = MutableStateFlow(preferences.getBoolean("gpu_delegate", false))
    val useGpuDelegate: StateFlow<Boolean> = _useGpuDelegate.asStateFlow()

    fun setUseGpuDelegate(enabled: Boolean) {
        _useGpuDelegate.value = enabled
        preferences.edit().putBoolean("gpu_delegate", enabled).apply()
    }

    private val _voiceWarnings = MutableStateFlow(preferences.getBoolean("voice_warnings", true))
    val voiceWarnings: StateFlow<Boolean> = _voiceWarnings.asStateFlow()

    fun setVoiceWarnings(enabled: Boolean) {
        _voiceWarnings.value = enabled
        preferences.edit().putBoolean("voice_warnings", enabled).apply()
    }

    fun toggleTheme() {
        _isDarkTheme.value = !_isDarkTheme.value
        preferences.edit().putBoolean("dark", _isDarkTheme.value).apply()
    }

    val confidenceThreshold = InferenceEngine.DEFAULT_CONFIDENCE_THRESHOLD

    // ── Local cloud ───────────────────────────────────────────────────────────

    companion object {
        private const val DEFAULT_CLOUD_BASE_URL = "http://localhost:8000"
        private const val CLOUD_BASE_URL_KEY = "base_url"
        private const val CLOUD_API_KEY = "api_key"

        internal fun normalizeCloudBaseUrl(baseUrl: String): String? {
            val normalized = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_CLOUD_BASE_URL }
            val uri = runCatching { URI(normalized) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase()
            return normalized.takeIf {
                (scheme == "http" || scheme == "https") && uri.host != null &&
                    uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null
            }
        }
    }

    private val cloudPreferences = app.getSharedPreferences("local_cloud", Application.MODE_PRIVATE)
    private val _cloudBaseUrl = MutableStateFlow(
        normalizeCloudBaseUrl(cloudPreferences.getString(CLOUD_BASE_URL_KEY, "").orEmpty())
            ?: DEFAULT_CLOUD_BASE_URL
    )
    val cloudBaseUrl: StateFlow<String> = _cloudBaseUrl.asStateFlow()
    private val _cloudApiKey = MutableStateFlow(cloudPreferences.getString(CLOUD_API_KEY, "").orEmpty())
    val cloudApiKey: StateFlow<String> = _cloudApiKey.asStateFlow()

    fun setCloudServer(baseUrl: String, apiKey: String) {
        val normalizedUrl = normalizeCloudBaseUrl(baseUrl) ?: return
        val normalizedKey = apiKey.trim()
        cloudPreferences.edit()
            .putString(CLOUD_BASE_URL_KEY, normalizedUrl)
            .putString(CLOUD_API_KEY, normalizedKey)
            .apply()
        _cloudBaseUrl.value = normalizedUrl
        _cloudApiKey.value = normalizedKey
    }

    enum class UploadStatus { IDLE, UPLOADING, SUCCESS, FAILED }
    enum class ModelSyncStatus { IDLE, SYNCING, UPDATED, FAILED }

    private val _uploadStatus = MutableStateFlow(UploadStatus.IDLE)
    val uploadStatus: StateFlow<UploadStatus> = _uploadStatus.asStateFlow()
    private var uploadJob: Job? = null

    private val _modelSyncStatus = MutableStateFlow(ModelSyncStatus.IDLE)
    val modelSyncStatus: StateFlow<ModelSyncStatus> = _modelSyncStatus.asStateFlow()
    private var modelSyncJob: Job? = null

    private val uploadClient by lazy { UploadClient(getApplication()) }

    val localUploadEnabled = BuildConfig.DEBUG && BuildConfig.LOCAL_UPLOAD
    private val uploadEndpoint: String get() = "${_cloudBaseUrl.value}/ingest"
    private val clipUploadEndpoint: String get() = "${_cloudBaseUrl.value}/ingest/clip"
    private val modelManifestEndpoint: String get() = "${_cloudBaseUrl.value}/models/latest"

    /**
     * Build an anomaly packet from the latest detections + telemetry and POST it,
     * subject to the selective-upload policy (Wi-Fi only). Metadata only for now.
     */
    fun triggerUpload(apiKey: String? = _cloudApiKey.value.ifBlank { null }) {
        if (_uploadStatus.value != UploadStatus.IDLE) return
        val endpoint = uploadEndpoint
        runUpload {
            uploadClient.canUpload() && uploadClient.upload(buildCurrentPacket(), endpoint, apiKey)
        }
    }

    /** Upload already PII-redacted keyframes from a recorded clip dir on Wi-Fi. */
    fun triggerClipUpload(clipDir: File, apiKey: String? = _cloudApiKey.value.ifBlank { null }) {
        val endpoint = clipUploadEndpoint
        runUpload { uploadClient.uploadClip(clipDir, buildCurrentPacket(), endpoint, apiKey) }
    }

    private fun runUpload(send: suspend () -> Boolean) {
        if (!localUploadEnabled || _uploadStatus.value == UploadStatus.UPLOADING) return
        uploadJob?.cancel()
        _uploadStatus.value = UploadStatus.UPLOADING
        uploadJob = viewModelScope.launch {
            val ok = try {
                !_isObdSimulated.value && send()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            _uploadStatus.value = if (ok) UploadStatus.SUCCESS else UploadStatus.FAILED
            delay(3_000)
            _uploadStatus.value = UploadStatus.IDLE
        }
    }

    /** Fetch the latest manifest and install any verified model into filesDir/models/. */
    fun syncLatestModel(apiKey: String? = _cloudApiKey.value.ifBlank { null }, onResult: (Boolean) -> Unit = {}) {
        if (!localUploadEnabled || _modelSyncStatus.value == ModelSyncStatus.SYNCING) {
            onResult(false)
            return
        }
        val endpoint = modelManifestEndpoint
        modelSyncJob?.cancel()
        _modelSyncStatus.value = ModelSyncStatus.SYNCING
        modelSyncJob = viewModelScope.launch {
            val ok = try {
                uploadClient.syncModel(endpoint, apiKey)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            _modelSyncStatus.value = if (ok) ModelSyncStatus.UPDATED else ModelSyncStatus.FAILED
            onResult(ok)
            delay(4_000)
            _modelSyncStatus.value = ModelSyncStatus.IDLE
        }
    }

    private fun buildCurrentPacket(): AnomalyPacket {
        val fix = _location.value
        return AnomalyPacket(
            timestampMs = System.currentTimeMillis(),
            deviceModel = Build.MODEL,
            speedKmh    = _speedKmh.value,
            rpm         = _rpm.value,
            coolantC    = _coolantC.value,
            throttlePct = _throttlePct.value,
            latitude    = fix?.latitude,
            longitude   = fix?.longitude,
            accuracyM   = fix?.accuracyM,
            detections  = _detections.value.map {
                DetectionSummary(it.label, it.confidence)
            }
        )
    }
}
