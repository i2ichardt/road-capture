package com.roadcapture.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Camera clock source value matching CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME. */
const val TIMESTAMP_SOURCE_REALTIME = 1

const val TARGET_SHUTTER_NS = 1_000_000L // 1/1000 s
const val SEGMENT_US = 5L * 60L * 1_000_000L
const val STOP_FREE_BYTES = 500L * 1024L * 1024L
const val GPS_WARN_ACCURACY_M = 5.0
const val HEVC = "video/hevc"
const val AVC = "video/avc"

data class ExposurePlan(
    val manual: Boolean,
    val exposureNs: Long?,
    val iso: Int?,
    val note: String,
)

/**
 * Prefer a shutter at least as fast as 1/1000 s. ISO absorbs the difference from the meter.
 * If manual control is missing, the caller stays on auto exposure and records that in metadata.
 */
fun planExposure(
    manualSupported: Boolean,
    meteredExposureNs: Long?,
    meteredIso: Int?,
    exposureMinNs: Long?,
    exposureMaxNs: Long?,
    isoMin: Int?,
    isoMax: Int?,
    targetShutterNs: Long = TARGET_SHUTTER_NS,
): ExposurePlan {
    if (!manualSupported ||
        meteredExposureNs == null || meteredIso == null ||
        exposureMinNs == null || exposureMaxNs == null ||
        isoMin == null || isoMax == null ||
        meteredExposureNs <= 0L || meteredIso <= 0
    ) {
        return ExposurePlan(false, null, null, "auto_exposure")
    }
    val minExp = minOf(exposureMinNs, exposureMaxNs)
    val maxExp = maxOf(exposureMinNs, exposureMaxNs)
    val desired = minOf(meteredExposureNs, targetShutterNs)
    val exposure = desired.coerceIn(minExp, maxExp)
    val rawIso = meteredIso.toLong() * meteredExposureNs / exposure
    val iso = rawIso.toInt().coerceIn(minOf(isoMin, isoMax), maxOf(isoMin, isoMax))
    val note = if (exposure < meteredExposureNs) {
        "manual_fast_shutter_iso_from_meter"
    } else {
        "manual_metered_already_fast"
    }
    return ExposurePlan(true, exposure, iso, note)
}

/** Nudge ISO toward a mid-grey luma. Exposure time is not changed. */
fun adjustIso(currentIso: Int, meanLuma: Double, isoMin: Int, isoMax: Int): Int {
    if (meanLuma <= 0.0) return currentIso
    val target = 0.40
    val ratio = (target / meanLuma.coerceIn(0.02, 1.0)).coerceIn(0.5, 2.0)
    val damped = 1.0 + (ratio - 1.0) * 0.4
    return (currentIso * damped).toInt().coerceIn(minOf(isoMin, isoMax), maxOf(isoMin, isoMax))
}

fun shouldAdjustIso(meanLuma: Double): Boolean {
    if (meanLuma <= 0.0) return false
    return meanLuma < 0.28 || meanLuma > 0.55
}

data class GapStats(val gapCount: Int, val droppedEstimate: Int, val maxGapNs: Long)

fun frameGaps(timestampsNs: LongArray, expectedFrameNs: Long): GapStats {
    if (timestampsNs.size < 2 || expectedFrameNs <= 0L) return GapStats(0, 0, 0L)
    var gaps = 0
    var dropped = 0
    var maxGap = 0L
    val threshold = (expectedFrameNs * 3L) / 2L
    for (i in 1 until timestampsNs.size) {
        val delta = timestampsNs[i] - timestampsNs[i - 1]
        if (delta > maxGap) maxGap = delta
        if (delta > threshold) {
            gaps++
            val missing = ((delta.toDouble() / expectedFrameNs) - 1.0).toInt()
            dropped += missing.coerceAtLeast(1)
        }
    }
    return GapStats(gaps, dropped, maxGap)
}

