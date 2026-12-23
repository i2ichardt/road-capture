package com.roadcapture.core

import java.io.File
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreLogicTest {
    @Test
    fun exposureKeepsAFastMeterAndRaisesIsoWhenTheMeterIsSlow() {
        val alreadyFast = planExposure(true, 400_000L, 200, 1_000L, 100_000_000L, 50, 3200)
        assertTrue(alreadyFast.manual)
        assertEquals(400_000L, alreadyFast.exposureNs)
        assertEquals(200, alreadyFast.iso)

        val slowed = planExposure(true, 10_000_000L, 100, 1_000L, 100_000_000L, 50, 6400)
        assertEquals(1_000_000L, slowed.exposureNs)
        assertEquals(1000, slowed.iso)

        val auto = planExposure(false, 10_000_000L, 100, 1_000L, 100_000_000L, 50, 6400)
        assertFalse(auto.manual)
        assertNull(auto.exposureNs)
        assertEquals("auto_exposure", auto.note)
    }

    @Test
    fun isoClampsAndMovesTowardMidGrey() {
        val darker = adjustIso(400, 0.10, 50, 3200)
        assertTrue(darker > 400)
        val brighter = adjustIso(800, 0.90, 50, 3200)
        assertTrue(brighter < 800)
        assertEquals(3200, adjustIso(3000, 0.05, 50, 3200))
        assertFalse(shouldAdjustIso(0.40))
        assertTrue(shouldAdjustIso(0.10))
    }

    @Test
    fun frameGapsCountMissingFrames() {
        val expected = 33_333_333L
        val stamps = longArrayOf(0L, expected, expected * 2, expected * 2 + expected * 4)
        val stats = frameGaps(stamps, expected)
        assertEquals(1, stats.gapCount)
        assertEquals(3, stats.droppedEstimate)
        assertTrue(stats.maxGapNs > expected * 3)
    }

    @Test
    fun gapCounterRateAndGaps() {
        val counter = GapCounter(100_000_000L)
        counter.add(0L)
        counter.add(5_000_000L)
        counter.add(10_000_000L)
        counter.add(200_000_000L)
        assertEquals(4, counter.samples)
        assertEquals(1, counter.count)
        assertEquals(15.0, counter.rateHz(), 0.01)
    }

    @Test
    fun clockOffsetIsZeroForRealtimeAndAppliedOtherwise() {
        assertEquals(0L, clockOffsetNs(TIMESTAMP_SOURCE_REALTIME, 5_000_000_000L, 4_000L))
        assertEquals(1_000_000_000L, clockOffsetNs(0, 5_000_000_000L, 4_000L))
        assertEquals(50L, toElapsedRealtimeNs(50L, TIMESTAMP_SOURCE_REALTIME, 99L))
        assertEquals(149L, toElapsedRealtimeNs(50L, 0, 99L))
        assertEquals(0L, medianOffset(longArrayOf(5, 1, 9), TIMESTAMP_SOURCE_REALTIME))
        assertEquals(5L, medianOffset(longArrayOf(9, 1, 5), 0))
    }

    @Test
    fun segmentRotatesOnlyOnALaterKeyframe() {
        assertFalse(shouldRotateSegment(SEGMENT_US, isKeyFrame = false, framesInSegment = 10))
        assertFalse(shouldRotateSegment(SEGMENT_US, isKeyFrame = true, framesInSegment = 0))
        assertFalse(shouldRotateSegment(SEGMENT_US - 1, isKeyFrame = true, framesInSegment = 10))
        assertTrue(shouldRotateSegment(SEGMENT_US, isKeyFrame = true, framesInSegment = 10))
    }

    @Test
    fun cameraChoicePrefersTheWideFourKRearSensor() {
        val wide4k = cam("wide", focal = 2.2f, area = 40_000_000L, fourK = true)
        val tele4k = cam("tele", focal = 12f, area = 12_000_000L, fourK = true)
        val wide1080 = cam("main", focal = 1.8f, area = 80_000_000L, fourK = false)
        val front = cam("front", focal = 2f, area = 20_000_000L, fourK = true, back = false)
        val mono = cam("mono", focal = 1.5f, area = 40_000_000L, fourK = true, mono = true)
        assertEquals("wide", selectCamera(listOf(tele4k, wide1080, front, mono, wide4k))?.id)
        assertEquals("main", selectCamera(listOf(wide1080, front))?.id)
        assertNull(selectCamera(listOf(front, mono)))
        val pinned = openPlan(wide4k.copy(directlyOpenable = false, parentId = "logical"))
        assertEquals("logical", pinned.openId)
        assertEquals("wide", pinned.physicalId)
        assertNull(openPlan(wide4k).physicalId)
    }

    @Test
    fun videoPlanPrefersHevcFourKAroundNinetyMegabits() {
        val modes = listOf(
            CameraMode(1920, 1080, 30),
            CameraMode(3840, 2160, 30),
            CameraMode(1280, 720, 30),
        )
        val plans = buildVideoPlans(modes) { mime, w, h, _ ->
            if (mime == HEVC && w == 3840) 1_000_000..120_000_000 else null
        }
        assertEquals(HEVC, plans.first().mime)
        assertEquals(3840, plans.first().width)
        assertEquals(90_000_000, plans.first().bitrate)
        assertEquals(80_000_000, chooseBitrate(3840, 2160, 10_000_000, 85_000_000))
        val ordered = orderModes(listOf(CameraMode(1920, 1080, 30), CameraMode(3840, 2160, 15), CameraMode(3840, 2160, 30)))
        assertEquals(30, ordered.first().fps)
        assertEquals(3840, ordered.first().width)
    }

    @Test
    fun storageAndGpsWarnings() {
        assertTrue(warnFreeBytes(90_000_000) >= 8L * 1024 * 1024 * 1024)
        assertTrue(blockFreeBytes(90_000_000) >= 2L * 1024 * 1024 * 1024)
        assertEquals("No GPS fix yet.", gpsWarning(false, null, true))
        assertTrue(gpsWarning(true, 12.0, true)!!.contains("worse than 5"))
        assertNull(gpsWarning(true, 3.0, true))
        assertTrue(gpsWarning(true, 1.0, false)!!.contains("off"))
    }

    @Test
    fun namesVersionsAndSensorPeriod() {
        assertEquals("19700101_000000", driveFolderName(0L, ZoneOffset.UTC))
        assertEquals("drive_2", uniqueName("drive", setOf("drive")))
        assertEquals("drive_3", uniqueName("drive", setOf("drive", "drive_2")))
        assertEquals("1.2.3", versionNameFromTag("v1.2.3"))
        assertNull(versionNameFromTag("v1.2"))
        assertEquals(1, versionCodeFromTags(emptyList()))
        assertEquals(2, versionCodeFromTags(listOf("v1.0.0", "v1.1.0", "v1.2.0-rc1")))
        assertEquals(5_000, sensorPeriodUs(2_500, 200.0))
        assertEquals(10_000, sensorPeriodUs(10_000, 200.0))
        assertEquals(5_000, sensorPeriodUs(0, 200.0))
    }

    @Test
    fun jsonEscapesAndReadsBack() {
        val encoded = json(
            linkedMapOf(
                "note" to "a \"quote\"\nline",
                "n" to 3,
                "ok" to true,
                "missing" to null,
                "values" to listOf(1, 2),
            ),
        )
        assertEquals("a \"quote\"\nline", jsonString(encoded, "note"))
        assertEquals(3, jsonInt(encoded, "n"))
        assertTrue(encoded.contains("\"ok\": true"))
        assertTrue(encoded.contains("\"missing\": null"))
        assertEquals("quote", escapeCsv("quote"))
        assertEquals("\"a,b\"", escapeCsv("a,b"))
        assertEquals("\"say \"\"hi\"\"\"", escapeCsv("say \"hi\""))
    }

    @Test
    fun csvAndSessionCheckSeeGaps() {
        val dir = File.createTempFile("drive", "").apply {
            delete()
            mkdirs()
        }
        try {
            val frames = CsvSink(File(dir, "frames.csv"), "frame_index,sensor_timestamp_ns,elapsed_realtime_ns,exposure_time_ns,iso,focus_distance_diopters,focal_length_mm,rolling_shutter_skew_ns")
            frames.row(listOf("0", "0", "0", "1000000", "100", "0", "2.2", "12000"))
            frames.row(listOf("1", "33333333", "33333333", "1000000", "100", "0", "2.2", "12000"))
            frames.row(listOf("2", "166666665", "166666665", "1000000", "120", "0", "2.2", "12000"))
            frames.close()
            CsvSink(File(dir, "gps.csv"), "elapsed_realtime_ns,utc_time_ms").useRow("1000,10")
            CsvSink(File(dir, "imu.csv"), "elapsed_realtime_ns,sensor,x,y,z,w,bias_x,bias_y,bias_z").useRow(
                "0,accel,0,0,9.8,,,,",
                "5000000,accel,0,0,9.8,,,,",
                "10000000,gyro,0,0,0,,,,",
            )
            File(dir, "video_000.mp4").writeBytes(ByteArray(8))
            val report = checkSession(dir, expectedFps = 30, encodedFrames = 3, stopReason = "user", durationNs = 166_666_665L)
            assertEquals(3, report.frameCount)
            assertEquals(1, report.frameGapCount)
            assertTrue(report.droppedFrames >= 1)
            assertEquals(1, report.gpsPoints)
            assertEquals(2, report.imuSamples)
            assertEquals(1, report.videoFiles.size)
            assertTrue(report.warnings.any { it.contains("frame gap") })
            val text = json(report.toMap())
            assertEquals(3, jsonInt(text, "frameCount"))
            assertEquals("user", jsonString(text, "stopReason"))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun CsvSink.useRow(vararg lines: String) {
        lines.forEach { line -> row(splitCsv(line)) }
        close()
    }

    private fun cam(
        id: String,
        focal: Float,
        area: Long,
        fourK: Boolean,
        back: Boolean = true,
        mono: Boolean = false,
    ) = CameraCandidate(
        id = id,
        parentId = null,
        directlyOpenable = true,
        facingBack = back,
        monochrome = mono,
        depthOnly = false,
        focalLengthMm = focal,
        pixelArea = area,
        supports4k30 = fourK,
    )
}
