package com.atomlink.aoabridge.video

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue

internal fun drainDecoderQueueBackpressure(
    frameQueue: LinkedBlockingQueue<H12Frame>,
    maxQueueSize: Int,
    drainThreshold: Int,
    onFrameDropped: () -> Unit = {},
    onOverflowDrained: (drained: Int) -> Unit = {},
): Int {
    if (frameQueue.size < maxQueueSize) return 0

    var drained = 0
    while (frameQueue.size > drainThreshold && drained < (maxQueueSize - drainThreshold)) {
        if (frameQueue.poll() == null) break
        drained++
        onFrameDropped()
    }

    if (drained > 0) {
        onOverflowDrained(drained)
    }
    return drained
}

/**
 * Decoder configuration captured from parameter-set NAL units.
 */
data class DecoderConfig(
    val codec: SourceCodec,
    val width: Int,
    val height: Int,
    val sps: ByteArray?,
    val pps: ByteArray?,
    val vps: ByteArray?,
)

/**
 * State of the decoder controller.
 */
enum class DecoderState {
    IDLE,
    WAITING_FOR_PARAMS,
    READY,
    FAILED,
}

/**
 * Controls the video decoder lifecycle: queue management, parameter-set
 * caching, MediaCodec initialization, surface output, and watchdog recovery.
 *
 * Mirrors the official app's `HwH264Player` / `HwH265Player` + `HardDecoder`
 * pattern: init decoder once when all required param sets are seen, then
 * decode continuously.  Watchdog recreates decoder on stalls (no remote IDR).
 */
