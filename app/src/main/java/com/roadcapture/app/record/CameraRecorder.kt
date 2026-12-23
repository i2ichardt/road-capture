package com.roadcapture.app.record

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.view.Surface
import androidx.core.content.ContextCompat
import com.roadcapture.core.ExposurePlan
import com.roadcapture.core.TIMESTAMP_SOURCE_REALTIME
import com.roadcapture.core.VideoPlan
import com.roadcapture.core.clockOffsetNs
import com.roadcapture.core.medianOffset
import com.roadcapture.core.planExposure
import com.roadcapture.core.toElapsedRealtimeNs
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

data class FrameSample(
    val index: Int,
    val sensorTimestampNs: Long,
    val elapsedRealtimeNs: Long,
    val exposureNs: Long?,
    val iso: Int?,
    val focusDiopters: Float?,
    val focalMm: Float?,
    val rollingShutterNs: Long?,
)

data class CameraStartResult(
    val plan: ExposurePlan,
    val fpsRange: Pair<Int, Int>?,
    val clockOffsetNs: Long,
    val clockOffsetMethod: String,
    val meterStream: Boolean,
    val unavailable: List<String>,
    val fallbacks: List<String>,
    val isoMin: Int?,
    val isoMax: Int?,
)

class CameraRecorder(
    private val context: Context,
    private val onFrame: (FrameSample) -> Unit,
    private val onLuma: (Double) -> Unit,
    private val onFatal: (String) -> Unit,
) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("roadcapture-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val cameraExecutor = Executor { command -> handler.post(command) }

    private var previewCamera: CameraDevice? = null
    private var previewSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null

    private var recordCamera: CameraDevice? = null
    private var recordSession: CameraCaptureSession? = null
    private var meterReader: ImageReader? = null
    private var lockedBuilder: CaptureRequest.Builder? = null
    private var manualExposure = false
    private var timestampSource = CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN
    private var clockOffset = 0L
    private val frameIndex = AtomicInteger(0)

    @Volatile var reportFailures: Boolean = false
    @Volatile var previewError: String? = null
        private set
    @Volatile private var lastExposureNs: Long? = null
    @Volatile private var lastIso: Int? = null
    @Volatile private var meterConverged = false

    suspend fun startPreview(texture: SurfaceTexture) {
        if (recordCamera != null) return
        closePreview()
        val pick = try {
            CameraPicker.pick(manager)
        } catch (e: Exception) {
            previewError = e.message
            return
        }
        val chars = try {
            manager.getCameraCharacteristics(pick.openId)
        } catch (e: Exception) {
            previewError = e.message
            return
        }
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
        val size = sizes.firstOrNull { it.width == 1280 && it.height == 720 }
            ?: sizes.filter { it.width in 640..1920 && it.width >= it.height }.maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.firstOrNull()
        if (size == null) {
            previewError = "No preview size"
            return
        }
        texture.setDefaultBufferSize(size.width, size.height)
        val surface = Surface(texture)
        previewSurface = surface
        val camera = try {
            openCamera(pick.openId, fatalOnError = false)
        } catch (e: Exception) {
            surface.release()
            previewSurface = null
            previewError = e.message
            return
        }
        previewCamera = camera
        try {
            val session = createSession(camera, listOf(surface to pick.physicalId))
            previewSession = session
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            session.setRepeatingRequest(request.build(), null, handler)
            previewError = null
        } catch (e: Exception) {
            Log.w(TAG, "preview failed, retrying without a pinned lens", e)
            try {
                val session = createSession(camera, listOf(surface to null))
                previewSession = session
                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(surface)
                }
                session.setRepeatingRequest(request.build(), null, handler)
                previewError = null
            } catch (second: Exception) {
                closePreview()
                previewError = second.message ?: e.message
            }
        }
    }

    suspend fun closePreview() {
        onCameraThread {
            try {
                previewSession?.close()
            } catch (_: Exception) {
            }
            previewSession = null
            try {
                previewCamera?.close()
            } catch (_: Exception) {
            }
            previewCamera = null
            try {
                previewSurface?.release()
            } catch (_: Exception) {
            }
            previewSurface = null
        }
    }

    suspend fun startRecording(pick: CameraPick, encoderSurface: Surface, video: VideoPlan): CameraStartResult {
        closePreview()
        stopRecording()
        frameIndex.set(0)
        lastExposureNs = null
        lastIso = null
        meterConverged = false
        timestampSource = pick.timestampSource
        clockOffset = sampleClockOffset(pick.timestampSource)
        val unavailable = pick.unavailable.toMutableList()
        val fallbacks = ArrayList<String>()
        val camera = openCamera(pick.openId, fatalOnError = true)
        recordCamera = camera
        val attempts = sessionAttempts(pick, video)
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null
        var lastError: Exception? = null
        for (attempt in attempts) {
            try {
                reader?.close()
            } catch (_: Exception) {
            }
            reader = null
            val surfaces = ArrayList<Pair<Surface, String?>>()
            val pin = if (attempt.pinPhysical) pick.physicalId else null
            surfaces += encoderSurface to pin
            if (attempt.meter) {
                val created = createMeterReader(pick)
                if (created == null) continue
                reader = created
                surfaces += created.surface to pin
            }
            try {
                session = createSession(camera, surfaces)
                break
            } catch (e: Exception) {
                lastError = e
                fallbacks += "session_${if (attempt.meter) "meter" else "video"}_${if (attempt.pinPhysical) "pinned" else "unpinned"}_failed"
                Log.w(TAG, "session attempt failed", e)
                session = null
            }
        }
        if (session == null) {
            try {
                reader?.close()
            } catch (_: Exception) {
            }
            try {
                camera.close()
            } catch (_: Exception) {
            }
            recordCamera = null
            throw lastError ?: IllegalStateException("Could not configure the camera")
        }
        recordSession = session
        meterReader = reader
        val meterRequest = buildRequest(
            camera = camera,
            pick = pick,
            video = video,
            encoderSurface = encoderSurface,
            meterSurface = reader?.surface,
            exposure = null,
            lockAwb = false,
            includeOis = true,
            manual = false,
            unavailable = unavailable,
        )
        try {
            session.setRepeatingRequest(meterRequest, frameCallback, handler)
        } catch (e: Exception) {
            fallbacks += "meter_request_simplified"
            val simple = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(encoderSurface)
                reader?.surface?.let { addTarget(it) }
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            session.setRepeatingRequest(simple.build(), frameCallback, handler)
            Log.w(TAG, "simplified meter request", e)
        }
        val deadline = SystemClock.elapsedRealtime() + 900
        while (SystemClock.elapsedRealtime() < deadline && !meterConverged) {
            delay(40)
        }
        val exposure = planExposure(
            manualSupported = pick.manualSensor,
            meteredExposureNs = lastExposureNs,
            meteredIso = lastIso,
            exposureMinNs = pick.exposureMinNs,
            exposureMaxNs = pick.exposureMaxNs,
            isoMin = pick.isoMin,
            isoMax = pick.isoMax,
        )
        if (!exposure.manual) {
            if (!pick.manualSensor) unavailable += "manual_exposure"
            else unavailable += "manual_exposure_meter"
        }
        val locked = installLockedRequest(
            camera = camera,
            session = session,
            pick = pick,
            video = video,
            encoderSurface = encoderSurface,
            meterSurface = reader?.surface,
            exposure = exposure,
            unavailable = unavailable,
            fallbacks = fallbacks,
        )
        manualExposure = locked
        val range = chooseFpsRange(pick, video.fps)
        return CameraStartResult(
            plan = exposure,
            fpsRange = range,
            clockOffsetNs = clockOffset,
            clockOffsetMethod = if (pick.timestampSource == TIMESTAMP_SOURCE_REALTIME) {
                "timestamp_source_realtime"
            } else {
                "elapsed_realtime_minus_uptime_median"
            },
            meterStream = reader != null,
            unavailable = unavailable.distinct(),
            fallbacks = fallbacks,
            isoMin = pick.isoMin,
            isoMax = pick.isoMax,
        )
    }

    fun setIso(iso: Int) {
        handler.post {
            val builder = lockedBuilder ?: return@post
            val session = recordSession ?: return@post
            if (!manualExposure) return@post
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            try {
                session.setRepeatingRequest(builder.build(), frameCallback, handler)
            } catch (e: Exception) {
                Log.w(TAG, "ISO update failed", e)
            }
        }
    }

    suspend fun stopRecording() {
        onCameraThread {
            try {
                recordSession?.stopRepeating()
            } catch (_: Exception) {
            }
            try {
                recordSession?.close()
            } catch (_: Exception) {
            }
            recordSession = null
            try {
                meterReader?.close()
            } catch (_: Exception) {
            }
            meterReader = null
            try {
                recordCamera?.close()
            } catch (_: Exception) {
            }
            recordCamera = null
            lockedBuilder = null
            manualExposure = false
        }
    }

    private fun installLockedRequest(
        camera: CameraDevice,
        session: CameraCaptureSession,
        pick: CameraPick,
        video: VideoPlan,
        encoderSurface: Surface,
        meterSurface: Surface?,
        exposure: ExposurePlan,
        unavailable: MutableList<String>,
        fallbacks: MutableList<String>,
    ): Boolean {
        val variants = listOf(
            exposure.manual to true,
            false to true,
            false to false,
        ).distinct()
        var last: Exception? = null
        for ((manual, ois) in variants) {
            val useManual = manual && exposure.manual
            try {
                val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                builder.addTarget(encoderSurface)
                if (meterSurface != null) builder.addTarget(meterSurface)
                applyLocks(builder, pick, video, exposure, unavailable, lockAwb = true, includeOis = ois, manual = useManual)
                session.setRepeatingRequest(builder.build(), frameCallback, handler)
                lockedBuilder = builder
                if (!useManual && exposure.manual) fallbacks += "fell_back_to_auto_exposure"
                if (!ois) fallbacks += "ois_key_omitted"
                return useManual
            } catch (e: Exception) {
                last = e
                Log.w(TAG, "locked request failed manual=$manual ois=$ois", e)
            }
        }
        throw IllegalStateException("Camera rejected the recording request", last)
    }

    private fun buildRequest(
        camera: CameraDevice,
        pick: CameraPick,
        video: VideoPlan,
        encoderSurface: Surface,
        meterSurface: Surface?,
        exposure: ExposurePlan?,
        lockAwb: Boolean,
        includeOis: Boolean,
        manual: Boolean,
        unavailable: MutableList<String>,
    ): CaptureRequest {
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        builder.addTarget(encoderSurface)
        if (meterSurface != null) builder.addTarget(meterSurface)
        val plan = exposure ?: ExposurePlan(false, null, null, "metering")
        applyLocks(builder, pick, video, plan, unavailable, lockAwb, includeOis, manual)
        return builder.build()
    }

    private fun applyLocks(
        builder: CaptureRequest.Builder,
        pick: CameraPick,
        video: VideoPlan,
        exposure: ExposurePlan,
        unavailable: MutableList<String>,
        lockAwb: Boolean,
        includeOis: Boolean,
        manual: Boolean,
    ) {
        val chars = manager.getCameraCharacteristics(pick.openId)
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (active != null) builder.set(CaptureRequest.SCALER_CROP_REGION, active)
        val zoom = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        if (zoom != null) builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1.0f)
        if (pick.eisModes != null && pick.eisModes.contains(CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_OFF)) {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            )
        } else {
            unavailable += "video_stabilization_off"
        }
        if (includeOis && pick.oisModes != null && pick.oisModes.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_OFF)) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            )
        } else if (pick.oisModes == null || pick.oisModes.isEmpty()) {
            unavailable += "optical_stabilization_control"
        } else if (includeOis) {
            unavailable += "optical_stabilization_off"
        }
        if (pick.afModes != null && pick.afModes.contains(CaptureRequest.CONTROL_AF_MODE_OFF)) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0.0f)
        } else {
            unavailable += "manual_focus"
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        if (lockAwb) builder.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        if (manual && exposure.exposureNs != null && exposure.iso != null) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure.exposureNs)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, exposure.iso)
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / video.fps.coerceAtLeast(1))
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            val range = chooseFpsRange(pick, video.fps)
            if (range != null) builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(range.first, range.second))
        }
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
    }

    private fun chooseFpsRange(pick: CameraPick, fps: Int): Pair<Int, Int>? {
        val fixed = pick.fpsRanges.firstOrNull { it.first == fps && it.second == fps }
        if (fixed != null) return fixed
        val containing = pick.fpsRanges.filter { it.first <= fps && it.second >= fps }
            .minByOrNull { it.second - it.first }
        if (containing != null) return containing
        return pick.fpsRanges.maxByOrNull { it.second }
    }

    private fun sessionAttempts(pick: CameraPick, video: VideoPlan): List<SessionAttempt> {
        val meterPossible = meterSize(pick, video) != null
        val pin = pick.physicalId != null
        return listOf(
            SessionAttempt(meterPossible, pin),
            SessionAttempt(meterPossible, false),
            SessionAttempt(false, pin),
            SessionAttempt(false, false),
        ).filter { it.meter || !meterPossible || true }
            .filter { !(it.meter && !meterPossible) }
            .filter { !(it.pinPhysical && !pin) }
            .distinct()
    }

    private data class SessionAttempt(val meter: Boolean, val pinPhysical: Boolean)

    private fun meterSize(pick: CameraPick, video: VideoPlan): android.util.Size? {
        val chars = try {
            manager.getCameraCharacteristics(pick.openId)
        } catch (_: Exception) {
            return null
        }
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(android.graphics.ImageFormat.YUV_420_888) ?: return null
        return sizes.firstOrNull { it.width <= 640 && it.height <= 480 && it.width < video.width }
            ?: sizes.filter { it.width * it.height <= 640 * 480 }.minByOrNull { it.width.toLong() * it.height }
    }

    private fun createMeterReader(pick: CameraPick): ImageReader? {
        val size = meterSize(pick, VideoPlan("video/hevc", 3840, 2160, 30, 1)) ?: return null
        val reader = ImageReader.newInstance(size.width, size.height, android.graphics.ImageFormat.YUV_420_888, 2)
        reader.setOnImageAvailableListener({ imageReader ->
            var image: android.media.Image? = null
            try {
                image = imageReader.acquireLatestImage() ?: return@setOnImageAvailableListener
                val plane = image.planes.firstOrNull() ?: return@setOnImageAvailableListener
                val buffer = plane.buffer
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride.coerceAtLeast(1)
                var sum = 0L
                var count = 0
                var y = 0
                while (y < image.height) {
                    val row = y * rowStride
                    var x = 0
                    while (x < image.width) {
                        val index = row + x * pixelStride
                        if (index >= buffer.limit()) break
                        sum += buffer.get(index).toInt() and 0xFF
                        count++
                        x += 8
                    }
                    y += 8
                }
                if (count > 0) onLuma(sum.toDouble() / count.toDouble() / 255.0)
            } catch (_: Exception) {
            } finally {
                try {
                    image?.close()
                } catch (_: Exception) {
                }
            }
        }, handler)
        return reader
    }

    private val frameCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val sensorTs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            if (exposure != null) lastExposureNs = exposure
            if (iso != null) lastIso = iso
            val ae = result.get(CaptureResult.CONTROL_AE_STATE)
            if (ae == null ||
                ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                ae == CaptureResult.CONTROL_AE_STATE_LOCKED
            ) {
                if (exposure != null && iso != null) meterConverged = true
            }
            val elapsed = toElapsedRealtimeNs(sensorTs, timestampSource, clockOffset)
            onFrame(
                FrameSample(
                    index = frameIndex.getAndIncrement(),
                    sensorTimestampNs = sensorTs,
                    elapsedRealtimeNs = elapsed,
                    exposureNs = exposure,
                    iso = iso,
                    focusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                    focalMm = result.get(CaptureResult.LENS_FOCAL_LENGTH),
                    rollingShutterNs = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
                ),
            )
        }
    }

    private fun sampleClockOffset(source: Int): Long {
        if (source == TIMESTAMP_SOURCE_REALTIME) return 0L
        val samples = LongArray(21)
        for (i in samples.indices) {
            samples[i] = clockOffsetNs(source, SystemClock.elapsedRealtimeNanos(), SystemClock.uptimeMillis())
        }
        return medianOffset(samples, source)
    }

    private suspend fun openCamera(id: String, fatalOnError: Boolean): CameraDevice {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Camera permission is not granted")
        }
        return suspendCancellableCoroutine { cont ->
            val callback = object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (fatalOnError) recordCamera = camera else previewCamera = camera
                    if (cont.isActive) cont.resume(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    if (cont.isActive) {
                        camera.close()
                        cont.resumeWithException(IllegalStateException("Camera disconnected"))
                    } else if (reportFailures && camera == recordCamera) {
                        onFatal("Camera disconnected")
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    if (cont.isActive) {
                        camera.close()
                        cont.resumeWithException(IllegalStateException("Camera error $error"))
                    } else if (reportFailures && camera == recordCamera) {
                        onFatal("Camera error $error")
                    }
                }
            }
            try {
                manager.openCamera(id, callback, handler)
            } catch (e: Exception) {
                if (cont.isActive) cont.resumeWithException(e)
            }
        }
    }

    private suspend fun createSession(
        camera: CameraDevice,
        surfaces: List<Pair<Surface, String?>>,
    ): CameraCaptureSession = suspendCancellableCoroutine { cont ->
        try {
            val outputs = surfaces.map { (surface, physical) ->
                OutputConfiguration(surface).apply {
                    if (physical != null) setPhysicalCameraId(physical)
                }
            }
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                cameraExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cont.isActive) cont.resume(session)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (cont.isActive) {
                            cont.resumeWithException(IllegalStateException("Camera session configuration failed"))
                        }
                    }
                },
            )
            camera.createCaptureSession(config)
        } catch (e: Exception) {
            if (cont.isActive) cont.resumeWithException(e)
        }
    }

    private suspend fun onCameraThread(block: () -> Unit) {
        suspendCancellableCoroutine { cont ->
            handler.post {
                try {
                    block()
                    if (cont.isActive) cont.resume(Unit)
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        }
    }

    companion object {
        private const val TAG = "RoadCapture"
    }
}