/** Online gap counter so a long drive does not have to retain every IMU timestamp. */
class GapCounter(private val thresholdNs: Long) {
    var count: Int = 0
        private set
    var samples: Int = 0
        private set
    var firstNs: Long = 0L
        private set
    var lastNs: Long = 0L
        private set
    var maxGapNs: Long = 0L
        private set

    fun add(timestampNs: Long) {
        if (samples > 0) {
            val delta = timestampNs - lastNs
            if (delta > maxGapNs) maxGapNs = delta
            if (delta > thresholdNs) count++
        } else {
            firstNs = timestampNs
        }
        lastNs = timestampNs
        samples++
    }

    fun rateHz(): Double {
        if (samples < 2) return 0.0
        val span = lastNs - firstNs
        if (span <= 0L) return 0.0
        return (samples - 1).toDouble() * 1_000_000_000.0 / span.toDouble()
    }
}

fun rateHz(sampleCount: Int, firstNs: Long, lastNs: Long): Double {
    if (sampleCount < 2) return 0.0
    val span = lastNs - firstNs
    if (span <= 0L) return 0.0
    return (sampleCount - 1).toDouble() * 1_000_000_000.0 / span.toDouble()
}

fun clockOffsetNs(timestampSource: Int, elapsedRealtimeNs: Long, uptimeMillis: Long): Long {
    if (timestampSource == TIMESTAMP_SOURCE_REALTIME) return 0L
    return elapsedRealtimeNs - uptimeMillis * 1_000_000L
}

fun toElapsedRealtimeNs(sensorTimestampNs: Long, timestampSource: Int, offsetNs: Long): Long {
    return if (timestampSource == TIMESTAMP_SOURCE_REALTIME) sensorTimestampNs else sensorTimestampNs + offsetNs
}

/** Median of CLOCK_BOOTTIME minus truncated CLOCK_MONOTONIC samples. */
fun medianOffset(samples: LongArray, timestampSource: Int): Long {
    if (timestampSource == TIMESTAMP_SOURCE_REALTIME || samples.isEmpty()) return 0L
    val copy = samples.copyOf()
    copy.sort()
    return copy[copy.size / 2]
}

fun shouldRotateSegment(segmentDurationUs: Long, isKeyFrame: Boolean, framesInSegment: Int): Boolean {
    return isKeyFrame && framesInSegment > 0 && segmentDurationUs >= SEGMENT_US
}

data class CameraCandidate(
    val id: String,
    val parentId: String?,
    val directlyOpenable: Boolean,
    val facingBack: Boolean,
    val monochrome: Boolean,
    val depthOnly: Boolean,
    val focalLengthMm: Float,
    val pixelArea: Long,
    val supports4k30: Boolean,
)

fun selectCamera(candidates: List<CameraCandidate>): CameraCandidate? {
    val usable = candidates.filter { it.facingBack && !it.monochrome && !it.depthOnly }
    if (usable.isEmpty()) return null
    val pool = usable.filter { it.supports4k30 }.ifEmpty { usable }
    return pool.sortedWith(
        compareBy<CameraCandidate> { it.focalLengthMm }
            .thenByDescending { it.pixelArea },
    ).first()
}

data class OpenPlan(val openId: String, val physicalId: String?)

fun openPlan(camera: CameraCandidate): OpenPlan {
    return if (camera.directlyOpenable || camera.parentId == null) {
        OpenPlan(camera.id, null)
    } else {
        OpenPlan(camera.parentId, camera.id)
    }
}

data class CameraMode(val width: Int, val height: Int, val fps: Int)

fun orderModes(modes: List<CameraMode>): List<CameraMode> {
    return modes
        .filter { it.width > 0 && it.height > 0 && it.fps > 0 }
        .distinct()
        .sortedWith(
            compareByDescending<CameraMode> { if (it.width == 3840 && it.height == 2160 && it.fps == 30) 1 else 0 }
                .thenByDescending { if (it.fps == 30) 1 else 0 }
                .thenByDescending { it.width.toLong() * it.height }
                .thenByDescending { it.fps },
        )
}

