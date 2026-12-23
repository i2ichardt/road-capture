package com.roadcapture.app.record

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.roadcapture.core.VideoPlan
import com.roadcapture.core.shouldRotateSegment
import java.io.File

object EncoderSupport {
    fun bitrateRange(mime: String, width: Int, height: Int, fps: Int): IntRange? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        var best: IntRange? = null
        for (info in list.codecInfos) {
            if (!info.isEncoder) continue
            if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
            try {
                val video = info.getCapabilitiesForType(mime).videoCapabilities ?: continue
                if (!video.areSizeAndRateSupported(width, height, fps.toDouble())) continue
                val range = video.bitrateRange
                val candidate = range.lower..range.upper
                if (best == null || candidate.last > best.last) best = candidate
            } catch (_: Exception) {
                // This encoder's advertised capabilities are not usable.
            }
        }
        return best
    }
}

/**
 * HEVC or AVC encoder that writes a new MP4 every 5 minutes on a keyframe,
 * without stopping the camera or the codec.
 */
class VideoEncoder(
    private val dir: File,
    private val onFatal: (String) -> Unit,
) {
    lateinit var surface: Surface
        private set
    var settings: VideoPlan? = null
        private set
    var encodedFrames: Int = 0
        private set
    val segmentNames: List<String> get() = names.toList()

    private val names = ArrayList<String>()
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var muxerStarted = false
    private var outputFormat: MediaFormat? = null
    private var segmentIndex = 0
    private var segmentStartPts = -1L
    private var segmentBasePts = 0L
    private var framesInSegment = 0
    private var syncRequested = false
    private var segmentFile: File? = null
    private var drainThread: Thread? = null
    @Volatile private var running = true
    private var failed = false

    fun start(plan: VideoPlan) {
        dir.mkdirs()
        val created = createCodec(plan)
        codec = created
        surface = created.createInputSurface()
        created.start()
        settings = plan
        running = true
        drainThread = Thread(::drainLoop, "roadcapture-encoder").also { it.start() }
    }

    fun stop() {
        running = false
        val current = codec
        if (current != null) {
            try {
                current.signalEndOfInputStream()
            } catch (_: Exception) {
                // The codec may already be stopping.
            }
        }
        try {
            drainThread?.join(8_000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        releaseAll()
    }

    /** Drop a failed attempt, including any empty file the muxer created. */
    fun abort() {
        val written = encodedFrames
        try {
            stop()
        } catch (_: Exception) {
            releaseAll()
        }
        if (written == 0) {
            names.forEach { name -> File(dir, name).delete() }
            names.clear()
        }
    }

    private fun createCodec(plan: VideoPlan): MediaCodec {
        var last: Exception? = null
        val variants = listOf(true, false)
        for (withCbr in variants) {
            val format = MediaFormat.createVideoFormat(plan.mime, plan.width, plan.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, plan.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, plan.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (withCbr) {
                    setInteger(
                        MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                    )
                }
            }
            val candidate = try {
                MediaCodec.createEncoderByType(plan.mime)
            } catch (e: Exception) {
                last = e
                continue
            }
            try {
                candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return candidate
            } catch (e: Exception) {
                last = e
                try {
                    candidate.release()
                } catch (_: Exception) {
                }
            }
        }
        throw IllegalStateException(
            "Encoder rejected ${plan.mime} ${plan.width}x${plan.height} at ${plan.bitrate} bps",
            last,
        )
    }

    private fun drainLoop() {
        val current = codec ?: return
        val info = MediaCodec.BufferInfo()
        var idleSince = 0L
        while (!failed) {
            val index = try {
                current.dequeueOutputBuffer(info, 50_000)
            } catch (e: Exception) {
                fail("Encoder failed: ${e.message}")
                break
            }
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!running) {
                        val now = SystemClock.elapsedRealtime()
                        if (idleSince == 0L) idleSince = now
                        if (now - idleSince > 4_000L) break
                    } else {
                        idleSince = 0L
                    }
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    outputFormat = current.outputFormat
                    if (!muxerStarted) openSegment(current.outputFormat)
                }
                index >= 0 -> {
                    idleSince = 0L
                    val buffer = current.getOutputBuffer(index)
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (buffer != null && info.size > 0 && !config && !failed) {
                        if (!muxerStarted) {
                            val format = outputFormat ?: current.outputFormat
                            outputFormat = format
                            openSegment(format)
                        }
                        if (!failed && muxerStarted) {
                            rotateIfNeeded(info)
                            writeSample(buffer, info)
                        }
                    }
                    current.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        }
    }

    private fun writeSample(buffer: java.nio.ByteBuffer, info: MediaCodec.BufferInfo) {
        if (segmentStartPts < 0L) {
            segmentStartPts = info.presentationTimeUs
            segmentBasePts = info.presentationTimeUs
        }
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        val out = MediaCodec.BufferInfo()
        out.set(
            info.offset,
            info.size,
            (info.presentationTimeUs - segmentBasePts).coerceAtLeast(0L),
            info.flags,
        )
        try {
            val mux = muxer ?: return
            mux.writeSampleData(track, buffer, out)
            framesInSegment++
            encodedFrames++
        } catch (e: Exception) {
            fail("Video write failed: ${e.message}")
        }
    }

    private fun rotateIfNeeded(info: MediaCodec.BufferInfo) {
        if (segmentStartPts < 0L) return
        val elapsed = info.presentationTimeUs - segmentStartPts
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if (!syncRequested && elapsed >= 5L * 60L * 1_000_000L - 1_000_000L) {
            val bundle = Bundle()
            bundle.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            try {
                codec?.setParameters(bundle)
            } catch (_: Exception) {
            }
            syncRequested = true
        }
        if (shouldRotateSegment(elapsed, key, framesInSegment)) {
            val format = outputFormat ?: return
            openSegment(format)
        }
    }

    private fun openSegment(format: MediaFormat) {
        closeMuxer()
        val file = File(dir, "video_%03d.mp4".format(segmentIndex))
        segmentIndex++
        try {
            val mux = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            track = mux.addTrack(format)
            mux.start()
            muxer = mux
            muxerStarted = true
            framesInSegment = 0
            segmentStartPts = -1L
            syncRequested = false
            segmentFile = file
            names += file.name
        } catch (e: Exception) {
            file.delete()
            fail("Could not open ${file.name}: ${e.message}")
        }
    }

    private fun closeMuxer() {
        val mux = muxer ?: return
        val file = segmentFile
        val frames = framesInSegment
        try {
            if (muxerStarted && frames > 0) mux.stop()
        } catch (e: Exception) {
            Log.w(TAG, "muxer stop", e)
        }
        try {
            mux.release()
        } catch (_: Exception) {
        }
        if (frames == 0) file?.delete()
        muxer = null
        muxerStarted = false
        track = -1
        segmentFile = null
    }

    private fun releaseAll() {
        closeMuxer()
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
        if (::surface.isInitialized) {
            try {
                surface.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun fail(message: String) {
        if (failed) return
        failed = true
        running = false
        Log.e(TAG, message)
        onFatal(message)
    }

    companion object {
        private const val TAG = "RoadCapture"
    }
}
