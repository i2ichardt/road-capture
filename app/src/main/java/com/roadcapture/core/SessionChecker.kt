package com.roadcapture.core

import java.io.File

data class VideoFileInfo(val name: String, val bytes: Long)

data class CheckResult(
    val frameCount: Int,
    val droppedFrames: Int,
    val frameGapCount: Int,
    val maxFrameGapNs: Long,
    val encodedFrames: Int,
    val gpsPoints: Int,
    val gpsGapCount: Int,
    val maxGpsGapNs: Long,
    val imuSamples: Int,
    val imuRateHz: Double,
    val imuGapCount: Int,
    val maxImuGapNs: Long,
    val baroSamples: Int,
    val magSamples: Int,
    val gnssRawRows: Int,
    val markers: Int,
    val videoFiles: List<VideoFileInfo>,
    val durationNs: Long,
    val stopReason: String,
    val warnings: List<String>,
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "frameCount" to frameCount,
        "droppedFrames" to droppedFrames,
        "frameGapCount" to frameGapCount,
        "maxFrameGapNs" to maxFrameGapNs,
        "encodedFrames" to encodedFrames,
        "gpsPoints" to gpsPoints,
        "gpsGapCount" to gpsGapCount,
        "maxGpsGapNs" to maxGpsGapNs,
        "imuSamples" to imuSamples,
        "imuRateHz" to imuRateHz,
        "imuGapCount" to imuGapCount,
        "maxImuGapNs" to maxImuGapNs,
        "baroSamples" to baroSamples,
        "magSamples" to magSamples,
        "gnssRawRows" to gnssRawRows,
        "markers" to markers,
        "videoFiles" to videoFiles.map { mapOf("name" to it.name, "bytes" to it.bytes) },
        "durationNs" to durationNs,
        "stopReason" to stopReason,
        "warnings" to warnings,
    )
}

fun checkSession(
    dir: File,
    expectedFps: Int = 30,
    encodedFrames: Int = -1,
    stopReason: String = "",
    durationNs: Long = 0L,
): CheckResult {
    val warnings = ArrayList<String>()
    val frameStats = scanTimestampColumn(
        file = File(dir, "frames.csv"),
        column = 1,
        thresholdNs = if (expectedFps > 0) (1_500_000_000L / expectedFps) else Long.MAX_VALUE,
        countDroppedFrames = true,
        expectedFrameNs = if (expectedFps > 0) 1_000_000_000L / expectedFps else 0L,
    )
    val gpsStats = scanTimestampColumn(
        file = File(dir, "gps.csv"),
        column = 0,
        thresholdNs = 2_000_000_000L,
        countDroppedFrames = false,
        expectedFrameNs = 0L,
    )
    val imu = scanImu(File(dir, "imu.csv"))
    val baro = countDataRows(File(dir, "baro.csv"))
    val mag = countDataRows(File(dir, "mag.csv"))
    val gnss = countDataRows(File(dir, "gnss_raw.csv"))
    val markers = countDataRows(File(dir, "markers.csv"))
    val videos = dir.listFiles()
        ?.filter { it.isFile && it.name.endsWith(".mp4") }
        ?.sortedBy { it.name }
        ?.map { VideoFileInfo(it.name, it.length()) }
        ?: emptyList()

    if (!File(dir, "frames.csv").isFile) warnings += "frames.csv is missing."
    if (frameStats.rows == 0) warnings += "No camera frames were logged."
    if (frameStats.gaps.gapCount > 0) {
        warnings += "${frameStats.gaps.gapCount} frame gap(s); about ${frameStats.gaps.droppedEstimate} dropped frame(s)."
    }
    if (videos.isEmpty()) warnings += "No video file was produced."
    if (gpsStats.rows == 0) warnings += "No GPS points were logged."
    if (gpsStats.gaps.gapCount > 0) warnings += "${gpsStats.gaps.gapCount} GPS gap(s) longer than 2 s."
    if (imu.samples == 0) warnings += "No accelerometer samples were logged."
    if (imu.gaps > 0) warnings += "${imu.gaps} accelerometer gap(s) longer than 100 ms."
    if (encodedFrames >= 0 && frameStats.rows > 0 && encodedFrames + 5 < frameStats.rows) {
        warnings += "Encoder wrote $encodedFrames frames but the camera produced ${frameStats.rows}."
    }

    return CheckResult(
        frameCount = frameStats.rows,
        droppedFrames = frameStats.gaps.droppedEstimate,
        frameGapCount = frameStats.gaps.gapCount,
        maxFrameGapNs = frameStats.gaps.maxGapNs,
        encodedFrames = encodedFrames,
        gpsPoints = gpsStats.rows,
        gpsGapCount = gpsStats.gaps.gapCount,
        maxGpsGapNs = gpsStats.gaps.maxGapNs,
        imuSamples = imu.samples,
        imuRateHz = imu.rateHz,
        imuGapCount = imu.gaps,
        maxImuGapNs = imu.maxGapNs,
        baroSamples = baro,
        magSamples = mag,
        gnssRawRows = gnss,
        markers = markers,
        videoFiles = videos,
        durationNs = durationNs,
        stopReason = stopReason,
        warnings = warnings,
    )
}