data class VideoPlan(
    val mime: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
)

fun chooseBitrate(width: Int, height: Int, rangeMin: Int, rangeMax: Int): Int {
    val lo = minOf(rangeMin, rangeMax)
    val hi = maxOf(rangeMin, rangeMax)
    val fourK = width >= 3840 && height >= 2160
    if (fourK) {
        for (candidate in intArrayOf(90_000_000, 100_000_000, 80_000_000)) {
            if (candidate in lo..hi) return candidate
        }
    }
    val scaled = (90_000_000.0 * width.toDouble() * height / (3840.0 * 2160.0)).toInt()
    return scaled.coerceIn(lo, hi)
}

/**
 * Ordered encode attempts. [supports] returns the encoder bitrate range, or null if that
 * size, rate and mime cannot be encoded.
 */
fun buildVideoPlans(
    modes: List<CameraMode>,
    supports: (mime: String, width: Int, height: Int, fps: Int) -> IntRange?,
): List<VideoPlan> {
    val plans = ArrayList<VideoPlan>()
    for (mode in orderModes(modes)) {
        for (mime in listOf(HEVC, AVC)) {
            val range = supports(mime, mode.width, mode.height, mode.fps) ?: continue
            plans += VideoPlan(
                mime = mime,
                width = mode.width,
                height = mode.height,
                fps = mode.fps,
                bitrate = chooseBitrate(mode.width, mode.height, range.first, range.last),
            )
            if (plans.size >= 6) return plans
        }
    }
    return plans
}

fun warnFreeBytes(bitrateBps: Int): Long {
    val tenMin = bitrateBps.toLong().coerceAtLeast(1L) / 8L * 60L * 10L
    return maxOf(8L * 1024L * 1024L * 1024L, tenMin)
}

fun blockFreeBytes(bitrateBps: Int): Long {
    val twoMin = bitrateBps.toLong().coerceAtLeast(1L) / 8L * 60L * 2L
    return maxOf(2L * 1024L * 1024L * 1024L, twoMin)
}

fun gpsWarning(hasFix: Boolean, accuracyM: Double?, locationEnabled: Boolean): String? {
    if (!locationEnabled) return "Location services are off, so the drive will have no GPS."
    if (!hasFix || accuracyM == null) return "No GPS fix yet."
    if (accuracyM > GPS_WARN_ACCURACY_M) {
        return "GPS accuracy is ${String.format(Locale.US, "%.1f", accuracyM)} m, worse than ${GPS_WARN_ACCURACY_M.toInt()} m."
    }
    return null
}

private val folderFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")

fun driveFolderName(epochMillis: Long, zone: ZoneId): String {
    return folderFormatter.format(Instant.ofEpochMilli(epochMillis).atZone(zone))
}

fun uniqueName(desired: String, existing: Set<String>): String {
    if (desired !in existing) return desired
    var i = 2
    while ("${desired}_$i" in existing) i++
    return "${desired}_$i"
}

private val stableTag = Regex("""^v(\d+)\.(\d+)\.(\d+)$""")

fun versionNameFromTag(tag: String): String? {
    if (!stableTag.matches(tag)) return null
    return tag.removePrefix("v")
}

/** Each stable version tag gets the next versionCode, starting at 1. */
fun versionCodeFromTags(tags: List<String>): Int {
    val count = tags.count { stableTag.matches(it) }
    return count.coerceAtLeast(1)
}

fun sensorPeriodUs(minDelayUs: Int, targetHz: Double): Int {
    val targetUs = (1_000_000.0 / targetHz).toInt().coerceAtLeast(1)
    if (minDelayUs <= 0) return targetUs
    return maxOf(minDelayUs, targetUs)
}

fun formatBytes(bytes: Long): String {
    if (bytes < 0L) return "0 B"
    if (bytes < 1024L) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var index = -1
    do {
        value /= 1024.0
        index++
    } while (value >= 1024.0 && index < units.lastIndex)
    return String.format(Locale.US, "%.1f %s", value, units[index])
}
