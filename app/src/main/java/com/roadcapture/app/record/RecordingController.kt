package com.roadcapture.app.record

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.roadcapture.app.BuildConfig
import com.roadcapture.core.CheckResult
import com.roadcapture.core.CsvSink
import com.roadcapture.core.HEVC
import com.roadcapture.core.STOP_FREE_BYTES
import com.roadcapture.core.VideoPlan
import com.roadcapture.core.blockFreeBytes
import com.roadcapture.core.buildVideoPlans
import com.roadcapture.core.checkSession
import com.roadcapture.core.driveFolderName
import com.roadcapture.core.formatBytes
import com.roadcapture.core.fmtFixed
import com.roadcapture.core.fmtFloat
import com.roadcapture.core.fmtInt
import com.roadcapture.core.fmtLong
import com.roadcapture.core.gpsWarning
import com.roadcapture.core.json
import com.roadcapture.core.shouldAdjustIso
import com.roadcapture.core.adjustIso
import com.roadcapture.core.uniqueName
import com.roadcapture.core.warnFreeBytes
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class HudState(
    val recording: Boolean = false,
    val saving: Boolean = false,
    val elapsedSec: Long = 0,
    val gpsAccuracyM: Double? = null,
    val speedMps: Double? = null,
    val hasFix: Boolean = false,
    val freeBytes: Long = 0,
    val batteryPct: Int = -1,
    val tempC: Float? = null,
    val thermal: String = "",
    val markCount: Int = 0,
    val sessionName: String? = null,
    val error: String? = null,
    val info: String? = null,
    val locationEnabled: Boolean = true,
    val modeLabel: String = "",
)

class RecordingController(private val app: Context) {
    interface Host {
        fun updateStatus(text: String)
        fun onRecordingEnded()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cameraGate = Mutex()
    private val camera = CameraRecorder(app, ::onFrame, ::onLuma, ::onCameraFatal)
    private val sensors = SensorRecorder(app)
    private val location = LocationRecorder(app)

    private val _hud = MutableStateFlow(HudState())
    val hud: StateFlow<HudState> = _hud
    val prompts = MutableStateFlow<List<String>>(emptyList())

    @Volatile var host: Host? = null
    @Volatile private var previewTexture: SurfaceTexture? = null
    @Volatile private var uiVisible = false
    @Volatile private var previewAllowed = true
    @Volatile private var live = false

    private val stopRequested = AtomicBoolean(false)
    private val ended = AtomicBoolean(false)
    private var stopReason = "user"

    private var sessionDir: File? = null
    private var framesSink: CsvSink? = null
    private var markerSink: CsvSink? = null
    private val sinks = ArrayList<CsvSink>()
    private var activeEncoder: VideoEncoder? = null
    private var activeFps = 30
    private var videoPlan: VideoPlan? = null
    private var cameraResult: CameraStartResult? = null
    private var baseMetadata: Map<String, Any?> = emptyMap()
    private var startedAtElapsed = 0L
    private var startedAtNs = 0L
    private var manualIso = false
    private var currentIso = 0
    private var isoMin = 0
    private var isoMax = 0
    private var lastIsoMs = 0L
    private var lastStatusBucket = -1L

    init {
        val power = app.getSystemService(PowerManager::class.java)
        power.addThermalStatusListener { status ->
            if (status >= PowerManager.THERMAL_STATUS_CRITICAL && live) requestStop("thermal")
        }
        scope.launch {
            while (isActive) {
                try {
                    refreshHud()
                } catch (e: Exception) {
                    Log.w(TAG, "hud", e)
                }
                delay(500)
            }
        }
    }