private data class ColumnScan(val rows: Int, val gaps: GapStats)

private fun scanTimestampColumn(
    file: File,
    column: Int,
    thresholdNs: Long,
    countDroppedFrames: Boolean,
    expectedFrameNs: Long,
): ColumnScan {
    if (!file.isFile) return ColumnScan(0, GapStats(0, 0, 0L))
    var rows = 0
    var prev = Long.MIN_VALUE
    var gaps = 0
    var dropped = 0
    var maxGap = 0L
    file.bufferedReader().useLines { lines ->
        lines.forEachIndexed { index, line ->
            if (index == 0 || line.isBlank()) return@forEachIndexed
            val parts = splitCsv(line)
            val ts = parts.getOrNull(column)?.toLongOrNull() ?: return@forEachIndexed
            if (prev != Long.MIN_VALUE) {
                val delta = ts - prev
                if (delta > maxGap) maxGap = delta
                if (delta > thresholdNs) {
                    gaps++
                    if (countDroppedFrames && expectedFrameNs > 0L) {
                        val missing = ((delta.toDouble() / expectedFrameNs) - 1.0).toInt()
                        dropped += missing.coerceAtLeast(1)
                    } else {
                        dropped += 1
                    }
                }
            }
            prev = ts
            rows++
        }
    }
    return ColumnScan(rows, GapStats(gaps, dropped, maxGap))
}

private data class ImuScan(val samples: Int, val rateHz: Double, val gaps: Int, val maxGapNs: Long)

private fun scanImu(file: File): ImuScan {
    if (!file.isFile) return ImuScan(0, 0.0, 0, 0L)
    var samples = 0
    var first = 0L
    var last = 0L
    var prev = Long.MIN_VALUE
    var gaps = 0
    var maxGap = 0L
    file.bufferedReader().useLines { lines ->
        lines.forEachIndexed { index, line ->
            if (index == 0 || line.isBlank()) return@forEachIndexed
            val parts = splitCsv(line)
            if (parts.getOrNull(1) != "accel") return@forEachIndexed
            val ts = parts.getOrNull(0)?.toLongOrNull() ?: return@forEachIndexed
            if (samples == 0) first = ts
            if (prev != Long.MIN_VALUE) {
                val delta = ts - prev
                if (delta > maxGap) maxGap = delta
                if (delta > 100_000_000L) gaps++
            }
            prev = ts
            last = ts
            samples++
        }
    }
    return ImuScan(samples, rateHz(samples, first, last), gaps, maxGap)
}

private fun countDataRows(file: File): Int {
    if (!file.isFile) return 0
    var rows = 0
    file.bufferedReader().useLines { lines ->
        lines.forEachIndexed { index, line ->
            if (index > 0 && line.isNotBlank()) rows++
        }
    }
    return rows
}

fun splitCsv(line: String): List<String> {
    val out = ArrayList<String>()
    val cur = StringBuilder()
    var quoted = false
    var i = 0
    while (i < line.length) {
        val c = line[i]
        if (quoted) {
            if (c == '"') {
                if (i + 1 < line.length && line[i + 1] == '"') {
                    cur.append('"')
                    i++
                } else {
                    quoted = false
                }
            } else {
                cur.append(c)
            }
        } else {
            when (c) {
                '"' -> quoted = true
                ',' -> {
                    out += cur.toString()
                    cur.setLength(0)
                }
                else -> cur.append(c)
            }
        }
        i++
    }
    out += cur.toString()
    return out
}