class DecoderController(
    private val outputSurface: Surface,
    /** Called when SPS/PPS/VPS parameter sets are observed in the source stream. */
    private val onParameterSetsSeen: () -> Unit = {},
    /** Called after a decoder instance is successfully initialized. */
    private val onDecoderInitialized: () -> Unit = {},
    /** Called when decoder watchdog recovery requests a fresh remote IDR loop. */
    private val onDecoderRecoveryRequested: (reason: String) -> Unit = {},
) {

    companion object {
        private const val TAG = "DecoderController"
        private const val MAX_QUEUE_SIZE = 16
        private const val DRAIN_THRESHOLD = 8
        private const val WATCHDOG_TIMEOUT_MS = 1000L
    }

    // ── State ──
    @Volatile private var state = DecoderState.IDLE
    @Volatile private var sourceCodec: SourceCodec? = null
    @Volatile private var currentWidth = 0
    @Volatile private var currentHeight = 0

    // Cached parameter sets (survive decoder recreation).
    @Volatile private var cachedSps: ByteArray? = null
    @Volatile private var cachedPps: ByteArray? = null
    @Volatile private var cachedVps: ByteArray? = null

    // Speculative caches — used before codec family is detected.
    @Volatile private var specSps: ByteArray? = null
    @Volatile private var specPps: ByteArray? = null
    @Volatile private var specVps: ByteArray? = null

    // MediaCodec instance.
    private var codec: MediaCodec? = null
    private var codecInitialized = false

    // Watchdog.
    @Volatile private var lastOutputTimeMs = 0L
    @Volatile private var lastInputTimeMs = 0L

    // Stats / instrumentation
    @Volatile private var framesQueued = 0L
    @Volatile private var framesDropped = 0L
    @Volatile private var framesDecoded = 0L
    @Volatile private var decoderInitCount = 0L
    @Volatile private var decoderStallRecoveries = 0L
    @Volatile private var decoderReinitCount = 0L
    @Volatile private var codecReleaseCount = 0L
    @Volatile private var queueOverflowEvents = 0L
    @Volatile private var outputStarvationEvents = 0L
    @Volatile private var lastCodecInitReason: String? = null
    @Volatile private var lastCodecReleaseReason: String? = null

    // Input queue.
    private val frameQueue = LinkedBlockingQueue<H12Frame>(MAX_QUEUE_SIZE)

    // Consumer thread.
    private var consumerThread: Thread? = null
    @Volatile private var running = false

    /**
     * Start the decoder controller consumer thread.
     */
    fun start() {
        if (running) {
            Log.w(TAG, "Already running")
            return
        }
        running = true
        state = DecoderState.WAITING_FOR_PARAMS
        lastOutputTimeMs = System.currentTimeMillis()
        lastInputTimeMs = System.currentTimeMillis()
        consumerThread = Thread({
            consumeLoop()
        }, "DecoderConsumer").apply { priority = Thread.MIN_PRIORITY }
        consumerThread?.start()
        Log.i(TAG, "Decoder controller started state=$state queueDepth=${frameQueue.size}")
    }

    /**
     * Stop the decoder controller and release resources.
     */
    fun stop() {
        running = false
        val queueDepthBeforeClear = frameQueue.size
        releaseCodec("controller_stop")
        consumerThread?.interrupt()
        consumerThread = null
        frameQueue.clear()
        state = DecoderState.IDLE
        Log.i(TAG, "Decoder controller stopped queueDepth_before_clear=$queueDepthBeforeClear decoded=$framesDecoded dropped=$framesDropped inits=$decoderInitCount reinits=$decoderReinitCount releases=$codecReleaseCount")
    }

    /**
     * Queue an h12 frame for decoding.
     *
     * Applies backpressure: if queue is full, drop oldest frames.
     */
    fun queueFrame(frame: H12Frame) {
        if (!running) return

        // Update dimensions.
        if (frame.width > 0 && frame.height > 0) {
            currentWidth = frame.width
            currentHeight = frame.height
        }

        // Backpressure: drop oldest if full. If we have to clear decoder
        // backlog, request a fresh source IDR so the stream can recover from
        // the discontinuity more quickly.
        drainDecoderQueueBackpressure(
            frameQueue = frameQueue,
            maxQueueSize = MAX_QUEUE_SIZE,
            drainThreshold = DRAIN_THRESHOLD,
            onFrameDropped = {
                framesDropped++
            },
            onOverflowDrained = { drained ->
                queueOverflowEvents++
                Log.w(TAG, "Decoder queue overflow: drained=$drained depth=${frameQueue.size}; requesting IDR recovery")
                onDecoderRecoveryRequested("queue_overflow")
            },
        )

        frameQueue.offer(frame)
        framesQueued++
    }

    /**
     * Main consumer loop: dequeue frames, detect codec, cache param sets,
     * initialize decoder when ready, feed frames to decoder, watchdog.
     */
    private fun consumeLoop() {
        while (running) {
            // Watchdog check: if input is flowing but no output for 1s, recreate decoder.
            if (codecInitialized && state == DecoderState.READY) {
                val now = System.currentTimeMillis()
                if (lastInputTimeMs > 0 && (now - lastInputTimeMs) < 500 &&
                    (now - lastOutputTimeMs) > WATCHDOG_TIMEOUT_MS) {
                    val starvationMs = now - lastOutputTimeMs
                    outputStarvationEvents++
                    Log.w(TAG, "Decoder stall detected (${starvationMs}ms no output), recreating")
                    onDecoderRecoveryRequested("stall_timeout")
                    val config = getConfig()
                    releaseCodec("stall_timeout")
                    if (config != null) {
                        if (initMediaCodec(config, reason = "stall_recovery")) {
                            decoderStallRecoveries++
                        }
                    } else {
                        Log.w(TAG, "Decoder stall recovery skipped: no cached config available")
                    }
                }
            }

            val frame = try {
                frameQueue.poll(30, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            }

            if (frame == null) continue

            // Detect or re-detect source codec from NAL bytes.
            // Re-detection handles stream restarts (e.g. after preview toggle).
            if (sourceCodec == null || state == DecoderState.WAITING_FOR_PARAMS) {
                val detected = NalInspector.detectCodec(frame.nalBytes)
                if (detected != null) {
                    if (sourceCodec == null) {
                        sourceCodec = detected
                        // Commit any speculative param sets captured before detection.
                        if (specSps != null) cachedSps = specSps
                        if (specPps != null) cachedPps = specPps
                        if (specVps != null) cachedVps = specVps
                        specSps = null
                        specPps = null
                        specVps = null
                        Log.i(TAG, "Source codec detected: $detected (${currentWidth}x${currentHeight})")
                    } else if (detected != sourceCodec) {
                        // Codec changed — clear stale cached param sets.
                        cachedVps = null
                        cachedSps = null
                        cachedPps = null
                        specVps = null
                        specSps = null
                        specPps = null
                        sourceCodec = detected
                        Log.i(TAG, "Source codec changed to: $detected (${currentWidth}x${currentHeight})")
                    }
                }
            }


            // Scan the whole frame for parameter sets.
            // Important: one h12 payload can contain multiple NALs (e.g. VPS+SPS+PPS+IDR).
            var parameterSetSeen = false
            when (sourceCodec) {
                SourceCodec.H264 -> {
                    val sps = NalInspector.extractNalByKind(frame.nalBytes, NalKind.H264_SPS)
                    if (sps != null) {
                        parameterSetSeen = true
                        if (!sps.contentEquals(cachedSps)) {
                            cachedSps = sps
                            Log.d(TAG, "Cached H.264 SPS (${sps.size} bytes)")
                        }
                    }
                    val pps = NalInspector.extractNalByKind(frame.nalBytes, NalKind.H264_PPS)
                    if (pps != null) {
                        if (!pps.contentEquals(cachedPps)) {
                            cachedPps = pps
                            Log.d(TAG, "Cached H.264 PPS (${pps.size} bytes)")
                        }
                    }
                }
                SourceCodec.H265 -> {
                    val vps = NalInspector.extractNalByKind(frame.nalBytes, NalKind.H265_VPS)
                    if (vps != null) {
                        parameterSetSeen = true
                        if (!vps.contentEquals(cachedVps)) {
                            cachedVps = vps
                            Log.d(TAG, "Cached H.265 VPS (${vps.size} bytes)")
                        }
                    }
                    val sps = NalInspector.extractNalByKind(frame.nalBytes, NalKind.H265_SPS)
                    if (sps != null) {
                        if (!sps.contentEquals(cachedSps)) {
                            cachedSps = sps
                            Log.d(TAG, "Cached H.265 SPS (${sps.size} bytes)")
                        }
                    }
                    val pps = NalInspector.extractNalByKind(frame.nalBytes, NalKind.H265_PPS)
                    if (pps != null) {
                        if (!pps.contentEquals(cachedPps)) {
                            cachedPps = pps
                            Log.d(TAG, "Cached H.265 PPS (${pps.size} bytes)")
                        }
                    }
                }
                null -> {
                    // Before codec detection settles, cache into speculative fields
                    // to avoid mixing H.264 and H.265 param sets in shared caches.
                    NalInspector.extractNalByKind(frame.nalBytes, NalKind.H264_SPS)?.let {
                        parameterSetSeen = true
                        if (!it.contentEquals(specSps)) {
                            specSps = it
                            Log.d(TAG, "Speculative H.264 SPS (${it.size} bytes)")
                        }
                    }
                    NalInspector.extractNalByKind(frame.nalBytes, NalKind.H264_PPS)?.let {
                        if (!it.contentEquals(specPps)) {
                            specPps = it
                            Log.d(TAG, "Speculative H.264 PPS (${it.size} bytes)")
                        }
                    }
                    NalInspector.extractNalByKind(frame.nalBytes, NalKind.H265_VPS)?.let {
                        parameterSetSeen = true
                        if (!it.contentEquals(specVps)) {
                            specVps = it
                            Log.d(TAG, "Speculative H.265 VPS (${it.size} bytes)")
                        }
                    }
                    NalInspector.extractNalByKind(frame.nalBytes, NalKind.H265_SPS)?.let {
                        if (!it.contentEquals(specSps)) {
                            specSps = it
                            Log.d(TAG, "Speculative H.265 SPS (${it.size} bytes)")
                        }
                    }
                    NalInspector.extractNalByKind(frame.nalBytes, NalKind.H265_PPS)?.let {
                        if (!it.contentEquals(specPps)) {
                            specPps = it
                            Log.d(TAG, "Speculative H.265 PPS (${it.size} bytes)")
                        }
                    }
                }
            }
            if (parameterSetSeen) {
                onParameterSetsSeen()
            }

            // Check if we have all required param sets to initialize decoder.
            if (state == DecoderState.WAITING_FOR_PARAMS) {
                val ready = when (sourceCodec) {
                    SourceCodec.H264 -> cachedSps != null && cachedPps != null
                    SourceCodec.H265 -> cachedVps != null && cachedSps != null && cachedPps != null
                    else -> false
                }
                if (ready) {
                    val config = getConfig()
                    if (config != null) {
                        Log.i(TAG, "All param sets received, initializing decoder " +
                            "(${config.codec}, ${config.width}x${config.height})")
                        if (initMediaCodec(config, reason = "param_sets_ready")) {
                            state = DecoderState.READY
                        } else {
                            state = DecoderState.FAILED
                            Log.e(TAG, "Decoder initialization failed")
                        }
                    }
                }
            }

            // Feed frame to decoder if ready.
            if (state == DecoderState.READY && codecInitialized) {
                lastInputTimeMs = System.currentTimeMillis()
                feedToCodec(frame)
            }
        }
    }

    /**
     * Initialize MediaCodec with the given [config].
     *
     * Ports the official app's `HardDecoder.init()` + `setDefaultConfig()` behavior.
     */
    private fun initMediaCodec(config: DecoderConfig, reason: String): Boolean {
        return try {
            val mime = when (config.codec) {
                SourceCodec.H264 -> "video/avc"
                SourceCodec.H265 -> "video/hevc"
            }

            Log.i(TAG, "MediaCodec init requested reason=$reason mime=$mime ${config.width}x${config.height} queueDepth=${frameQueue.size}")
            val format = MediaFormat.createVideoFormat(mime, config.width, config.height)

            // Set CSDB (codec-specific data) based on codec.
            when (config.codec) {
                SourceCodec.H264 -> {
                    if (config.sps != null) {
                        format.setByteBuffer("csd-0", ByteBuffer.wrap(config.sps))
                    }
                    if (config.pps != null) {
                        format.setByteBuffer("csd-1", ByteBuffer.wrap(config.pps))
                    }
                }
                SourceCodec.H265 -> {
                    // H.265: csd-0 = vps + sps + pps concatenated blob.
                    if (config.vps != null && config.sps != null && config.pps != null) {
                        val vpsSpsPps = NalInspector.concatVpsSpsPps(
                            config.vps, config.sps, config.pps
                        )
                        format.setByteBuffer("csd-0", ByteBuffer.wrap(vpsSpsPps))
                    }
                }
            }

            // Apply low-latency vendor keys (copied from official app HardDecoder.setDefaultConfig()).
            setLowLatencyConfig(format)

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, outputSurface, null, 0)
                start()
            }

            codecInitialized = true
            lastOutputTimeMs = System.currentTimeMillis()
            decoderInitCount++
            if (reason != "param_sets_ready") {
                decoderReinitCount++
            }
            lastCodecInitReason = reason
            Log.i(TAG, "MediaCodec initialized: reason=$reason mime=$mime ${config.width}x${config.height} init_count=$decoderInitCount reinit_count=$decoderReinitCount")
            onDecoderInitialized()
            true
        } catch (e: Exception) {
            Log.e(TAG, "MediaCodec init failed: reason=$reason", e)
            codecInitialized = false
            lastCodecInitReason = "failed:$reason"
            false
        }
    }

    /**
     * Apply low-latency vendor keys to the MediaFormat.
     * Copied verbatim from official app `HardDecoder.setDefaultConfig()`.
     */
    private fun setLowLatencyConfig(format: MediaFormat) {
        try { format.setInteger("vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1) } catch (_: Exception) {}
        try { format.setInteger("vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy", -1) } catch (_: Exception) {}
        try { format.setInteger("vendor.qti-ext-dec-picture-order.enable", 1) } catch (_: Exception) {}
        try { format.setInteger("vendor.qti-ext-dec-low-latency.enable", 1) } catch (_: Exception) {}
        try { format.setInteger("vendor.rtc-ext-dec-low-latency.enable", 1) } catch (_: Exception) {}
        try { format.setInteger("vendor.low-latency.enable", 1) } catch (_: Exception) {}
        try { format.setInteger("vdec-lowlatency", 1) } catch (_: Exception) {}
        try { format.setInteger("level", 512) } catch (_: Exception) {}
        try { format.setInteger("priority", 0) } catch (_: Exception) {}
        try { format.setInteger("bitrate-mode", 0) } catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                if (format.containsKey("low-latency")) {
                    format.setInteger("low-latency", 1)
                }
            } catch (_: Exception) {}
        }
    }

    /**
     * Feed an h12 frame to the MediaCodec decoder.
     */
    private fun feedToCodec(frame: H12Frame) {
        val c = codec ?: return

        try {
            val index = c.dequeueInputBuffer(0)
            if (index >= 0) {
                val inputBuf = c.getInputBuffer(index)
                inputBuf?.clear()
                inputBuf?.put(frame.nalBytes)
                c.queueInputBuffer(
                    index,
                    0,
                    frame.nalBytes.size,
                    frame.receivedAtNs / 1000, // Convert ns to us
                    0
                )
            }

            // Drain output.
            drainOutput(c)
        } catch (e: Exception) {
            Log.e(TAG, "Feed to codec failed", e)
        }
    }

    /**
     * Drain decoder output buffers.
     */
    private fun drainOutput(codec: MediaCodec) {
        var info = MediaCodec.BufferInfo()
        while (true) {
            val status = codec.dequeueOutputBuffer(info, 0)
            when {
                status == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                    // Output buffers changed — ignore for Surface output.
                }
                status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    Log.d(TAG, "Output format changed: ${codec.outputFormat}")
                }
                status >= 0 -> {
                    codec.releaseOutputBuffer(status, true) // render to Surface
                    lastOutputTimeMs = System.currentTimeMillis()
                    framesDecoded++
                }
                status == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    break
                }
                else -> {
                    Log.w(TAG, "Unexpected decoder status: $status")
                    break
                }
            }
        }
    }

    /** Release the MediaCodec. */
    private fun releaseCodec(reason: String) {
        val hadCodec = codec != null || codecInitialized
        if (hadCodec) {
            Log.i(TAG, "MediaCodec release requested reason=$reason queueDepth=${frameQueue.size} decoded=$framesDecoded")
        }
        try {
            codec?.stop()
        } catch (_: Exception) {}
        try {
            codec?.release()
        } catch (_: Exception) {}
        codec = null
        codecInitialized = false
        if (hadCodec) {
            codecReleaseCount++
            lastCodecReleaseReason = reason
        }
    }

    /**
     * Get the current decoder configuration (for watchdog reinit).
     */
    fun getConfig(): DecoderConfig? {
        return if (sourceCodec != null && currentWidth > 0 && currentHeight > 0) {
            DecoderConfig(
                codec = sourceCodec!!,
                width = currentWidth,
                height = currentHeight,
                sps = cachedSps,
                pps = cachedPps,
                vps = cachedVps,
            )
        } else {
            null
        }
    }

    /** Current state. */
    fun getState(): DecoderState = state

    /**
     * Stats snapshot.
     */
    data class Stats(
        val state: DecoderState,
        val sourceCodec: SourceCodec?,
        val width: Int,
        val height: Int,
        val framesQueued: Long,
        val framesDropped: Long,
        val framesDecoded: Long,
        val decoderInitCount: Long,
        val decoderStallRecoveries: Long,
        val decoderReinitCount: Long,
        val codecReleaseCount: Long,
        val queueOverflowEvents: Long,
        val outputStarvationEvents: Long,
        val queueDepth: Int,
        val codecInitialized: Boolean,
        val lastCodecInitReason: String?,
        val lastCodecReleaseReason: String?,
    )

    fun stats(): Stats {
        return Stats(
            state = state,
            sourceCodec = sourceCodec,
            width = currentWidth,
            height = currentHeight,
            framesQueued = framesQueued,
            framesDropped = framesDropped,
            framesDecoded = framesDecoded,
            decoderInitCount = decoderInitCount,
            decoderStallRecoveries = decoderStallRecoveries,
            decoderReinitCount = decoderReinitCount,
            codecReleaseCount = codecReleaseCount,
            queueOverflowEvents = queueOverflowEvents,
            outputStarvationEvents = outputStarvationEvents,
            queueDepth = frameQueue.size,
            codecInitialized = codecInitialized,
            lastCodecInitReason = lastCodecInitReason,
            lastCodecReleaseReason = lastCodecReleaseReason,
        )
    }
}
