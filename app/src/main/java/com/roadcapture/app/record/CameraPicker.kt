package com.roadcapture.app.record

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaRecorder
import com.roadcapture.core.CameraCandidate
import com.roadcapture.core.CameraMode
import com.roadcapture.core.OpenPlan
import com.roadcapture.core.floats
import com.roadcapture.core.openPlan
import com.roadcapture.core.orderModes
import com.roadcapture.core.selectCamera

data class CameraPick(
    val openId: String,
    val physicalId: String?,
    val sensorId: String,
    val modes: List<CameraMode>,
    val metadata: Map<String, Any?>,
    val unavailable: List<String>,
    val manualSensor: Boolean,
    val exposureMinNs: Long?,
    val exposureMaxNs: Long?,
    val isoMin: Int?,
    val isoMax: Int?,
    val timestampSource: Int,
    val oisModes: IntArray?,
    val eisModes: IntArray?,
    val afModes: IntArray?,
    val fpsRanges: List<Pair<Int, Int>>,
)

object CameraPicker {
    fun pick(manager: CameraManager): CameraPick {
        val openable = manager.cameraIdList.toSet()
        val candidates = ArrayList<CameraCandidate>()
        val modesById = HashMap<String, List<CameraMode>>()
        for (id in manager.cameraIdList) {
            val chars = try {
                manager.getCameraCharacteristics(id)
            } catch (_: Exception) {
                continue
            }
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val logical = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            if (logical) {
                val physical = chars.physicalCameraIds
                for (pid in physical) {
                    val pchars = try {
                        manager.getCameraCharacteristics(pid)
                    } catch (_: Exception) {
                        continue
                    }
                    modesById[pid] = modesOf(pchars)
                    candidates += candidate(pid, id, pid in openable, pchars, modesById[pid].orEmpty())
                }
            } else {
                modesById[id] = modesOf(chars)
                candidates += candidate(id, null, true, chars, modesById[id].orEmpty())
            }
        }
        val selected = selectCamera(candidates)
            ?: throw IllegalStateException("No rear color camera is available")
        val plan: OpenPlan = openPlan(selected)
        val openChars = manager.getCameraCharacteristics(plan.openId)
        val sensorChars = try {
            manager.getCameraCharacteristics(selected.id)
        } catch (_: Exception) {
            openChars
        }
        val openModes = modesOf(openChars)
        val sensorModes = modesById[selected.id].orEmpty().ifEmpty { modesOf(sensorChars) }
        val modes = if (plan.physicalId == null) {
            openModes
        } else {
            val keys = sensorModes.map { Triple(it.width, it.height, it.fps) }.toSet()
            openModes.filter { Triple(it.width, it.height, it.fps) in keys }.ifEmpty { openModes }
        }.let { orderModes(it) }
        if (modes.isEmpty()) throw IllegalStateException("The rear camera has no usable video size")
        val (meta, unavailable) = describe(sensorChars, plan)
        val exposure = sensorChars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val iso = sensorChars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val caps = sensorChars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val ranges = sensorChars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { it.lower to it.upper }
            ?: emptyList()
        return CameraPick(
            openId = plan.openId,
            physicalId = plan.physicalId,
            sensorId = selected.id,
            modes = modes,
            metadata = meta,
            unavailable = unavailable,
            manualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR),
            exposureMinNs = exposure?.lower,
            exposureMaxNs = exposure?.upper,
            isoMin = iso?.lower,
            isoMax = iso?.upper,
            timestampSource = sensorChars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
                ?: CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN,
            oisModes = sensorChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION),
            eisModes = sensorChars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
            afModes = sensorChars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES),
            fpsRanges = ranges,
        )
    }

    private fun candidate(
        id: String,
        parentId: String?,
        directlyOpenable: Boolean,
        chars: CameraCharacteristics,
        modes: List<CameraMode>,
    ): CameraCandidate {
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val facing = chars.get(CameraCharacteristics.LENS_FACING)
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 50f
        val pixels = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val area = if (pixels == null) 0L else pixels.width.toLong() * pixels.height
        val monochrome = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME)
        val depth = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT)
        val compatible = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)
        return CameraCandidate(
            id = id,
            parentId = parentId,
            directlyOpenable = directlyOpenable,
            facingBack = facing == CameraCharacteristics.LENS_FACING_BACK,
            monochrome = monochrome,
            depthOnly = depth && !compatible,
            focalLengthMm = focal,
            pixelArea = area,
            supports4k30 = modes.any { it.width == 3840 && it.height == 2160 && it.fps == 30 },
        )
    }

    private fun modesOf(chars: CameraCharacteristics): List<CameraMode> {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val found = LinkedHashMap<String, CameraMode>()
        fun add(sizes: Array<android.util.Size>?, durationOf: (android.util.Size) -> Long) {
            if (sizes == null) return
            for (size in sizes) {
                val minDuration = try {
                    durationOf(size)
                } catch (_: Exception) {
                    0L
                }
                val fps = fpsFor(minDuration)
                if (fps <= 0) continue
                val key = "${size.width}x${size.height}@$fps"
                val mode = CameraMode(size.width, size.height, fps)
                val prev = found[key]
                if (prev == null || mode.fps > prev.fps) found[key] = mode
                if (fps != 30 && supports(minDuration, 30)) {
                    found["${size.width}x${size.height}@30"] = CameraMode(size.width, size.height, 30)
                }
            }
        }
        // Class<*> does not match StreamConfigurationMap.getOutputSizes(Class<T>)
        // (Kotlin binds the int overload instead). High-res sizes are image formats only.
        add(map.getOutputSizes(MediaRecorder::class.java)) { size ->
            map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
        }
        add(map.getOutputSizes(SurfaceTexture::class.java)) { size ->
            map.getOutputMinFrameDuration(SurfaceTexture::class.java, size)
        }
        return found.values.toList()
    }

    private fun supports(minDurationNs: Long, fps: Int): Boolean {
        if (minDurationNs <= 0L) return true
        return minDurationNs <= 1_000_000_000L / fps
    }

    private fun fpsFor(minDurationNs: Long): Int {
        if (minDurationNs <= 0L) return 30
        val maxFps = (1_000_000_000L / minDurationNs).toInt()
        return when {
            maxFps >= 30 -> 30
            maxFps >= 24 -> 24
            maxFps >= 15 -> 15
            maxFps > 0 -> maxFps
            else -> 0
        }
    }

    private fun describe(chars: CameraCharacteristics, plan: OpenPlan): Pair<Map<String, Any?>, List<String>> {
        val unavailable = ArrayList<String>()
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val capNames = caps.map { capabilityName(it) }
        val intrinsics = chars.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
        val distortion = chars.get(CameraCharacteristics.LENS_DISTORTION)
        val poseR = chars.get(CameraCharacteristics.LENS_POSE_ROTATION)
        val poseT = chars.get(CameraCharacteristics.LENS_POSE_TRANSLATION)
        if (intrinsics == null) unavailable += "lens_intrinsics"
        if (distortion == null) unavailable += "lens_distortion"
        if (poseR == null || poseT == null) unavailable += "lens_pose"
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val pre = chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
        val pixels = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val physical = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val level = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        val focusCal = chars.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)
        val meta = linkedMapOf<String, Any?>(
            "openCameraId" to plan.openId,
            "physicalCameraId" to plan.physicalId,
            "lensFacing" to "back",
            "sensorOrientationDegrees" to chars.get(CameraCharacteristics.SENSOR_ORIENTATION),
            "focalLengthsMm" to chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.map { it.toString().toDouble() },
            "pixelArray" to pixels?.let { listOf(it.width, it.height) },
            "activeArray" to active?.let { listOf(it.left, it.top, it.right, it.bottom) },
            "preCorrectionActiveArray" to pre?.let { listOf(it.left, it.top, it.right, it.bottom) },
            "physicalSizeMm" to physical?.let { listOf(it.width.toString().toDouble(), it.height.toString().toDouble()) },
            "hardwareLevel" to hardwareLevelName(level),
            "capabilities" to capNames,
            "focusDistanceCalibration" to focusCalibrationName(focusCal),
            "minimumFocusDistanceDiopters" to chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)?.toString()?.toDouble(),
            "hyperfocalDistanceDiopters" to chars.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE)?.toString()?.toDouble(),
            "intrinsicCalibration" to floats(intrinsics),
            "intrinsicCalibrationOrder" to listOf("fx", "fy", "cx", "cy", "s"),
            "lensDistortion" to floats(distortion),
            "lensDistortionModel" to "android.lens.distortion",
            "lensPoseRotation" to floats(poseR),
            "lensPoseTranslationM" to floats(poseT),
            "lensPoseReference" to chars.get(CameraCharacteristics.LENS_POSE_REFERENCE),
            "timestampSource" to timestampSourceName(chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)),
            "opticalStabilizationModes" to (chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList() ?: emptyList()),
            "videoStabilizationModes" to (chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toList() ?: emptyList()),
            "exposureTimeRangeNs" to chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { listOf(it.lower, it.upper) },
            "isoRange" to chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { listOf(it.lower, it.upper) },
            "maxAnalogSensitivity" to chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY),
            "aeFpsRanges" to chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.map { listOf(it.lower, it.upper) },
            "zoomRatioRange" to chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { listOf(it.lower.toString().toDouble(), it.upper.toString().toDouble()) },
        )
        return meta to unavailable
    }

    private fun capabilityName(value: Int): String = when (value) {
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "BACKWARD_COMPATIBLE"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "MANUAL_POST_PROCESSING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "PRIVATE_REPROCESSING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "READ_SENSOR_SETTINGS"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "BURST_CAPTURE"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "YUV_REPROCESSING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "DEPTH_OUTPUT"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "CONSTRAINED_HIGH_SPEED_VIDEO"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> "MOTION_TRACKING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI_CAMERA"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME -> "MONOCHROME"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA -> "SECURE_IMAGE_DATA"
        else -> "CAPABILITY_$value"
    }

    private fun hardwareLevelName(level: Int?): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "UNKNOWN"
    }

    private fun focusCalibrationName(value: Int?): String = when (value) {
        CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED -> "UNCALIBRATED"
        CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "APPROXIMATE"
        CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "CALIBRATED"
        else -> "UNKNOWN"
    }

    fun timestampSourceName(value: Int?): String = when (value) {
        CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME"
        CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"
        else -> "UNKNOWN"
    }
}