    fun hasRequiredPermissions(): Boolean {
        return granted(Manifest.permission.CAMERA) && granted(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun onPermissionsReady() {
        if (uiVisible) location.ensureStarted()
    }

    fun setUiVisible(visible: Boolean) {
        uiVisible = visible
        if (visible && hasRequiredPermissions()) location.ensureStarted()
        if (!visible && !live) location.stopAll()
        if (visible) restartPreview()
    }

    fun setPreviewTexture(texture: SurfaceTexture) {
        previewTexture = texture
        restartPreview()
    }

    fun clearPreviewTexture(texture: SurfaceTexture) {
        if (previewTexture === texture) previewTexture = null
        scope.launch {
            cameraGate.withLock {
                if (!live) camera.closePreview()
            }
        }
    }

    fun dismissWarnings() {
        prompts.value = emptyList()
    }

    fun startFromUser(ignoreWarnings: Boolean) {
        if (live || _hud.value.saving) return
        if (!hasRequiredPermissions()) {
            updateHud { it.copy(error = "Camera and precise location are required.") }
            return
        }
        val stats = readPhoneStats(app)
        val fix = location.latest()
        if (stats.freeBytes < blockFreeBytes(ASSUMED_BITRATE)) {
            updateHud {
                it.copy(error = "Only ${formatBytes(stats.freeBytes)} free. Free space before a 4K drive.")
            }
            return
        }
        val warnings = ArrayList<String>()
        gpsWarning(fix.hasFix, fix.accuracyM, stats.locationEnabled)?.let { warnings += it }
        if (stats.freeBytes < warnFreeBytes(ASSUMED_BITRATE)) {
            warnings += "Storage is getting low (${formatBytes(stats.freeBytes)} free)."
        }
        val temp = stats.tempC
        if (temp != null && temp >= 42f) warnings += "The phone is already warm (${temp} °C)."
        if (!ignoreWarnings && warnings.isNotEmpty()) {
            prompts.value = warnings
            return
        }
        prompts.value = emptyList()
        updateHud { it.copy(error = null, info = null) }
        stopRequested.set(false)
        val intent = Intent(app, RecordingService::class.java).setAction(RecordingService.ACTION_START)
        ContextCompat.startForegroundService(app, intent)
    }

    fun onForegroundStarted() {
        scope.launch {
            cameraGate.withLock {
                if (stopRequested.getAndSet(false)) {
                    if (live || sessionDir != null) teardownLocked(stopReason.ifBlank { "user" }, null)
                    else host?.onRecordingEnded()
                    return@withLock
                }
                try {
                    startLocked()
                } catch (t: Throwable) {
                    Log.e(TAG, "start failed", t)
                    val message = t.message ?: "Could not start recording"
                    if (!ended.get()) teardownLocked("error", message)
                    updateHud { it.copy(recording = false, saving = false, error = message) }
                }
            }
        }
    }

    fun requestStop(reason: String) {
        stopReason = reason
        stopRequested.set(true)
        scope.launch {
            cameraGate.withLock {
                if ((live || sessionDir != null) && !ended.get()) teardownLocked(reason, null)
            }
        }
    }

    fun mark() {
        val sink = markerSink ?: return
        val fix = location.latest()
        sink.row(
            listOf(
                fmtLong(SystemClock.elapsedRealtimeNanos()),
                fmtLong(if (fix.hasFix) fix.timeMs else System.currentTimeMillis()),
                fmtFixed(fix.latitude, 8),
                fmtFixed(fix.longitude, 8),
                fmtFixed(fix.altitudeM, 3),
                fmtFixed(fix.accuracyM, 3),
            ),
        )
        updateHud { it.copy(markCount = it.markCount + 1) }
    }

    fun activeSessionName(): String? = if (live) sessionDir?.name else null

    private fun restartPreview() {
        val texture = previewTexture ?: return
        if (!uiVisible || !previewAllowed || live || !hasRequiredPermissions()) return
        scope.launch {
            cameraGate.withLock {
                if (!live && previewAllowed && previewTexture === texture) {
                    try {
                        camera.startPreview(texture)
                        val err = camera.previewError
                        if (err != null) {
                            updateHud { it.copy(info = "Preview unavailable. Recording can still start.") }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "preview", e)
                    }
                }
            }
        }
    }

    private suspend fun startLocked() {
        if (!hasRequiredPermissions()) throw IllegalStateException("Camera and precise location are required")
        val stats = readPhoneStats(app)
        if (stats.freeBytes < blockFreeBytes(ASSUMED_BITRATE)) {
            throw IllegalStateException("Not enough free storage (${formatBytes(stats.freeBytes)}).")
        }
        previewAllowed = false
        ended.set(false)
        camera.reportFailures = false
        updateHud { it.copy(recording = true, saving = false, error = null, info = null, markCount = 0, elapsedSec = 0, modeLabel = "Starting") }
        val root = DriveRepository.root(app)
        val existing = root.list()?.toSet() ?: emptySet()
        val name = uniqueName(driveFolderName(System.currentTimeMillis(), ZoneId.systemDefault()), existing)
        val dir = File(root, name)
        if (!dir.mkdirs() && !dir.isDirectory) throw IllegalStateException("Could not create the drive folder")
        sessionDir = dir
        val frames = openSink(File(dir, "frames.csv"), FRAME_HEADER)
        val gps = openSink(File(dir, "gps.csv"), GPS_HEADER)
        val imu = openSink(File(dir, "imu.csv"), IMU_HEADER)
        val baro = openSink(File(dir, "baro.csv"), BARO_HEADER)
        val mag = openSink(File(dir, "mag.csv"), MAG_HEADER)
        val gnss = openSink(File(dir, "gnss_raw.csv"), GNSS_HEADER)
        val markers = openSink(File(dir, "markers.csv"), MARKER_HEADER)
        framesSink = frames
        markerSink = markers
        location.ensureStarted()
        location.setGpsSink(gps)

        val manager = app.getSystemService(android.hardware.camera2.CameraManager::class.java)
        val pick = CameraPicker.pick(manager)
        val plans = buildVideoPlans(pick.modes) { mime, w, h, fps ->
            EncoderSupport.bitrateRange(mime, w, h, fps)
        }
        if (plans.isEmpty()) throw IllegalStateException("This phone cannot encode a supported video mode")

        var chosen: VideoEncoder? = null
        var result: CameraStartResult? = null
        var last: Exception? = null
        for (plan in plans) {
            if (stopRequested.get()) break
            val encoder = VideoEncoder(dir) { requestStop("encoder") }
            try {
                encoder.start(plan)
                val started = camera.startRecording(pick, encoder.surface, plan)
                chosen = encoder
                result = started
                activeEncoder = encoder
                activeFps = plan.fps
                videoPlan = plan
                cameraResult = started
                break
            } catch (e: Exception) {
                last = e
                Log.w(TAG, "mode ${plan.width}x${plan.height} ${plan.mime} failed", e)
                camera.reportFailures = false
                try {
                    camera.stopRecording()
                } catch (_: Exception) {
                }
                try {
                    encoder.abort()
                } catch (_: Exception) {
                }
            }
        }
        val ready = result ?: throw (last ?: IllegalStateException("Could not start the camera"))
        val encoder = chosen ?: throw IllegalStateException("Encoder was not started")
        activeEncoder = encoder
        sensors.start(imu, baro, mag)
        location.startGnss(gnss)
        manualIso = ready.plan.manual && ready.isoMin != null && ready.isoMax != null
        currentIso = ready.plan.iso ?: 0
        isoMin = ready.isoMin ?: 0
        isoMax = ready.isoMax ?: 0
        startedAtElapsed = SystemClock.elapsedRealtime()
        startedAtNs = SystemClock.elapsedRealtimeNanos()
        baseMetadata = buildMetadata(dir, pick, ready, encoder)
        writeMetadata(dir, "recording", "", null)
        camera.reportFailures = true
        live = true
        updateHud { it.copy(modeLabel = modeLabel(encoder.settings ?: plans.first()), sessionName = dir.name) }
        host?.updateStatus("Recording")
        if (stopRequested.get()) teardownLocked(stopReason.ifBlank { "user" }, null)
    }

    private suspend fun teardownLocked(reason: String, errorOverride: String?) {
        if (!ended.compareAndSet(false, true)) return
        live = false
        camera.reportFailures = false
        updateHud { it.copy(saving = true, recording = true) }
        val dir = sessionDir
        var report: CheckResult? = null
        try {
            try {
                camera.stopRecording()
            } catch (e: Exception) {
                Log.w(TAG, "camera stop", e)
            }
            val encoded = try {
                activeEncoder?.stop()
                activeEncoder?.encodedFrames ?: 0
            } catch (e: Exception) {
                Log.w(TAG, "encoder stop", e)
                activeEncoder?.encodedFrames ?: 0
            }
            try {
                sensors.stopAndDrain()
            } catch (e: Exception) {
                Log.w(TAG, "sensors stop", e)
            }
            location.stopRecordingFeeds()
            val duration = if (startedAtNs > 0L) SystemClock.elapsedRealtimeNanos() - startedAtNs else 0L
            closeSinks()
            if (dir != null) {
                report = try {
                    checkSession(dir, activeFps, encoded, reason, duration)
                } catch (e: Exception) {
                    Log.e(TAG, "check", e)
                    null
                }
                if (report != null) writeAtomic(File(dir, "report.json"), json(report.toMap()))
                if (baseMetadata.isEmpty()) {
                    baseMetadata = linkedMapOf("error" to (errorOverride ?: reason))
                }
                val status = if (errorOverride != null || reason == "error") "failed" else "complete"
                writeMetadata(dir, status, reason, report)
            }
        } catch (e: Exception) {
            Log.e(TAG, "teardown", e)
            closeSinks()
        } finally {
            activeEncoder = null
            manualIso = false
            previewAllowed = true
            val message = when {
                errorOverride != null -> errorOverride
                reason == "thermal" -> "Stopped because the phone was too hot. The drive was saved."
                reason == "storage" -> "Stopped because storage was nearly full. The drive was saved."
                reason == "user" -> null
                reason == "service_destroyed" -> "Recording stopped because the app was closed. The partial drive was saved."
                else -> "Stopped ($reason). The partial drive was saved."
            }
            updateHud {
                it.copy(
                    recording = false,
                    saving = false,
                    sessionName = dir?.name,
                    error = message,
                    info = if (message == null && dir != null) "Saved ${dir.name}. Open Drives for the check." else null,
                    modeLabel = "",
                )
            }
            sessionDir = null
            host?.onRecordingEnded()
            val texture = previewTexture
            if (uiVisible && texture != null) {
                try {
                    camera.startPreview(texture)
                } catch (e: Exception) {
                    Log.w(TAG, "preview after stop", e)
                }
            }
        }
    }

    private fun onFrame(sample: FrameSample) {
        framesSink?.row(
            listOf(
                fmtInt(sample.index),
                fmtLong(sample.sensorTimestampNs),
                fmtLong(sample.elapsedRealtimeNs),
                fmtLong(sample.exposureNs),
                fmtInt(sample.iso),
                fmtFloat(sample.focusDiopters),
                fmtFloat(sample.focalMm),
                fmtLong(sample.rollingShutterNs),
            ),
        )
    }

    private fun onLuma(luma: Double) {
        if (!manualIso || !live) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastIsoMs < 1_000L) return
        if (!shouldAdjustIso(luma)) return
        val next = adjustIso(currentIso, luma, isoMin, isoMax)
        if (next == currentIso) return
        currentIso = next
        lastIsoMs = now
        camera.setIso(next)
    }

    private fun onCameraFatal(message: String) {
        Log.e(TAG, message)
        requestStop(message)
    }

    private fun refreshHud() {
        val stats = readPhoneStats(app)
        val fix = location.latest()
        val recording = live
        val elapsed = if (recording && startedAtElapsed > 0L) {
            (SystemClock.elapsedRealtime() - startedAtElapsed) / 1000L
        } else {
            _hud.value.elapsedSec
        }
        updateHud {
            it.copy(
                freeBytes = stats.freeBytes,
                batteryPct = stats.batteryPct,
                tempC = stats.tempC,
                thermal = stats.thermalName,
                locationEnabled = stats.locationEnabled,
                gpsAccuracyM = if (fix.hasFix) fix.accuracyM else null,
                speedMps = if (fix.hasFix) fix.speedMps else null,
                hasFix = fix.hasFix,
                elapsedSec = if (it.recording && startedAtElapsed > 0L) elapsed else it.elapsedSec,
            )
        }
        if (recording && tooHot(stats)) requestStop("thermal")
        if (recording && stats.freeBytes in 0 until STOP_FREE_BYTES) requestStop("storage")
        if (recording && elapsed / 10 != lastStatusBucket) {
            lastStatusBucket = elapsed / 10
            host?.updateStatus(statusText(elapsed, fix.accuracyM, fix.speedMps))
        }
    }

    private fun buildMetadata(
        dir: File,
        pick: CameraPick,
        ready: CameraStartResult,
        encoder: VideoEncoder,
    ): Map<String, Any?> {
        val plan = encoder.settings
        val unavailable = LinkedHashSet<String>()
        unavailable += pick.unavailable
        unavailable += ready.unavailable
        unavailable += sensors.unavailable
        unavailable += location.unavailable
        if (!ready.plan.manual) unavailable += "manual_exposure"
        val device = linkedMapOf<String, Any?>(
            "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL,
            "device" to Build.DEVICE,
            "product" to Build.PRODUCT,
            "hardware" to Build.HARDWARE,
            "socModel" to if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null,
            "androidRelease" to Build.VERSION.RELEASE,
            "sdkInt" to Build.VERSION.SDK_INT,
        )
        return linkedMapOf(
            "app" to "Road Capture",
            "versionName" to BuildConfig.VERSION_NAME,
            "versionCode" to BuildConfig.VERSION_CODE,
            "status" to "recording",
            "folder" to dir.name,
            "startTimeUtc" to Instant.now().toString(),
            "timeZone" to ZoneId.systemDefault().id,
            "startElapsedRealtimeNs" to startedAtNs,
            "device" to device,
            "video" to linkedMapOf(
                "codec" to if (plan?.mime == HEVC) "HEVC" else plan?.mime,
                "mime" to plan?.mime,
                "width" to plan?.width,
                "height" to plan?.height,
                "fps" to plan?.fps,
                "bitrate" to plan?.bitrate,
                "iFrameIntervalSec" to 1,
                "container" to "mp4",
                "segments" to "5 minutes on keyframes",
                "pixelRotation" to "sensor-native, no container rotation",
                "segmentsWritten" to encoder.segmentNames,
            ),
            "exposure" to linkedMapOf(
                "mode" to if (ready.plan.manual) "manual" else "auto",
                "note" to ready.plan.note,
                "targetShutterNs" to if (ready.plan.manual) ready.plan.exposureNs else null,
                "initialIso" to ready.plan.iso,
                "isoAdjust" to if (ready.meterStream && ready.plan.manual) "luma_feedback" else "held",
                "meterStream" to ready.meterStream,
                "aeFpsRange" to ready.fpsRange?.let { listOf(it.first, it.second) },
            ),
            "locks" to linkedMapOf(
                "focusDiopters" to 0,
                "awb" to "locked_after_meter",
                "zoomRatio" to 1.0,
                "electronicStabilization" to "off",
                "opticalStabilization" to "off_if_supported",
                "lensSwitching" to "pinned_to_one_physical_camera",
            ),
            "clock" to linkedMapOf(
                "timestampSource" to CameraPicker.timestampSourceName(pick.timestampSource),
                "clockOffsetNs" to ready.clockOffsetNs,
                "clockOffsetMethod" to ready.clockOffsetMethod,
                "frameTimestamps" to "sensor_timestamp_ns is raw; elapsed_realtime_ns applies clockOffsetNs when the source is not REALTIME",
            ),
            "camera" to pick.metadata,
            "sensors" to sensors.descriptions.toList(),
            "location" to linkedMapOf(
                "provider" to (location.providerName ?: "unavailable"),
                "gnssRaw" to ("gnss_raw" !in location.unavailable),
            ),
            "fallbacks" to ready.fallbacks,
            "unavailable" to unavailable.toList(),
            "internet" to false,
        )
    }

    private fun writeMetadata(dir: File, status: String, reason: String, report: CheckResult?) {
        val merged = LinkedHashMap<String, Any?>()
        merged.putAll(baseMetadata)
        merged["status"] = status
        merged["stopReason"] = reason
        if (status != "recording") merged["endTimeUtc"] = Instant.now().toString()
        val plan = videoPlan
        if (plan != null) {
            val video = LinkedHashMap<String, Any?>()
            @Suppress("UNCHECKED_CAST")
            (baseMetadata["video"] as? Map<String, Any?>)?.let { video.putAll(it) }
            video["segmentsWritten"] = activeEncoder?.segmentNames ?: video["segmentsWritten"]
            merged["video"] = video
        }
        if (report != null) {
            merged["frameCount"] = report.frameCount
            merged["droppedFrames"] = report.droppedFrames
            merged["encodedFrames"] = report.encodedFrames
            merged["gpsPoints"] = report.gpsPoints
            merged["imuSamples"] = report.imuSamples
            merged["imuRateHz"] = report.imuRateHz
            merged["warnings"] = report.warnings
        }
        writeAtomic(File(dir, "metadata.json"), json(merged))
    }

    private fun openSink(file: File, header: String): CsvSink {
        val sink = CsvSink(file, header)
        sinks += sink
        return sink
    }

    private fun closeSinks() {
        framesSink = null
        markerSink = null
        location.setGpsSink(null)
        sinks.forEach { sink ->
            try {
                sink.close()
            } catch (_: Exception) {
            }
        }
        sinks.clear()
    }

    private fun updateHud(block: (HudState) -> HudState) {
        _hud.update(block)
    }

    private fun granted(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun modeLabel(plan: VideoPlan): String {
        val codec = if (plan.mime == HEVC) "HEVC" else "AVC"
        return "${plan.width}x${plan.height} $codec ${plan.bitrate / 1_000_000} Mb/s"
    }

    private fun statusText(elapsedSec: Long, accuracy: Double?, speed: Double?): String {
        val gps = if (accuracy == null) "no GPS" else String.format(java.util.Locale.US, "%.1fm", accuracy)
        val spd = if (speed == null) "—" else String.format(java.util.Locale.US, "%.0f km/h", speed * 3.6)
        return "${formatElapsed(elapsedSec)}  $spd  $gps"
    }

    companion object {
        private const val TAG = "RoadCapture"
        private const val ASSUMED_BITRATE = 90_000_000
        const val FRAME_HEADER =
            "frame_index,sensor_timestamp_ns,elapsed_realtime_ns,exposure_time_ns,iso,focus_distance_diopters,focal_length_mm,rolling_shutter_skew_ns"
        const val GPS_HEADER =
            "elapsed_realtime_ns,utc_time_ms,latitude_deg,longitude_deg,altitude_m,speed_mps,bearing_deg,accuracy_m,vertical_accuracy_m,speed_accuracy_mps,bearing_accuracy_deg,provider"
        const val IMU_HEADER = "elapsed_realtime_ns,sensor,x,y,z,w,bias_x,bias_y,bias_z"
        const val BARO_HEADER = "elapsed_realtime_ns,pressure_hpa"
        const val MAG_HEADER = "elapsed_realtime_ns,x_ut,y_ut,z_ut"
        const val GNSS_HEADER =
            "elapsed_realtime_ns,clock_time_ns,clock_full_bias_ns,clock_bias_ns,svid,constellation,state,cn0_dbhz,pseudorange_rate_mps,received_sv_time_ns,received_sv_time_uncertainty_ns,accumulated_delta_range_m,accumulated_delta_range_uncertainty_m,carrier_frequency_hz,multipath_indicator"
        const val MARKER_HEADER = "elapsed_realtime_ns,utc_time_ms,latitude_deg,longitude_deg,altitude_m,accuracy_m"

        fun formatElapsed(seconds: Long): String {
            val s = seconds.coerceAtLeast(0L)
            return "%02d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
        }
    }
}
