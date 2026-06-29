package com.atomlink.aoabridge.video

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue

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

    // Stats
    @Volatile private var framesQueued = 0L
    @Volatile private var framesDropped = 0L
    @Volatile private var framesDecoded = 0L
    @Volatile private var decoderInitCount = 0L
    @Volatile private var decoderStallRecoveries = 0L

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
        Log.i(TAG, "Decoder controller started")
    }

    /**
     * Stop the decoder controller and release resources.
     */
    fun stop() {
        running = false
        releaseCodec()
        consumerThread?.interrupt()
        consumerThread = null
        frameQueue.clear()
        state = DecoderState.IDLE
        Log.i(TAG, "Decoder controller stopped")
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

        // Backpressure: drop oldest if full.
        if (frameQueue.size >= MAX_QUEUE_SIZE) {
            var drained = 0
            while (frameQueue.size > DRAIN_THRESHOLD && drained < (MAX_QUEUE_SIZE - DRAIN_THRESHOLD)) {
                frameQueue.poll()
                drained++
                framesDropped++
            }
        }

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
                    Log.w(TAG, "Decoder stall detected (${now - lastOutputTimeMs}ms no output), recreating")
                    val config = getConfig()
                    releaseCodec()
                    if (config != null) {
                        initMediaCodec(config)
                        decoderStallRecoveries++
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
            when (sourceCodec) {
                SourceCodec.H264 -> {
                    val sps = NalInspector.extractNalByKind(frame.nalBytes, NalKind.H264_SPS)
                    if (sps != null && !sps.contentEquals(cachedSps)) {
                        cachedSps = sps
                        Log.d(TAG, "Cached H.264 SPS (${sps.size} bytes)")
                    }
                    val pps = NalInspector.extractNalByKind(frame.nalBytes, NalKind.H264_PPS)
                    if (pps != null && !pps.contentEquals(cachedPps)) {
                        cachedPps = pps
                        Log.d(TAG, "Cached H.264 PPS (${pps.size} bytes)")
                    }
                }
                SourceCodec.H265 -> {
                    val vps = NalInspector.extractNalByKind(frame.nalBytes, NalKind.H265_VPS)
                    if (vps != null && !vps.contentEquals(cachedVps)) {
                        cachedVps = vps
                        Log.d(TAG, "Cached H.265 VPS (${vps.size} bytes)")
                    }
                    val sps = NalInspector.extractNalByKind(frame.nalBytes, NalKind.H265_SPS)
                    if (sps != null && !sps.contentEquals(cachedSps)) {
                        cachedSps = sps
                        Log.d(TAG, "Cached H.265 SPS (${sps.size} bytes)")
                    }
                    val pps = NalInspector.extractNalByKind(frame.nalBytes, NalKind.H265_PPS)
                    if (pps != null && !pps.contentEquals(cachedPps)) {
                        cachedPps = pps
                        Log.d(TAG, "Cached H.265 PPS (${pps.size} bytes)")
                    }
                }
                null -> {
                    // Before codec detection settles, cache into speculative fields
                    // to avoid mixing H.264 and H.265 param sets in shared caches.
                    NalInspector.extractNalByKind(frame.nalBytes, NalKind.H264_SPS)?.let {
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
                        if (initMediaCodec(config)) {
                            state = DecoderState.READY
                            decoderInitCount++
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
    private fun initMediaCodec(config: DecoderConfig): Boolean {
        return try {
            val mime = when (config.codec) {
                SourceCodec.H264 -> "video/avc"
                SourceCodec.H265 -> "video/hevc"
            }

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
            Log.i(TAG, "MediaCodec initialized: $mime ${config.width}x${config.height}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "MediaCodec init failed", e)
            codecInitialized = false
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
    private fun releaseCodec() {
        try {
            codec?.stop()
        } catch (_: Exception) {}
        try {
            codec?.release()
        } catch (_: Exception) {}
        codec = null
        codecInitialized = false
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
        val queueDepth: Int,
        val codecInitialized: Boolean,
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
            queueDepth = frameQueue.size,
            codecInitialized = codecInitialized,
        )
    }
}
