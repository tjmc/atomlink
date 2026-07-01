package com.atomlink.aoabridge.video

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log

/**
 * Central owner for the phone-side video pipeline.
 *
 * Full pipeline:
 *   USB type=0x06 → h12 parser → decoder (H.264/H.265) →
 *   EGL relay → encoder (H.264) → RTSP/RTP → QGC
 */
class PhoneVideoController(
    private val context: Context,
    private val txQueue: UsbTxQueue,
    private val onStatus: (state: String, text: String, rtspUri: String?) -> Unit,
) {

    companion object {
        private const val TAG = "PhoneVideoController"
        private const val H12_LONG_INTERVAL_WARN_MS = 150L
        // Official app behavior (confirmed by capture + runtime observation):
        // request IDR only at startup, retrying every ~1s until the stream starts
        // flowing, then STOP. No IDR during steady streaming, none per-gap. The
        // steady/aggressive IDR paths forced needless source keyframes and made
        // tearing worse during motion.
        private const val STARTUP_IDR_INTERVAL_MS = 1000L
        private const val STARTUP_IDR_MAX_ATTEMPTS = 15
        // Reader-thread stall threshold: onAoAVideoPayload runs on the USB reader
        // thread, so time spent here directly gates USB RX. Warn above this.
        private const val RX_HANDLER_WARN_MS = 40L
        // Recovery keyframe: after a source gap, once the stream resumes cleanly
        // for this many consecutive frames (so the decoded surface is clean, not
        // mid-corruption), force ONE encoder sync frame so QGC gets a clean
        // recovery point instead of waiting up to the encoder GOP (~1s). Keying
        // off "N clean frames" avoids the broken h12 keyframe flag (offset 11).
        private const val SYNC_RECOVERY_CLEAN_FRAMES = 3
        private const val SYNC_RECOVERY_MIN_INTERVAL_MS = 500L
    }

    @Volatile private var started = false
    @Volatile private var pipelineReady = false  // true after encoder+relay initialized
    @Volatile private var pipelineInitInProgress = false
    @Volatile private var pipelineInitFailed = false

    // ── Sub-components ──
    private var bootstrapper: PreviewBootstrapper? = null
    private var h12Assembler: H12FrameAssembler? = null
    private var decoderController: DecoderController? = null
    private var glRelay: GlFrameRelay? = null
    private var encoderController: EncoderController? = null
    private var rtspServer: RtspServer? = null

    // Dimensions from first h12 frame (used for deferred init).
    @Volatile private var streamWidth = 0
    @Volatile private var streamHeight = 0

    // ── Stats ──
    @Volatile private var totalVideoBytesReceived = 0L
    @Volatile private var lastLoggedStatsTime = 0L
    @Volatile private var lastH12Sequence = -1
    @Volatile private var h12SequenceGapEvents = 0L
    @Volatile private var h12FramesMissingEstimate = 0L
    @Volatile private var lastH12FrameAtNs = 0L
    @Volatile private var h12MaxInterFrameGapMs = 0L
    @Volatile private var h12LongInterFrameGaps = 0L
    @Volatile private var sourceIdrRequests = 0L

    // ── Recovery keyframe (transcode-specific: force encoder IDR after loss) ──
    @Volatile private var pendingSyncAfterGap = false
    @Volatile private var cleanFramesSinceGap = 0
    @Volatile private var lastRecoverySyncMs = 0L
    @Volatile private var recoverySyncRequests = 0L

    // ── USB RX-side health (reader thread) ──
    // Distinguishes "drone didn't send" (large inter-call gap, small handler time)
    // from "we blocked RX" (large handler time).
    @Volatile private var lastRxCallAtNs = 0L
    @Volatile private var rxCalls = 0L
    @Volatile private var rxMaxInterCallGapMs = 0L
    @Volatile private var rxMaxHandlerMs = 0L
    @Volatile private var rxLongHandlerEvents = 0L

    // ── Startup source-IDR retry loop (mirrors official requestIdrJob) ──
    private var idrLoopThread: Thread? = null
    @Volatile private var idrLoopRunning = false

    /**
     * Start the video pipeline.
     * Called when the USB accessory is opened.
     */
    fun start() {
        if (started) {
            Log.w(TAG, "start() called but already started — ignoring")
            return
        }
        started = true
        totalVideoBytesReceived = 0L
        lastLoggedStatsTime = 0L
        lastH12Sequence = -1
        h12SequenceGapEvents = 0L
        h12FramesMissingEstimate = 0L
        lastH12FrameAtNs = 0L
        h12MaxInterFrameGapMs = 0L
        h12LongInterFrameGaps = 0L
        sourceIdrRequests = 0L
        pendingSyncAfterGap = false
        cleanFramesSinceGap = 0
        lastRecoverySyncMs = 0L
        recoverySyncRequests = 0L
        lastRxCallAtNs = 0L
        rxCalls = 0L
        rxMaxInterCallGapMs = 0L
        rxMaxHandlerMs = 0L
        rxLongHandlerEvents = 0L
        Log.i(TAG, "Video controller starting")
        onStatus("video_starting", "Video pipeline starting", null)

        // 1. Initialize h12 parser.
        h12Assembler = H12FrameAssembler(onFrame = ::onH12Frame)

        // 2. Initialize RTSP server.
        rtspServer = RtspServer(port = 8554, onAccessUnit = { _ ->
            // No-op — encoder routes via feedAccessUnit() directly.
        }, onClientCountChanged = { count ->
            Log.d(TAG, "RTSP client count: $count")
        })
        rtspServer?.start()

        // 3. Decoder controller is NOT started yet — wait for first h12 frame
        //    to get actual stream dimensions before creating encoder + GL relay.

        // 4. Bootstrap preview — request H.265 source; phone transcodes to H.264 for RTSP.
        bootstrapper = PreviewBootstrapper(txQueue)
        bootstrapper?.bootstrap(preferH265 = true)

        // Retry IDR until the stream starts flowing (handles a lost bootstrap
        // IDR), then stop — exactly like the official app's startup loop.
        startStartupIdrLoop()

        Log.i(TAG, "Video controller started, waiting for stream dimensions")
        onStatus("video_waiting", "Waiting for video stream", null)
    }

    /**
     * Stop the video pipeline and release resources.
     * Called on accessory disconnect or bridge shutdown.
     */
    fun stop() {
        if (!started) return
        started = false
        pipelineReady = false
        pipelineInitInProgress = false
        pipelineInitFailed = false
        streamWidth = 0
        streamHeight = 0
        lastH12Sequence = -1
        lastH12FrameAtNs = 0L
        Log.i(TAG, "Video controller stopping")

        stopStartupIdrLoop()

        // Stop in reverse order of creation.
        decoderController?.stop()
        decoderController = null

        glRelay?.stop()
        glRelay = null

        encoderController?.stop()
        encoderController = null

        rtspServer?.stop()
        rtspServer = null

        h12Assembler?.reset()
        h12Assembler = null
        bootstrapper = null

        onStatus("video_stopped", "Video pipeline stopped", null)
    }

    /**
     * Feed an AoA type=0x06 video payload into the pipeline.
     * Called from the USB reader loop.
     */
    fun onAoAVideoPayload(payload: ByteArray) {
        if (!started) return

        // RX-side health: this runs synchronously on the USB reader thread
        // (h12 parse → decoder queue). A large gap since the previous call with a
        // small handler time means the source/USB isn't delivering; a large
        // handler time means we are stalling the reader thread and can drop RX.
        val enterNs = System.nanoTime()
        if (lastRxCallAtNs != 0L) {
            val gapMs = (enterNs - lastRxCallAtNs) / 1_000_000L
            if (gapMs > rxMaxInterCallGapMs) rxMaxInterCallGapMs = gapMs
        }
        rxCalls++

        totalVideoBytesReceived += payload.size
        h12Assembler?.feed(payload)

        val handlerMs = (System.nanoTime() - enterNs) / 1_000_000L
        if (handlerMs > rxMaxHandlerMs) rxMaxHandlerMs = handlerMs
        if (handlerMs >= RX_HANDLER_WARN_MS) {
            rxLongHandlerEvents++
            Log.w(TAG, "RX handler stall: ${handlerMs}ms (reader thread blocked; may drop USB RX)")
        }
        lastRxCallAtNs = System.nanoTime()

        // Periodic stats logging (every 5 seconds).
        val now = System.currentTimeMillis()
        if (now - lastLoggedStatsTime > 5000) {
            lastLoggedStatsTime = now
            val h12s = h12Assembler?.stats()
            val decs = decoderController?.stats()
            val encs = encoderController?.stats()
            val wifi = getWifiLinkMetrics()
            val encAvgMs = encs?.latencyAvgMs?.let { String.format("%.1f", it) } ?: "-"
            val encMaxMs = encs?.latencyMaxMs?.let { String.format("%.1f", it) } ?: "-"
            Log.d(TAG, "Video stats: bytes_in=$totalVideoBytesReceived " +
                "h12_frames=${h12s?.framesParsed ?: 0} " +
                "h12_errors=${h12s?.parseErrors ?: 0} " +
                "h12_resyncs=${h12s?.resyncs ?: 0} " +
                "h12_no_marker_discards=${h12s?.noMarkerDiscards ?: 0} " +
                "h12_no_marker_bytes=${h12s?.noMarkerBytesDiscarded ?: 0} " +
                "h12_gap_events=$h12SequenceGapEvents " +
                "h12_missing=$h12FramesMissingEstimate " +
                "h12_max_interval_ms=$h12MaxInterFrameGapMs " +
                "h12_long_intervals=$h12LongInterFrameGaps " +
                "source_idr_requests=$sourceIdrRequests " +
                "recovery_syncs=$recoverySyncRequests " +
                "rx_calls=$rxCalls " +
                "rx_max_intercall_ms=$rxMaxInterCallGapMs " +
                "rx_max_handler_ms=$rxMaxHandlerMs " +
                "rx_long_handler_events=$rxLongHandlerEvents " +
                "decoder_state=${decs?.state ?: "idle"} " +
                "decoder_codec=${decs?.sourceCodec ?: "unknown"} " +
                "decoder_depth=${decs?.queueDepth ?: 0} " +
                "decoder_dropped=${decs?.framesDropped ?: 0} " +
                "decoder_decoded=${decs?.framesDecoded ?: 0} " +
                "encoder_aus=${encs?.accessUnitsEmitted ?: 0} " +
                "encoder_keyframes=${encs?.keyframesEmitted ?: 0} " +
                "encoder_latency_avg_ms=$encAvgMs " +
                "encoder_latency_max_ms=$encMaxMs " +
                "usbq_depth=${txQueue.size} " +
                "usbq_dropped=${txQueue.dropped} " +
                "wifi_rssi_dbm=${wifi.rssiDbm ?: -127} " +
                "wifi_link_mbps=${wifi.linkSpeedMbps ?: 0}")
        }
    }

    /**
     * Callback from H12FrameAssembler when a complete frame is parsed.
     *
     * On first frame with valid dimensions, initializes encoder + GL relay
     * with the correct resolution (deferred initialization).
     */
    private fun onH12Frame(frame: H12Frame) {
        recordInputFrame(frame)

        // Deferred pipeline initialization on first frame with dimensions.
        if (!pipelineReady && !pipelineInitInProgress && !pipelineInitFailed && frame.width > 0 && frame.height > 0) {
            pipelineInitInProgress = true
            streamWidth = frame.width
            streamHeight = frame.height
            Log.i(TAG, "Stream dimensions: ${frame.width}x${frame.height}, initializing pipeline")
            val ok = try {
                initPipeline(frame.width, frame.height)
            } finally {
                pipelineInitInProgress = false
            }
            if (!ok) {
                pipelineInitFailed = true
                Log.e(TAG, "Pipeline initialization failed")
                onStatus("video_error", "Pipeline init failed (${frame.width}x${frame.height})", null)
                return
            }
            pipelineReady = true
            val phoneIp = getPhoneIpAddress()
            val rtspUri = "rtsp://$phoneIp:8554/atom2"
            Log.i(TAG, "Video pipeline ready: $rtspUri")
            onStatus("video_streaming", "RTSP: $rtspUri", rtspUri)
        }

        // Feed to decoder controller's input queue.
        decoderController?.queueFrame(frame)
    }

    /**
     * Initialize encoder + GL relay + decoder with [width]x[height].
     */
    private fun initPipeline(width: Int, height: Int): Boolean {
        // Ensure even dimensions for encoder.
        val w = if (width % 2 == 0) width else width - 1
        val h = if (height % 2 == 0) height else height - 1

        // Clean up any partial prior state before init.
        decoderController?.stop()
        decoderController = null
        glRelay?.stop()
        glRelay = null
        encoderController?.stop()
        encoderController = null

        // Initialize encoder (creates input surface for GL relay).
        encoderController = EncoderController(
            width = w,
            height = h,
            onAccessUnit = { au ->
                rtspServer?.feedAccessUnit(au)
            }
        )
        val encoderSurface = encoderController?.start()
        if (encoderSurface == null) {
            Log.e(TAG, "Encoder failed to start")
            encoderController?.stop()
            encoderController = null
            return false
        }

        // Initialize GL relay (decoder output → encoder input).
        glRelay = GlFrameRelay(w, h)
        val decoderSurface = glRelay?.start(encoderSurface)
        if (decoderSurface == null) {
            Log.e(TAG, "GL relay failed to start")
            glRelay?.stop()
            glRelay = null
            encoderController?.stop()
            encoderController = null
            return false
        }

        // Initialize decoder controller.
        decoderController = DecoderController(outputSurface = decoderSurface)
        decoderController?.start()

        // Wire RTSP server to encoder for SDP + sync-frame.
        rtspServer?.setEncoder(encoderController!!)

        Log.i(TAG, "Pipeline initialized: ${w}x${h}")
        return true
    }

    /**
     * Return the RTSP URI for clients to connect to.
     */
    fun getRtspUri(): String {
        val phoneIp = getPhoneIpAddress()
        return "rtsp://$phoneIp:8554/atom2"
    }

    private fun recordInputFrame(frame: H12Frame) {
        if (lastH12FrameAtNs != 0L) {
            val intervalMs = (frame.receivedAtNs - lastH12FrameAtNs) / 1_000_000L
            if (intervalMs > h12MaxInterFrameGapMs) {
                h12MaxInterFrameGapMs = intervalMs
            }
            if (intervalMs >= H12_LONG_INTERVAL_WARN_MS) {
                h12LongInterFrameGaps++
                // Diagnostics only — no IDR here. The official app does not
                // request an IDR per interval spike (IDR is startup-only).
                Log.w(TAG, "H12 input interval spike: ${intervalMs}ms seq=${frame.sequence} intra=${frame.intraFlag}")
            }
        }
        if (lastH12Sequence >= 0) {
            val gap = if (frame.sequence >= lastH12Sequence) {
                frame.sequence - lastH12Sequence - 1
            } else {
                (65536 - lastH12Sequence) + frame.sequence - 1
            }
            if (gap > 0) {
                h12SequenceGapEvents++
                h12FramesMissingEstimate += gap.toLong()
                // No source IDR (official app is startup-only). Instead, arm a
                // recovery sync-frame: once the stream resumes cleanly we force
                // our H264 encoder to emit a keyframe so QGC recovers fast
                // (transcode-specific — see LOCAL_QGC_VIDEO_CPU_HANDOFF.md).
                Log.w(TAG, "H12 sequence gap: last=$lastH12Sequence current=${frame.sequence} missing=$gap intra=${frame.intraFlag}")
                pendingSyncAfterGap = true
                cleanFramesSinceGap = 0
            } else if (pendingSyncAfterGap) {
                // gap == 0: stream is flowing again. Wait a few clean frames so
                // the decoded surface is clean before forcing the keyframe,
                // otherwise we'd re-encode corruption into a "clean" IDR.
                cleanFramesSinceGap++
                if (cleanFramesSinceGap >= SYNC_RECOVERY_CLEAN_FRAMES) {
                    pendingSyncAfterGap = false
                    requestRecoverySyncFrame()
                }
            }
        }
        lastH12Sequence = frame.sequence
        lastH12FrameAtNs = frame.receivedAtNs
    }

    /**
     * Force the H264 encoder to emit a keyframe after source loss has subsided,
     * throttled so a burst of gaps can't spam sync-frame requests. Gives QGC a
     * clean recovery point instead of waiting for the periodic encoder GOP.
     */
    private fun requestRecoverySyncFrame() {
        if (!pipelineReady) return
        val now = System.currentTimeMillis()
        if (now - lastRecoverySyncMs < SYNC_RECOVERY_MIN_INTERVAL_MS) return
        lastRecoverySyncMs = now
        encoderController?.requestSyncFrame()
        recoverySyncRequests++
        Log.i(TAG, "Recovery keyframe requested after source gap")
    }

    /**
     * Start the startup source-IDR retry loop.
     *
     * Mirrors the official app's `VideoFragment.requestIdrJob`: request IDR
     * every ~1s ONLY until the stream starts flowing (first h12 frame parsed),
     * then stop. The official app sends no IDR during steady streaming
     * (confirmed: 0 IDR across an 89s capture, and none observed at runtime
     * except at first connect). Bounded by [STARTUP_IDR_MAX_ATTEMPTS] so a
     * never-flowing stream can't spam IDR requests.
     */
    private fun startStartupIdrLoop() {
        if (idrLoopRunning) return
        idrLoopRunning = true
        val thread = Thread {
            Log.i(TAG, "Startup IDR retry loop started")
            var attempts = 0
            while (idrLoopRunning && started && lastH12Sequence < 0 && attempts < STARTUP_IDR_MAX_ATTEMPTS) {
                try {
                    Thread.sleep(STARTUP_IDR_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                // Stream started flowing — stop for good (no steady-state IDR).
                if (!idrLoopRunning || !started || lastH12Sequence >= 0) break
                attempts++
                if (bootstrapper?.requestIdr(source = "video_idr_startup") == true) {
                    sourceIdrRequests++
                }
            }
            Log.i(TAG, "Startup IDR retry loop stopped (attempts=$attempts, streaming=${lastH12Sequence >= 0})")
        }
        thread.name = "video-idr-startup"
        thread.isDaemon = true
        idrLoopThread = thread
        thread.start()
    }

    private fun stopStartupIdrLoop() {
        idrLoopRunning = false
        idrLoopThread?.interrupt()
        idrLoopThread = null
    }

    private data class WifiLinkMetrics(
        val rssiDbm: Int?,
        val linkSpeedMbps: Int?,
    )

    /**
     * Get the phone's current WiFi IP address.
     */
    private fun getPhoneIpAddress(): String {
        return try {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            val ipInt = wm?.connectionInfo?.getIpAddress() ?: 0
            if (ipInt > 0) {
                String.format("%d.%d.%d.%d",
                    (ipInt and 0xFF),
                    (ipInt shr 8 and 0xFF),
                    (ipInt shr 16 and 0xFF),
                    (ipInt shr 24 and 0xFF))
            } else {
                "0.0.0.0"
            }
        } catch (e: Exception) {
            "0.0.0.0"
        }
    }

    private fun getWifiLinkMetrics(): WifiLinkMetrics {
        return try {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            val info = wm?.connectionInfo
            WifiLinkMetrics(
                rssiDbm = info?.rssi,
                linkSpeedMbps = info?.linkSpeed,
            )
        } catch (_: Exception) {
            WifiLinkMetrics(rssiDbm = null, linkSpeedMbps = null)
        }
    }

    /**
     * Combined stats snapshot for UI/logging.
     */
    data class FullStats(
        val totalVideoBytes: Long,
        val h12Stats: H12FrameAssembler.Stats?,
        val decoderStats: DecoderController.Stats?,
        val encoderStats: EncoderController.Stats?,
        val glFramesRendered: Long,
        val rtspUri: String,
    )

    fun fullStats(): FullStats {
        return FullStats(
            totalVideoBytes = totalVideoBytesReceived,
            h12Stats = h12Assembler?.stats(),
            decoderStats = decoderController?.stats(),
            encoderStats = encoderController?.stats(),
            glFramesRendered = glRelay?.framesRendered ?: 0L,
            rtspUri = getRtspUri(),
        )
    }
}
