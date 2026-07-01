package com.atomlink.aoabridge.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * An encoded H.264 access unit ready for RTP packetization.
 */
data class EncodedAccessUnit(
    /** Raw Annex-B bytes (may contain multiple NAL units for one AU). */
    val data: ByteArray,
    /** True if this access unit contains a keyframe (IDR). */
    val isKeyFrame: Boolean,
    /** Presentation timestamp in microseconds. */
    val ptsUs: Long,
)

/**
 * H.264 encoder that consumes decoded frames via Surface input (from GlFrameRelay)
 * and produces H.264 access units for the RTSP/RTP layer.
 *
 * Always outputs H.264 regardless of source codec.
 */
class EncoderController(
    /** Width for encoder output. */
    private val width: Int,
    /** Height for encoder output. */
    private val height: Int,
    /** Callback for encoded access units. */
    private val onAccessUnit: (EncodedAccessUnit) -> Unit,
) {

    companion object {
        private const val TAG = "EncoderController"
        private const val MIME = "video/avc"
        private const val FPS = 30
        private const val DEFAULT_BITRATE_BPS = 6_000_000  // 6 Mbps
        private const val IFRAME_INTERVAL_SEC = 1
    }

    private var codec: MediaCodec? = null
    @Volatile private var codecInitialized = false

    // Cached SPS/PPS from encoder output (for RTSP SDP).
    @Volatile private var encoderSps: ByteArray? = null
    @Volatile private var encoderPps: ByteArray? = null
    @Volatile private var profileLevelId: String? = null

    // Input surface.
    private var inputSurface: Surface? = null

    // Dequeue thread.
    private var dequeueThread: Thread? = null
    @Volatile private var running = false

    // Stats.
    @Volatile private var accessUnitsEmitted = 0L
    @Volatile private var keyframesEmitted = 0L
    @Volatile private var syncFrameRequests = 0L
    @Volatile private var encoderInitCount = 0L

    // Transcode-latency tracing: now - input PTS at encoder output.
    @Volatile private var latencySamples = 0L
    @Volatile private var latencySumUs = 0L
    @Volatile private var latencyMinUs = Long.MAX_VALUE
    @Volatile private var latencyMaxUs = 0L

    /**
     * Start the encoder: create MediaCodec, input surface, and dequeue thread.
     *
     * @param bitrateBitsPerSecond Target bitrate (default 6 Mbps).
     * @return The encoder input Surface for the GL relay to render to.
     */
    fun start(bitrateBitsPerSecond: Int = DEFAULT_BITRATE_BPS): Surface? {
        if (running) {
            Log.w(TAG, "Encoder already running")
            return null
        }

        try {
            // Ensure even dimensions.
            val w = if (width % 2 == 0) width else width - 1
            val h = if (height % 2 == 0) height else height - 1

            val format = MediaFormat.createVideoFormat(MIME, w, h).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBitsPerSecond)
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, IFRAME_INTERVAL_SEC)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                }
            }

            codec = MediaCodec.createEncoderByType(MIME)
            codec?.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec?.createInputSurface()  // Must be before start()
            codec?.start()
            codecInitialized = true
            encoderInitCount++

            // Start dequeue thread.
            running = true
            dequeueThread = Thread({ dequeueLoop() }, "EncoderDequeue").apply {
                priority = Thread.MAX_PRIORITY - 2
            }
            dequeueThread?.start()

            Log.i(TAG, "Encoder started: ${w}x${h} @ ${bitrateBitsPerSecond}bps")
            return inputSurface

        } catch (e: Exception) {
            Log.e(TAG, "Encoder start failed", e)
            stop()
            return null
        }
    }

    /**
     * Stop the encoder and release resources.
     */
    fun stop() {
        running = false
        dequeueThread?.interrupt()
        dequeueThread = null

        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        codecInitialized = false

        inputSurface?.release()
        inputSurface = null

        Log.i(TAG, "Encoder stopped (AUs=$accessUnitsEmitted, keyframes=$keyframesEmitted)")
    }

    /**
     * Request the encoder to produce a sync frame (keyframe/IDR) at the next
     * opportunity. Used for RTSP client late-join.
     */
    fun requestSyncFrame() {
        syncFrameRequests++
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val bundle = Bundle()
                bundle.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                codec?.setParameters(bundle)
                Log.d(TAG, "Sync frame requested")
            } else {
                Log.w(TAG, "Sync frame request not supported on API ${Build.VERSION.SDK_INT}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Sync frame request failed", e)
        }
    }

    /**
     * Main dequeue loop: read encoded output buffers and emit access units.
     */
    private fun dequeueLoop() {
        val codec = codec ?: return
        val info = MediaCodec.BufferInfo()

        while (running) {
            val status = try {
                codec.dequeueOutputBuffer(info, 10_000) // 10ms timeout
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                if (running) {
                    Log.e(TAG, "Dequeue error", e)
                }
                break
            }

            when {
                status == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                    // Ignore — format may change.
                }
                status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val newFormat = codec.outputFormat
                    Log.d(TAG, "Encoder output format: $newFormat")

                    // Extract SPS/PPS from csd-0 and csd-1.
                    val csd0 = newFormat.getByteBuffer("csd-0")
                    val csd1 = newFormat.getByteBuffer("csd-1")

                    if (csd0 != null) {
                        encoderSps = extractNalFromCsd(csd0)
                        // Derive profile-level-id from SPS.
                        // CSDB layout: [0x01][NAL_header 0x67][profile_idc][constraint_set][level_idc]...
                        if (encoderSps != null && encoderSps!!.size >= 4) {
                            val sps = encoderSps!!
                            val profileIdc = sps[1].toInt() and 0xFF
                            val constraintSet = sps[2].toInt() and 0xFF
                            val levelIdc = sps[3].toInt() and 0xFF
                            profileLevelId = String.format("%02X%02X%02X", profileIdc, constraintSet, levelIdc)
                            Log.d(TAG, "profile-level-id=$profileLevelId")
                        }
                    }
                    if (csd1 != null) {
                        encoderPps = extractNalFromCsd(csd1)
                    }
                }
                status == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    // No output yet.
                }
                status >= 0 -> {
                    val outputBuf = codec.getOutputBuffer(status)
                    if (outputBuf != null) {
                        // Check for codec config (CSDB) in output — ignore.
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            codec.releaseOutputBuffer(status, false)
                            continue
                        }

                        // Extract encoded data.
                        val size = info.size
                        if (size > 0) {
                            val data = ByteArray(size)
                            outputBuf.position(info.offset)
                            outputBuf.get(data, 0, size)

                            val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            val outputData = if (isKeyFrame) prependParameterSetsIfNeeded(data) else data

                            val au = EncodedAccessUnit(
                                data = outputData,
                                isKeyFrame = isKeyFrame,
                                ptsUs = info.presentationTimeUs,
                            )

                            accessUnitsEmitted++
                            if (isKeyFrame) keyframesEmitted++

                            // Measure transcode latency: input PTS was the frame's
                            // receivedAtNs (nanoTime) flowing through the pipeline.
                            val nowUs = System.nanoTime() / 1000
                            val latUs = nowUs - info.presentationTimeUs
                            if (latUs in 0..10_000_000L) {
                                latencySamples++
                                latencySumUs += latUs
                                if (latUs < latencyMinUs) latencyMinUs = latUs
                                if (latUs > latencyMaxUs) latencyMaxUs = latUs
                            }
                            if (accessUnitsEmitted % 150L == 0L && latencySamples > 0) {
                                val avgMs = (latencySumUs / latencySamples) / 1000.0
                                Log.i(TAG, "transcode_latency: avg=${String.format("%.1f", avgMs)}ms " +
                                    "min=${latencyMinUs / 1000}ms max=${latencyMaxUs / 1000}ms " +
                                    "(n=$latencySamples)")
                            }

                            onAccessUnit(au)
                        }

                        codec.releaseOutputBuffer(status, false)
                    }
                }
                else -> {
                    Log.w(TAG, "Unexpected encoder status: $status")
                }
            }
        }
    }

    /**
     * Extract raw NAL bytes from a CSDB ByteBuffer.
     *
     * Observed encoder outputs vary by device:
     *  - Annex-B with 00 00 00 01 prefix
     *  - Annex-B with 00 00 01 prefix
     *  - legacy form starting at 0x01
     *
     * Return the NAL unit as: NAL-header followed by RBSP bytes, with any prefix removed.
     */
    private fun extractNalFromCsd(csd: ByteBuffer): ByteArray {
        val data = ByteArray(csd.remaining())
        csd.get(data)
        return when {
            data.size >= 5 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 0.toByte() && data[3] == 1.toByte() -> {
                data.copyOfRange(4, data.size)
            }
            data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 1.toByte() -> {
                data.copyOfRange(3, data.size)
            }
            data.size > 1 && (data[0].toInt() and 0xFF) == 0x01 -> {
                data.copyOfRange(1, data.size)
            }
            else -> data
        }
    }

    /**
     * Prepend SPS/PPS before a keyframe AU if available.
     *
     * This improves client join reliability even if SDP parameter sets are ignored
     * or the client starts decoding from in-band data only.
     */
    private fun prependParameterSetsIfNeeded(data: ByteArray): ByteArray {
        val sps = encoderSps
        val pps = encoderPps
        if (sps == null || pps == null) return data

        // If AU already appears to begin with SPS, leave it alone.
        if (data.size >= 5 &&
            data[0] == 0.toByte() && data[1] == 0.toByte() &&
            ((data[2] == 0.toByte() && data[3] == 1.toByte() && (data[4].toInt() and 0x1F) == 7) ||
             (data[2] == 1.toByte() && (data[3].toInt() and 0x1F) == 7))) {
            return data
        }

        val sc = byteArrayOf(0, 0, 0, 1)
        return sc + sps + sc + pps + data
    }

    /** Cached SPS for SDP generation. */
    fun getSps(): ByteArray? = encoderSps

    /** Cached PPS for SDP generation. */
    fun getPps(): ByteArray? = encoderPps

    /** Profile-level-id string for SDP. */
    fun getProfileLevelId(): String? = profileLevelId

    /**
     * Stats snapshot.
     */
    data class Stats(
        val running: Boolean,
        val accessUnitsEmitted: Long,
        val keyframesEmitted: Long,
        val syncFrameRequests: Long,
        val encoderInitCount: Long,
        val hasSpsPps: Boolean,
        val latencySamples: Long,
        val latencyAvgMs: Double?,
        val latencyMinMs: Double?,
        val latencyMaxMs: Double?,
    )

    fun stats(): Stats {
        val samples = latencySamples
        val avgMs = if (samples > 0) (latencySumUs.toDouble() / samples) / 1000.0 else null
        val minMs = if (samples > 0 && latencyMinUs != Long.MAX_VALUE) latencyMinUs / 1000.0 else null
        val maxMs = if (samples > 0) latencyMaxUs / 1000.0 else null
        return Stats(
            running = running,
            accessUnitsEmitted = accessUnitsEmitted,
            keyframesEmitted = keyframesEmitted,
            syncFrameRequests = syncFrameRequests,
            encoderInitCount = encoderInitCount,
            hasSpsPps = encoderSps != null && encoderPps != null,
            latencySamples = samples,
            latencyAvgMs = avgMs,
            latencyMinMs = minMs,
            latencyMaxMs = maxMs,
        )
    }
}
