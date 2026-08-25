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
        // MediaCodec KEY_FRAME_RATE hint for rate control. Not the actual
        // output cadence — a surface-input encoder emits at whatever rate the
        // GL relay pushes frames.
        private const val FPS = 30
        // Advertised source frame rate: used for SDP a=framerate and the SPS
        // VUI timing_info. Measured 2026-08-25: camera usually emits 30 fps
        // (h12 ~150 frames/5s) but is exposure/scene adaptive — one session
        // measured ~24 fps (120/5s). This constant describes the typical
        // source clock, not a guaranteed cadence; see TODO.md (finding 2)
        // for dynamic-rate handling.
        internal const val SOURCE_FPS = 30
        // Max allowed drift between the virtual RTP clock and wall clock before
        // snapping back to wall time.
        private const val PTS_RESYNC_THRESHOLD_US = 100_000L
        private const val DEFAULT_BITRATE_BPS = 6_000_000  // 6 Mbps
        // Shortened from 1s. QGC's HW-accelerated GStreamer pipeline recovers
        // from any decode transient only at the next IDR; halving the GOP
        // halves worst-case artifact duration without materially changing
        // bandwidth at 6 Mbps.
        private const val IFRAME_INTERVAL_SEC = 0.5f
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
    // Virtual RTP clock state for constant-rate PTS (see dequeue loop).
    private var lastVirtualPtsUs: Long = 0L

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
                setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, IFRAME_INTERVAL_SEC)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    // Constant bitrate. VBR (Android's default on many
                    // devices) produces large IDR spikes that starve HW-decode
                    // pipelines like QGC's GStreamer path, showing as
                    // pixelize/smear despite the bytes being intact for
                    // ffplay/libav.
                    setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    // Force H.264 Baseline @ Level 4.0. Baseline has no
                    // B-frames and is the safest profile for HW decoders in
                    // low-latency mode. Some Android encoders default to
                    // Main/High and enable features that QGC's GStreamer HW
                    // decode path handles poorly.
                    setInteger(MediaFormat.KEY_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                    setInteger(MediaFormat.KEY_LEVEL,
                        MediaCodecInfo.CodecProfileLevel.AVCLevel4)
                }
                // Prepend SPS/PPS to every IDR. Required for GStreamer-based
                // clients (QGC via rtph264depay + avdec_h264/vaapih264dec)
                // which need in-band parameter sets at each keyframe to
                // recover from any transient. ffplay caches SPS/PPS from SDP
                // and does not need this. Symptom without it: pixelizing/
                // smearing on QGC but clean on ffplay from the same RTSP URL.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                }
                // Encoder low-latency mode (no lookahead / B-frame reorder).
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    setInteger(MediaFormat.KEY_LATENCY, 0)
                }
            }

            codec = MediaCodec.createEncoderByType(MIME)
            codec?.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec?.createInputSurface()  // Must be before start()
            codec?.start()
            codecInitialized = true
            encoderInitCount++
            // New codec instance → restart the virtual RTP clock.
            lastVirtualPtsUs = 0L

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
                        val rawSps = extractNalFromCsd(csd0)
                        // Patch VUI timing info in-place so downstream
                        // h264parse (in QGC's GStreamer pipeline and any other
                        // GStreamer-based client) reports framerate=FPS/1 on
                        // the caps instead of 0/1. Without this, qgcqvideosink
                        // running sync=TRUE + max-lateness=5ms cannot compute
                        // buffer running-time correctly and drops frames,
                        // corrupting the decoder reference chain and producing
                        // visible pixelize/smear on QGC (while ffplay's more
                        // tolerant sync path stays clean).
                        val patched = H264SpsVuiPatcher.patchAddVuiTimingIfMissing(rawSps, SOURCE_FPS)
                        encoderSps = patched ?: rawSps
                        if (patched != null) {
                            Log.i(TAG, "SPS: injected VUI timing (fps=$SOURCE_FPS, orig=${rawSps.size}B, new=${patched.size}B)")
                        } else {
                            Log.i(TAG, "SPS: no VUI patch applied (already has VUI or parse failed)")
                        }
                        // Derive profile-level-id from SPS.
                        // CSDB layout: [0x01][NAL_header 0x67][profile_idc][constraint_set][level_idc]...
                        val cachedSps = encoderSps
                        if (cachedSps != null && cachedSps.size >= 4) {
                            val profileIdc = cachedSps[1].toInt() and 0xFF
                            val constraintSet = cachedSps[2].toInt() and 0xFF
                            val levelIdc = cachedSps[3].toInt() and 0xFF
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

                            // Live-stream PTS convention: RTP timestamps run
                            // on a constant-rate virtual clock (SOURCE_FPS),
                            // gently resynced to wall clock. Rationale:
                            //  - MediaCodec dequeues frames in bursts, so raw
                            //    wall-clock PTS compresses several frames into
                            //    a few ms → QGC sync=TRUE sink renders bursts
                            //    (choppiness), and ffmpeg/Emby derive a garbage
                            //    r_frame_rate (observed 60/1 and 90000/1) from
                            //    the irregular RTP deltas → Emby rejects the
                            //    stream with NoCompatibleStream.
                            //  - Constant 1/SOURCE_FPS deltas give every client
                            //    a clean 30/1 caps framerate.
                            //  - Resync when the virtual clock drifts >100ms
                            //    from wall clock (encoder stall or burst) so
                            //    latency stays bounded.
                            val nowUs = System.nanoTime() / 1000
                            val ptsUs = nextPtsUs(nowUs)
                            val au = EncodedAccessUnit(
                                data = outputData,
                                isKeyFrame = isKeyFrame,
                                ptsUs = ptsUs,
                            )

                            accessUnitsEmitted++
                            if (isKeyFrame) keyframesEmitted++

                            // Measure transcode latency against the original
                            // source-input PTS carried through by MediaCodec.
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
     * Constant-rate virtual clock for RTP PTS: advance 1/SOURCE_FPS per AU,
     * clamped to a ±PTS_RESYNC_THRESHOLD_US band around wall clock. Keeps
     * every client's framerate math clean (constant 1/SOURCE_FPS deltas in the
     * normal case) while bounding drift in *both* directions:
     *
     *  - If the encoder stalls (or the codec re-inits), `candidate` falls
     *    behind wall clock. When the gap exceeds the threshold, snap FORWARD
     *    to `nowUs` so latency stays bounded.
     *  - If the encoder consistently emits slower than SOURCE_FPS (observed
     *    ~27 fps vs configured 30, TODO.md finding 2), `candidate` advances
     *    faster than wall clock and runs ahead unboundedly. Cap forward
     *    advance at `nowUs + PTS_RESYNC_THRESHOLD_US` so "virtual future"
     *    lateness at QGC's `sync=TRUE` sink stays bounded too.
     *
     * Monotonicity: RTP timestamps must never regress or a downstream
     * jitterbuffer will reset. Enforce `pts > lastVirtualPtsUs` after clamping
     * in case the ahead-cap would otherwise pull us back below the previous
     * PTS (only possible on a large wall-clock step backwards, which
     * `System.nanoTime()` does not do — this is a belt-and-suspenders floor).
     */
    internal fun nextPtsUs(nowUs: Long): Long {
        val frameDurUs = 1_000_000L / SOURCE_FPS
        if (lastVirtualPtsUs == 0L) {
            lastVirtualPtsUs = nowUs
            return nowUs
        }
        val candidate = lastVirtualPtsUs + frameDurUs
        val floor = nowUs - PTS_RESYNC_THRESHOLD_US
        val ceil = nowUs + PTS_RESYNC_THRESHOLD_US
        val clamped = when {
            candidate < floor -> nowUs   // fell behind: snap forward
            candidate > ceil -> ceil     // ran ahead: cap advance
            else -> candidate            // in-band: constant cadence
        }
        val pts = maxOf(clamped, lastVirtualPtsUs + 1)
        lastVirtualPtsUs = pts
        return pts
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
