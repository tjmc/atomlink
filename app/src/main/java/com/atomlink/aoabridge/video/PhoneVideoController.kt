package com.atomlink.aoabridge.video

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import android.view.Surface
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Central owner for the phone-side video pipeline.
 *
 * Two pipeline modes:
 *
 * **Passthrough** (source = H.264):
 *   USB type=0x06 → h12 parser → H264PassthroughController → RTP → QGC
 *   No decode/re-encode. Eliminates transcode latency and quality loss.
 *
 * **Transcode** (source = H.265, or fallback):
 *   USB type=0x06 → h12 parser → decoder (H.264/H.265) →
 *   EGL relay → { encoder (H.264) → RTSP/RTP → QGC ,
 *                 in-app SurfaceView preview }
 *
 * The decoder + GL relay path always runs for in-app preview. In passthrough
 * mode, RTSP uses the source H.264 directly instead of the re-encoded stream.
 */
class PhoneVideoController(
    private val context: Context,
    private val txQueue: UsbTxQueue,
    private val onStatus: (state: String, text: String, rtspUri: String?) -> Unit,
) {

    companion object {
        private const val TAG = "PhoneVideoController"
        private const val H12_LONG_INTERVAL_WARN_MS = 150L
        // VideoIdrCoordinator owns bootstrap/recovery IDR retries. Patch 2
        // wired bootstrap exits on parameter-set arrival and decoder init.
        // Patch 3 added decoder-watchdog-triggered recovery retries. Patch 4
        // added remote recovery retries on H12/source frame loss. Patch 5
        // adds a 2-shot immediate USB reconnect/session-restart burst as an
        // Atom 2 approximation of the stock app's link-switch burst.
        private const val STARTUP_IDR_INTERVAL_MS = 1000L
        private const val STARTUP_IDR_MAX_ATTEMPTS = 15
        // Reader-thread stall threshold: onAoAVideoPayload runs on the USB reader
        // thread, so time spent here directly gates USB RX. Warn above this.
        // With the videoInQueue decoupling, onAoAVideoPayload only enqueues,
        // so anything above this threshold should be treated as pathological
        // (GC pause, monitor contention, etc.) — the actual h12/decoder work
        // now runs on the videoInWorker thread and is bounded there.
        private const val RX_HANDLER_WARN_MS = 40L
        // Video-in worker-thread stall threshold: h12 parse + downstream
        // dispatch used to run on the reader thread and produced 40–90 ms
        // stalls during mission upload. On the worker it can spike without
        // starving USB RX, but we still surface it.
        private const val VIDEO_IN_WORKER_WARN_MS = 60L
        // Bounded queue between USB reader and video-in worker. Each entry
        // is one AoA type=0x06 payload (typically a few KB up to ~64 KB).
        // 64 entries ≈ 4 MB worst-case footprint; deep enough to ride out a
        // 200–300 ms GC pause at typical drone bitrates without dropping.
        private const val VIDEO_IN_QUEUE_CAPACITY = 64
        // Recovery keyframe: after a source gap, once the stream resumes cleanly
        // for this many consecutive frames, force ONE encoder sync frame so QGC
        // gets a clean recovery point instead of waiting for the periodic GOP.
        private const val SYNC_RECOVERY_CLEAN_FRAMES = 3
        private const val SYNC_RECOVERY_MIN_INTERVAL_MS = 500L
        // How long a recovery reason stays sticky in the compact video_status
        // line. Without this, a one-off gap 60s ago is reported as if it were
        // ongoing, misleading operators into believing loss is constant.
        private const val RECOVERY_REASON_STICKY_MS = 15_000L

        // Params watchdog: if h12 frames are arriving but the decoder is still
        // in WAITING_FOR_PARAMS (source SPS/PPS never made it through), re-run
        // PreviewBootstrapper. The drone only re-emits SPS/PPS on stream
        // start, so IDR requests alone cannot recover from lost startup
        // params. See atom_docs/plans + logs/android_video_debug (2026-08-26).
        private const val PARAM_WATCHDOG_MIN_WAIT_MS = 3_000L
        private const val PARAM_WATCHDOG_INTERVAL_MS = 3_000L
        private const val PARAM_WATCHDOG_MAX_RESTARTS = 3
    }

    /**
     * Video pipeline mode.
     *
     * PASSTHROUGH (H.264 source only): forward source H.264 NAL units directly
     * to RTP without decode/re-encode. Eliminates transcode latency, quality loss,
     * and CPU overhead.
     *
     * TRANSCODE (default, H.265 source, or preview required): decode → GL →
     * encode → RTP. Required for H.265 sources and when in-app preview is active.
     */
    enum class PipelineMode {
        PASSTHROUGH,
        TRANSCODE,
    }

    // Guards decoderController + pipelineReady mutations across the UI
    // thread (setPreviewSurface) and USB reader thread (onH12Frame) so we
    // can't accidentally build two MediaCodec instances or race init vs stop.
    private val pipelineLock = Any()

    @Volatile private var started = false
    @Volatile private var pipelineReady = false
    @Volatile private var pipelineInitFailed = false

    // Passthrough mode state.
    @Volatile private var pipelineMode = PipelineMode.TRANSCODE
    @Volatile private var sourceCodecDetected = false
    @Volatile private var sourceCodec: SourceCodec? = null

    // ── Sub-components ──
    private var bootstrapper: PreviewBootstrapper? = null
    private var h12Assembler: H12FrameAssembler? = null
    private var decoderController: DecoderController? = null
    private var glRelay: GlFrameRelay? = null
    private var encoderController: EncoderController? = null
    private var rtspServer: RtspServer? = null
    private var passthroughController: H264PassthroughController? = null
    private var idrCoordinator: VideoIdrCoordinator? = null

    // Preview surface from MainActivity's SurfaceView. Optional — the RTSP
    // path works even if no preview is ever attached.
    @Volatile private var previewSurface: Surface? = null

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

    // ── Compact status log state ──
    @Volatile private var compactLastLogMs = 0L
    @Volatile private var compactWindowStartMs = 0L
    @Volatile private var compactWindowStartBytes = 0L
    @Volatile private var lastKeyframeAtMs = 0L
    @Volatile private var lastRecoveryReason: String? = null
    @Volatile private var lastRecoveryReasonAtMs: Long = 0L
    @Volatile private var lastNoMarkerDiscards: Long = 0L
    @Volatile private var lastNoMarkerBytes: Long = 0L

    // ── Debug raw source-video dump (disabled by default) ──
    @Volatile private var rawDumpWriter: RawSourceDumpWriter? = null
    @Volatile private var rawDumpEnabled: Boolean = false
    @Volatile private var rawDumpFilesDir: File? = null

    // ── Recovery keyframe (transcode-specific) ──
    @Volatile private var pendingSyncAfterGap = false
    @Volatile private var cleanFramesSinceGap = 0
    @Volatile private var lastRecoverySyncMs = 0L
    @Volatile private var recoverySyncRequests = 0L

    // ── USB RX-side health (reader thread) ──
    @Volatile private var lastRxCallAtNs = 0L
    @Volatile private var rxCalls = 0L
    @Volatile private var rxMaxInterCallGapMs = 0L
    @Volatile private var rxMaxHandlerMs = 0L
    @Volatile private var rxLongHandlerEvents = 0L

    // ── Video-in decoupling queue + worker ──
    // The USB reader thread only enqueues raw payloads here; the worker
    // thread drains and runs h12 parse + downstream dispatch. This keeps
    // GC pauses / lock waits / log flushes off the USB read cadence.
    private val videoInQueue = ArrayBlockingQueue<ByteArray>(VIDEO_IN_QUEUE_CAPACITY)
    @Volatile private var videoInWorker: Thread? = null
    @Volatile private var videoInWorkerRunning = false
    @Volatile private var videoInQueueMaxDepth = 0
    @Volatile private var videoInQueueDropped = 0L
    @Volatile private var videoInWorkerMaxIterMs = 0L
    @Volatile private var videoInWorkerLongIters = 0L

    // ── Startup source-IDR retry policy ──
    // Owned by VideoIdrCoordinator as of Patch 1.

    // ── Params watchdog state ──
    @Volatile private var firstH12FrameAtMs = 0L
    @Volatile private var lastParamRestartAtMs = 0L
    @Volatile private var paramRestartCount = 0

    /**
     * Set/replace/clear the preview Surface from the UI.
     *
     * The surface is routed into the GL relay. If the pipeline isn't up yet,
     * it will be picked up as soon as initPipeline() runs.
     */
    fun setPreviewSurface(surface: Surface?) {
        synchronized(pipelineLock) {
            val prev = previewSurface
            previewSurface = surface
            Log.i(TAG, "setPreviewSurface: prev=${prev != null} new=${surface != null}")
            glRelay?.setPreviewSurface(surface)
        }
    }

    /**
     * Enable or disable the debug raw source-video dump. When enabled, the
     * writer is opened lazily once the source codec is detected so the file
     * extension matches (.h264 / .h265). Off by default.
     */
    fun setRawDumpEnabled(enabled: Boolean, filesDir: File?) {
        rawDumpEnabled = enabled
        rawDumpFilesDir = filesDir
        if (!enabled) {
            rawDumpWriter?.stop()
            rawDumpWriter = null
        }
        Log.i(TAG, "Raw source dump toggle: enabled=$enabled")
    }

    /**
     * Start the video pipeline. Called when the USB accessory is opened.
     */
    fun start(isReconnect: Boolean = false) {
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
        videoInQueue.clear()
        videoInQueueMaxDepth = 0
        videoInQueueDropped = 0L
        videoInWorkerMaxIterMs = 0L
        videoInWorkerLongIters = 0L
        startVideoInWorker()
        firstH12FrameAtMs = 0L
        lastParamRestartAtMs = 0L
        paramRestartCount = 0
        Log.i(TAG, "Video controller starting (preview + RTSP) isReconnect=$isReconnect")
        onStatus("video_starting", "Video pipeline starting", null)

        // 1. Initialize h12 parser.
        h12Assembler = H12FrameAssembler(onFrame = ::onH12Frame)

        // 2. Initialize passthrough controller (used when source is H.264).
        passthroughController = H264PassthroughController(
            onAccessUnit = { au ->
                rtspServer?.feedPassthroughAccessUnit(au)
            },
            onParameterSetsSeen = {
                idrCoordinator?.onSpsOrVpsSeen()
            },
            onVerifiedIdr = {
                idrCoordinator?.onIdrSeen()
            },
        )

        // 3. Initialize RTSP server.
        rtspServer = RtspServer(port = 8554, onAccessUnit = { _ ->
            // No-op — explicit source-specific feed methods are used.
        }, onClientCountChanged = { count ->
            Log.d(TAG, "RTSP client count: $count")
        })
        rtspServer?.setPlaybackSource(RtspServer.PlaybackSource.ENCODER)
        rtspServer?.start()

        // 3. Decoder controller is NOT started yet — wait for first h12 frame
        //    to get actual stream dimensions before creating encoder + GL relay.

        // 4. Wire source keyframe requests for passthrough mode (QGC PLAY).
        rtspServer?.setKeyframeRequester {
            val sent = bootstrapper?.requestIdr(source = "video_rtsp_play") == true
            if (sent) {
                sourceIdrRequests++
            }
            Log.i(TAG, "RTSP PLAY source IDR request sent=$sent mode=$pipelineMode")
            sent
        }

        // 5. Bootstrap preview — request H.264 source for passthrough eligibility.
        bootstrapper = PreviewBootstrapper(txQueue)
        idrCoordinator = VideoIdrCoordinator(
            requestIdr = { source ->
                val sent = bootstrapper?.requestIdr(source = source) == true
                if (sent) {
                    sourceIdrRequests++
                }
                sent
            },
            bootstrapIntervalMs = STARTUP_IDR_INTERVAL_MS,
            bootstrapMaxAttempts = STARTUP_IDR_MAX_ATTEMPTS,
        )
        bootstrapper?.bootstrap(preferH265 = false)
        if (isReconnect) {
            Log.i(TAG, "Reconnect burst armed for this video session")
            idrCoordinator?.onTransportReconnected()
        }
        idrCoordinator?.onPreviewStarted()

        Log.i(TAG, "Video controller started, waiting for stream dimensions")
        onStatus("video_waiting", "Waiting for video stream", null)
    }

    /**
     * Stop the video pipeline and release resources.
     */
    fun stop() {
        if (!started) return
        started = false
        Log.i(TAG, "Video controller stopping")
        stopVideoInWorker()
        idrCoordinator?.stop()
        idrCoordinator = null
        synchronized(pipelineLock) {
            pipelineReady = false
            pipelineInitFailed = false
            pipelineMode = PipelineMode.TRANSCODE
            sourceCodecDetected = false
            sourceCodec = null
            streamWidth = 0
            streamHeight = 0
            lastH12Sequence = -1
            lastH12FrameAtNs = 0L

            // Stop in reverse order of creation.
            decoderController?.stop()
            decoderController = null

            glRelay?.stop()
            glRelay = null

            encoderController?.stop()
            encoderController = null

            passthroughController = null

            rawDumpWriter?.stop()
            rawDumpWriter = null

            rtspServer?.stop()
            rtspServer = null

            h12Assembler?.reset()
            h12Assembler = null
            bootstrapper = null
        }
        onStatus("video_stopped", "Video pipeline stopped", null)
    }

    /**
     * Feed an AoA type=0x06 video payload into the pipeline.
     *
     * Runs on the USB reader thread. Must return quickly — any time spent
     * here directly gates USB RX. This method only enqueues into
     * [videoInQueue]; the actual h12 parse and downstream dispatch run on
     * the video-in worker thread.
     */
    fun onAoAVideoPayload(payload: ByteArray) {
        if (!started) return

        val enterNs = System.nanoTime()
        if (lastRxCallAtNs != 0L) {
            val gapMs = (enterNs - lastRxCallAtNs) / 1_000_000L
            if (gapMs > rxMaxInterCallGapMs) rxMaxInterCallGapMs = gapMs
        }
        rxCalls++

        // Drop-newest on overflow: dropping oldest would leave the h12
        // assembler with a partial frame it can never complete, guaranteeing
        // a resync. Dropping the newest lets the assembler finish the
        // in-flight frame; the next h12 marker will resync any tail loss.
        val accepted = videoInQueue.offer(payload)
        if (!accepted) {
            videoInQueueDropped++
        } else {
            val depth = videoInQueue.size
            if (depth > videoInQueueMaxDepth) videoInQueueMaxDepth = depth
        }

        val handlerMs = (System.nanoTime() - enterNs) / 1_000_000L
        if (handlerMs > rxMaxHandlerMs) rxMaxHandlerMs = handlerMs
        if (handlerMs >= RX_HANDLER_WARN_MS) {
            rxLongHandlerEvents++
            Log.w(TAG, "RX handler stall: ${handlerMs}ms (reader thread blocked; may drop USB RX)")
        }
        lastRxCallAtNs = System.nanoTime()
    }

    private fun startVideoInWorker() {
        val existing = videoInWorker
        if (existing != null && existing.isAlive) return
        videoInWorkerRunning = true
        val t = Thread({
            // URGENT_AUDIO ≈ -19; set inside the worker so it applies to the
            // worker's own tid, not the starting thread.
            try {
                android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_URGENT_AUDIO
                )
            } catch (_: Throwable) {
                // Priority hint failure is not fatal.
            }
            videoInWorkerLoop()
        }, "atom2-video-in")
        t.isDaemon = true
        videoInWorker = t
        t.start()
    }

    private fun stopVideoInWorker() {
        videoInWorkerRunning = false
        val t = videoInWorker
        videoInWorker = null
        t?.interrupt()
        // Best-effort join; short bound so stop() never hangs.
        try {
            t?.join(200)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        videoInQueue.clear()
    }

    private fun videoInWorkerLoop() {
        while (videoInWorkerRunning) {
            val payload: ByteArray = try {
                videoInQueue.poll(50, TimeUnit.MILLISECONDS) ?: continue
            } catch (e: InterruptedException) {
                if (!videoInWorkerRunning) break
                continue
            }
            if (!started) continue
            val startNs = System.nanoTime()
            try {
                processVideoPayload(payload)
            } catch (t: Throwable) {
                Log.e(TAG, "video-in worker: exception draining payload", t)
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            if (elapsedMs > videoInWorkerMaxIterMs) videoInWorkerMaxIterMs = elapsedMs
            if (elapsedMs >= VIDEO_IN_WORKER_WARN_MS) {
                videoInWorkerLongIters++
                Log.w(TAG, "video-in worker slow iter: ${elapsedMs}ms (h12+downstream)")
            }
        }
    }

    /**
     * Runs on the video-in worker thread. Performs the h12 parse, downstream
     * dispatch, and periodic verbose stats block that previously ran on the
     * USB reader thread. Isolated from USB RX cadence.
     */
    private fun processVideoPayload(payload: ByteArray) {
        totalVideoBytesReceived += payload.size
        h12Assembler?.feed(payload)

        // Periodic stats logging (every 5 seconds).
        val now = System.currentTimeMillis()
        if (now - lastLoggedStatsTime > 5000) {
            lastLoggedStatsTime = now
            val h12s = h12Assembler?.stats()
            val decs = decoderController?.stats()
            val encs = encoderController?.stats()
            val pts = passthroughController?.stats()
            val rtsp = rtspServer?.stats()
            val rtspSender = rtsp?.senderStats
            val wifi = getWifiLinkMetrics()
            val encAvgMs = encs?.latencyAvgMs?.let { String.format("%.1f", it) } ?: "-"
            val encMaxMs = encs?.latencyMaxMs?.let { String.format("%.1f", it) } ?: "-"
            val rtspQueueAvgMs = rtspSender?.queueDelayAvgMs?.let { String.format("%.1f", it) } ?: "-"
            val rtspQueueMaxMs = rtspSender?.queueDelayMaxMs?.let { String.format("%.1f", it) } ?: "-"
            val rtspSendAvgMs = rtspSender?.sendDurationAvgMs?.let { String.format("%.1f", it) } ?: "-"
            val rtspSendMaxMs = rtspSender?.sendDurationMaxMs?.let { String.format("%.1f", it) } ?: "-"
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
                "decoder_inits=${decs?.decoderInitCount ?: 0} " +
                "decoder_reinits=${decs?.decoderReinitCount ?: 0} " +
                "decoder_releases=${decs?.codecReleaseCount ?: 0} " +
                "decoder_overflows=${decs?.queueOverflowEvents ?: 0} " +
                "decoder_starvations=${decs?.outputStarvationEvents ?: 0} " +
                "decoder_last_init_reason=${decs?.lastCodecInitReason ?: "-"} " +
                "decoder_last_release_reason=${decs?.lastCodecReleaseReason ?: "-"} " +
                "encoder_aus=${encs?.accessUnitsEmitted ?: 0} " +
                "encoder_keyframes=${encs?.keyframesEmitted ?: 0} " +
                "encoder_latency_avg_ms=$encAvgMs " +
                "encoder_latency_max_ms=$encMaxMs " +
                "rtsp_clients=${rtsp?.activeClientCount ?: 0} " +
                "rtsp_source=${rtsp?.playbackSource?.name ?: "none"} " +
                "rtsp_au_queue=${rtspSender?.currentQueueDepth ?: 0} " +
                "rtsp_au_queue_max=${rtspSender?.maxQueueDepth ?: 0} " +
                "rtsp_au_accepted=${rtspSender?.acceptedAccessUnits ?: 0} " +
                "rtsp_au_processed=${rtspSender?.processedAccessUnits ?: 0} " +
                "rtsp_au_drop_queued=${rtspSender?.droppedQueuedAccessUnits ?: 0} " +
                "rtsp_au_drop_queued_key=${rtspSender?.droppedQueuedKeyframes ?: 0} " +
                "rtsp_au_drop_incoming=${rtspSender?.droppedIncomingAccessUnits ?: 0} " +
                "rtsp_au_queue_delay_avg_ms=$rtspQueueAvgMs " +
                "rtsp_au_queue_delay_max_ms=$rtspQueueMaxMs " +
                "rtsp_au_send_avg_ms=$rtspSendAvgMs " +
                "rtsp_au_send_max_ms=$rtspSendMaxMs " +
                "passthrough_mode=${pipelineMode.name} " +
                "passthrough_frames=${pts?.framesForwarded ?: 0} " +
                "passthrough_keyframes=${pts?.keyframesForwarded ?: 0} " +
                "passthrough_has_params=${pts?.hasParameterSets ?: false} " +
                "passthrough_drop_awaiting_idr=${pts?.ausDroppedAwaitingIdr ?: 0} " +
                "gl_frames=${glRelay?.framesRendered ?: 0L} " +
                "preview_attached=${previewSurface != null} " +
                "videoinq_depth=${videoInQueue.size} " +
                "videoinq_max_depth=$videoInQueueMaxDepth " +
                "videoinq_dropped=$videoInQueueDropped " +
                "videoin_worker_max_iter_ms=$videoInWorkerMaxIterMs " +
                "videoin_worker_long_iters=$videoInWorkerLongIters " +
                "usbq_depth=${txQueue.size} " +
                "usbq_dropped=${txQueue.dropped} " +
                "wifi_rssi_dbm=${wifi.rssiDbm ?: -127} " +
                "wifi_link_mbps=${wifi.linkSpeedMbps ?: 0}")
            logCompactStatus(now)
        }
    }

    /**
     * Compact single-line video status, emitted alongside the verbose
     * `Video stats:` line. Intentionally minimal: fields not trivially
     * derivable from the verbose line, chosen so a failure class can be
     * identified from one grep.
     *
     * See atom_docs/docs/plans/2026-08-25-minimal-rtsp-stability-plan.md.
     */
    private fun logCompactStatus(nowMs: Long) {
        val windowStartMs = compactWindowStartMs
        val windowStartBytes = compactWindowStartBytes
        val elapsedMs = if (windowStartMs == 0L) 0L else nowMs - windowStartMs
        val deltaBytes = totalVideoBytesReceived - windowStartBytes
        val bytesPerSec = if (elapsedMs > 0) (deltaBytes * 1000L) / elapsedMs else 0L
        compactWindowStartMs = nowMs
        compactWindowStartBytes = totalVideoBytesReceived

        val pts = passthroughController?.stats()
        val hasCodecConfig = when {
            pipelineMode == PipelineMode.PASSTHROUGH -> pts?.hasParameterSets == true
            else -> decoderController?.stats()?.state == DecoderState.READY
        }
        val idrAgeMs = if (lastKeyframeAtMs == 0L) -1L else nowMs - lastKeyframeAtMs
        val rtspClients = rtspServer?.stats()?.activeClientCount ?: 0
        val reasonAgeMs = if (lastRecoveryReasonAtMs == 0L) Long.MAX_VALUE else nowMs - lastRecoveryReasonAtMs
        val reason = when {
            lastRecoveryReason != null && reasonAgeMs <= RECOVERY_REASON_STICKY_MS -> lastRecoveryReason
            else -> idrCoordinator?.snapshot()?.lastStopReason
                ?: decoderController?.stats()?.lastCodecReleaseReason
                ?: "-"
        }

        val h12s = h12Assembler?.stats()
        val noMarkerDiscards = h12s?.noMarkerDiscards ?: 0L
        val noMarkerBytes = h12s?.noMarkerBytesDiscarded ?: 0L
        // max(0, …): H12FrameAssembler.reset() zeroes its counters while our
        // last* fields keep the old totals, so the first window after a reset
        // would otherwise report a large negative delta.
        val noMarkerDeltaDiscards = (noMarkerDiscards - lastNoMarkerDiscards).coerceAtLeast(0L)
        val noMarkerDeltaBytes = (noMarkerBytes - lastNoMarkerBytes).coerceAtLeast(0L)
        lastNoMarkerDiscards = noMarkerDiscards
        lastNoMarkerBytes = noMarkerBytes

        Log.i(TAG, "video_status: bytes_per_sec=$bytesPerSec " +
            "codec_config=$hasCodecConfig " +
            "last_idr_age_ms=$idrAgeMs " +
            "rtsp_client_connected=${rtspClients > 0} " +
            "last_reason=$reason " +
            "reason_age_ms=${if (reasonAgeMs == Long.MAX_VALUE) -1 else reasonAgeMs} " +
            "no_marker_window=$noMarkerDeltaDiscards " +
            "no_marker_bytes_window=$noMarkerDeltaBytes " +
            "mode=${pipelineMode.name.lowercase()} " +
            "source_codec=${sourceCodec?.name?.lowercase() ?: "unknown"}")
    }

    /**
     * Set the drone live-view encoder bitrate (Kbps) at runtime.
     *
     * Sends the stock app's LiveViewParams frame (cmd 0x1200, sub 0xD8,
     * level 0 = 1080P) with the requested rate for both codecs, followed by
     * an IDR request. The stock app hard-codes 5120/10240 Kbps depending on
     * drone model; the drone applies the change live (its encoder
     * reconfigures and emits fresh parameter sets + IDR).
     *
     * Lower bitrate = fewer bytes over the 2.4 GHz link = fewer h12 gaps and
     * post-gap freezes under motion, at the cost of image quality.
     */
    fun setLiveViewBitrate(kbps: Int) {
        Log.i(TAG, "Setting live-view bitrate to ${kbps} Kbps")
        bootstrapper?.sendLiveViewParams(
            h264Level = 0,
            h264Rate = kbps,
            h265Level = 0,
            h265Rate = kbps,
        )
        // Ask for a fresh IDR so the encoder reconfiguration takes effect
        // promptly and any mid-GOP discontinuity is masked.
        bootstrapper?.requestIdr(source = "video_bitrate_change")
    }

    private fun maybeWriteRawDump(payload: ByteArray) {
        if (!rawDumpEnabled) return
        var writer = rawDumpWriter
        if (writer == null) {
            // Defer opening until codec is detected so the extension matches.
            val dir = rawDumpFilesDir ?: return
            val ext = when (sourceCodec) {
                SourceCodec.H264 -> "h264"
                SourceCodec.H265 -> "h265"
                else -> return
            }
            writer = RawSourceDumpWriter(filesDir = dir, extension = ext)
            writer.start()
            rawDumpWriter = writer
        }
        writer.offer(payload)
    }

    /**
     * Callback from H12FrameAssembler when a complete frame is parsed.
     *
     * On first frame with valid dimensions, initializes the pipeline.
     * Detects source codec and switches to passthrough mode when H.264.
     */
    private fun onH12Frame(frame: H12Frame) {
        recordInputFrame(frame)
        idrCoordinator?.onVideoInputSeen()
        if (frame.intraFlag == 1) {
            lastKeyframeAtMs = System.currentTimeMillis()
        }
        maybeWriteRawDump(frame.nalBytes)
        if (firstH12FrameAtMs == 0L) {
            firstH12FrameAtMs = System.currentTimeMillis()
        }
        maybeRestartPreviewForMissingParams()

        // Capture dimensions on first valid frame.
        if (streamWidth == 0 && frame.width > 0 && frame.height > 0) {
            streamWidth = frame.width
            streamHeight = frame.height
            Log.i(TAG, "Stream dimensions detected: ${frame.width}x${frame.height}")
        }

        // Detect source codec from first few frames.
        if (!sourceCodecDetected && frame.nalBytes.isNotEmpty()) {
            val detected = NalInspector.detectCodec(frame.nalBytes)
            if (detected != null) {
                sourceCodec = detected
                sourceCodecDetected = true
                Log.i(TAG, "Source codec detected: $detected")

                // For H.264 sources, prefer passthrough for RTSP. The
                // transcode chain (decoder → GL → encoder) on Android has
                // observed steady-state issues that visibly hurt QGC:
                //   - GL relay drops ~5–10% of decoded frames (SurfaceTexture
                //     is drop-latest) so output fps < input fps.
                //   - Encoder latency avg ~65 ms with 300 ms–1.2 s spikes,
                //     larger than QGC's default rtpjitterbuffer latency.
                //   - SDP framerate is fixed at start, in-band VUI churns
                //     when the source rate isn't 30 fps.
                //   - Full HW decode+encode per frame for no gain — the
                //     source is already H.264 that QGC can consume.
                // Passthrough forwards source NAL units directly to RTP with
                // the drone's own SPS/PPS and PTS.
                if (detected == SourceCodec.H264) {
                    Log.i(TAG, "H.264 source detected: enabling RTSP passthrough")
                    switchToPassthrough()
                }
            }
        }

        // Route frame based on pipeline mode.
        if (pipelineMode == PipelineMode.PASSTHROUGH && sourceCodec == SourceCodec.H264) {
            // Passthrough: forward H.264 directly to RTP.
            passthroughController?.feedH264Frame(frame)
            // Also feed decoder for in-app preview (if running).
            decoderController?.queueFrame(frame)
        } else {
            // Transcode mode: feed decoder for decode → encode → RTP.
            decoderController?.queueFrame(frame)
        }

        // Deferred pipeline init: needs dimensions. Guarded by pipelineLock
        // to avoid racing setPreviewSurface() on the UI thread.
        if (!pipelineReady && !pipelineInitFailed &&
            streamWidth > 0 && streamHeight > 0) {
            synchronized(pipelineLock) {
                if (!pipelineReady && !pipelineInitFailed) {
                    initPipelineLocked()
                }
            }
        }
    }

    /**
     * Params watchdog: if h12 frames have been arriving for a while but the
     * decoder has not seen SPS/PPS (H.264) or VPS/SPS/PPS (H.265), the drone
     * probably lost its startup parameter sets to RF/h12 noise. IDR requests
     * do not cause the drone to re-emit parameter sets on this hardware — only
     * a fresh preview stream start does. Re-run PreviewBootstrapper, throttled.
     */
    private fun maybeRestartPreviewForMissingParams() {
        val bs = bootstrapper ?: return
        val dec = decoderController ?: return
        if (dec.getState() != DecoderState.WAITING_FOR_PARAMS) return
        if (paramRestartCount >= PARAM_WATCHDOG_MAX_RESTARTS) return
        val now = System.currentTimeMillis()
        if (firstH12FrameAtMs == 0L) return
        if (now - firstH12FrameAtMs < PARAM_WATCHDOG_MIN_WAIT_MS) return
        if (lastParamRestartAtMs != 0L && now - lastParamRestartAtMs < PARAM_WATCHDOG_INTERVAL_MS) return

        paramRestartCount++
        lastParamRestartAtMs = now
        val preferH265 = sourceCodec == SourceCodec.H265
        Log.w(
            TAG,
            "Params watchdog: decoder stuck WAITING_FOR_PARAMS while h12 flowing; " +
                "restarting preview (attempt=$paramRestartCount/$PARAM_WATCHDOG_MAX_RESTARTS, preferH265=$preferH265)"
        )
        bs.bootstrap(preferH265 = preferH265)
    }

    /**
     * Switch RTSP feed to passthrough mode.
     *
     * Called when source codec is detected as H.264. The passthrough controller
     * forwards source NAL units directly to RTP, eliminating transcode latency.
     * The decoder+GL+encoder pipeline remains running for in-app preview.
     */
    private fun switchToPassthrough() {
        synchronized(pipelineLock) {
            if (pipelineMode == PipelineMode.PASSTHROUGH) return
            pipelineMode = PipelineMode.PASSTHROUGH

            // Wire passthrough SPS/PPS to RTSP for SDP and make it the only
            // source allowed to feed RTP. The preview transcode encoder stays
            // alive for the on-phone preview but must not interleave with the
            // source H.264 stream sent to RTSP clients.
            rtspServer?.setPassthrough(passthroughController!!)
            rtspServer?.switchPlaybackSourceToPassthroughAndRejoinActiveClient()

            Log.i(TAG, "Switched to H.264 passthrough mode for RTSP")
            onStatus("video_passthrough", "H.264 passthrough (no transcode)", getRtspUri())
        }
    }

    /** Must be called while holding [pipelineLock]. */
    private fun initPipelineLocked() {
        if (pipelineReady) return
        if (streamWidth <= 0 || streamHeight <= 0) return

        // Ensure even dimensions for encoder.
        val w = if (streamWidth % 2 == 0) streamWidth else streamWidth - 1
        val h = if (streamHeight % 2 == 0) streamHeight else streamHeight - 1

        Log.i(TAG, "Initializing pipeline: ${w}x${h}")

        // Clean up any partial prior state before init.
        decoderController?.stop()
        decoderController = null
        glRelay?.stop()
        glRelay = null
        encoderController?.stop()
        encoderController = null

        // 1. Encoder (owns the H.264 input Surface).
        encoderController = EncoderController(
            width = w,
            height = h,
            onAccessUnit = { au ->
                rtspServer?.feedEncoderAccessUnit(au)
            }
        )
        val encoderSurface = encoderController?.start()
        if (encoderSurface == null) {
            Log.e(TAG, "Encoder failed to start")
            encoderController?.stop()
            encoderController = null
            pipelineInitFailed = true
            onStatus("video_error", "Encoder init failed (${w}x${h})", null)
            return
        }

        // 2. GL relay: decoder Surface → { encoder input surface, preview surface }.
        val relay = GlFrameRelay(w, h)
        val decoderSurface = relay.start(encoderSurface)
        if (decoderSurface == null) {
            Log.e(TAG, "GL relay failed to start")
            relay.stop()
            encoderController?.stop()
            encoderController = null
            pipelineInitFailed = true
            onStatus("video_error", "GL relay init failed (${w}x${h})", null)
            return
        }
        glRelay = relay
        // Hand any pre-attached preview surface to the relay immediately.
        previewSurface?.let { relay.setPreviewSurface(it) }

        // 3. Decoder.
        val dec = DecoderController(
            outputSurface = decoderSurface,
            onParameterSetsSeen = {
                idrCoordinator?.onSpsOrVpsSeen()
            },
            onDecoderInitialized = {
                idrCoordinator?.onDecoderInitialized()
            },
            onDecoderRecoveryRequested = { reason ->
                lastRecoveryReason = reason
                lastRecoveryReasonAtMs = System.currentTimeMillis()
                idrCoordinator?.onDecoderRecoveryRequested(reason)
            },
        )
        try {
            dec.start()
        } catch (e: Exception) {
            Log.e(TAG, "Decoder init failed", e)
            relay.stop()
            glRelay = null
            encoderController?.stop()
            encoderController = null
            pipelineInitFailed = true
            onStatus("video_error", "Decoder init failed (${w}x${h})", null)
            return
        }
        decoderController = dec

        // Wire RTSP server to encoder for SDP + sync-frame requests.
        rtspServer?.setEncoder(encoderController!!)
        if (pipelineMode != PipelineMode.PASSTHROUGH) {
            rtspServer?.setPlaybackSource(RtspServer.PlaybackSource.ENCODER)
        }

        pipelineReady = true
        val rtspUri = getRtspUri()
        val modeLabel = if (pipelineMode == PipelineMode.PASSTHROUGH) "passthrough" else "transcode"
        val statusText = if (rtspUri.isBlank()) "RTSP: waiting for IP ($modeLabel)" else "RTSP: $rtspUri ($modeLabel)"
        Log.i(TAG, "Video pipeline ready: $rtspUri (mode=$modeLabel, preview_attached=${previewSurface != null})")
        onStatus("video_streaming", statusText, rtspUri)
    }

    /**
     * Return the RTSP URI for clients to connect to.
     *
     * If Android cannot currently report a usable non-wildcard IPv4 address,
     * return an empty URI rather than advertising rtsp://0.0.0.0:8554/atom2
     * to QGC via VIDEO_STREAM_INFORMATION.
     */
    fun getRtspUri(): String {
        val phoneIp = getPhoneIpAddress()
        return if (phoneIp.isNullOrBlank()) "" else "rtsp://$phoneIp:8554/atom2"
    }

    private fun recordInputFrame(frame: H12Frame) {
        if (lastH12FrameAtNs != 0L) {
            val intervalMs = (frame.receivedAtNs - lastH12FrameAtNs) / 1_000_000L
            if (intervalMs > h12MaxInterFrameGapMs) {
                h12MaxInterFrameGapMs = intervalMs
            }
            if (intervalMs >= H12_LONG_INTERVAL_WARN_MS) {
                h12LongInterFrameGaps++
                Log.w(TAG, "H12 input interval spike: ${intervalMs}ms seq=${frame.sequence} intra=${frame.intraFlag}")
            }
        }
        if (lastH12Sequence >= 0) {
            val diff = frame.sequence - lastH12Sequence
            // Only treat a backward jump as a 16-bit wrap-around when we're
            // near the top of the range on the previous frame and near the
            // bottom on the current one. Anything else is a source-side
            // reset/reorder, not 65k missing frames.
            val wrapForward = (lastH12Sequence >= 0xF000) && (frame.sequence <= 0x0FFF)
            when {
                diff > 1 -> {
                    val gap = diff - 1
                    h12SequenceGapEvents++
                    h12FramesMissingEstimate += gap.toLong()
                    Log.w(TAG, "H12 sequence gap: last=$lastH12Sequence current=${frame.sequence} missing=$gap intra=${frame.intraFlag}")
                    passthroughController?.resetAssembler()
                    if (pipelineMode == PipelineMode.PASSTHROUGH && isRemoteFrameLossRecoveryReady()) {
                        idrCoordinator?.onFrameLossDetected("h12_gap")
                    }
                    lastRecoveryReason = "h12_gap"
                    lastRecoveryReasonAtMs = System.currentTimeMillis()
                    pendingSyncAfterGap = true
                    cleanFramesSinceGap = 0
                }
                diff < 0 && wrapForward -> {
                    val gap = (0x10000 - lastH12Sequence) + frame.sequence - 1
                    if (gap > 0) {
                        h12SequenceGapEvents++
                        h12FramesMissingEstimate += gap.toLong()
                        Log.w(TAG, "H12 sequence wrap: last=$lastH12Sequence current=${frame.sequence} missing=$gap intra=${frame.intraFlag}")
                        passthroughController?.resetAssembler()
                        if (pipelineMode == PipelineMode.PASSTHROUGH && isRemoteFrameLossRecoveryReady()) {
                            idrCoordinator?.onFrameLossDetected("h12_wrap")
                        }
                        lastRecoveryReason = "h12_wrap"
                        lastRecoveryReasonAtMs = System.currentTimeMillis()
                        pendingSyncAfterGap = true
                        cleanFramesSinceGap = 0
                    }
                }
                diff < 0 -> {
                    // Backward jump within range (source reset / reorder). Not
                    // a wrap; not real loss. Log for visibility, do not add.
                    Log.w(TAG, "H12 sequence reset: last=$lastH12Sequence current=${frame.sequence} (backward jump, not counted as missing)")
                }
                diff == 1 -> {
                    if (pendingSyncAfterGap) {
                        cleanFramesSinceGap++
                        if (cleanFramesSinceGap >= SYNC_RECOVERY_CLEAN_FRAMES) {
                            pendingSyncAfterGap = false
                            requestRecoverySyncFrame()
                        }
                    }
                }
            }
        }
        lastH12Sequence = frame.sequence
        lastH12FrameAtNs = frame.receivedAtNs
    }

    private fun isRemoteFrameLossRecoveryReady(): Boolean {
        return pipelineReady && decoderController?.getState() == DecoderState.READY
    }

    /**
     * Force the H264 encoder to emit a keyframe after source loss has subsided,
     * throttled so a burst of gaps can't spam sync-frame requests.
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


    private data class WifiLinkMetrics(
        val rssiDbm: Int?,
        val linkSpeedMbps: Int?,
    )

    private fun getPhoneIpAddress(): String? {
        // Prefer interface enumeration over WifiManager.connectionInfo: in the
        // production topology the phone is usually the hotspot/AP serving QGC,
        // and connectionInfo returns 0 (or an unreachable upstream IP) in that
        // mode. Enumerating interfaces surfaces the correct ap0/swlan0/rndis0
        // address. WifiManager is kept only as a final fallback.
        return getNetworkInterfaceIpAddress() ?: getWifiManagerIpAddress()
    }

    @Suppress("DEPRECATION")
    private fun getWifiManagerIpAddress(): String? {
        return try {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            val ipInt = wm?.connectionInfo?.ipAddress ?: 0
            if (ipInt > 0) {
                ipv4StringOrNull(
                    ipInt and 0xFF,
                    ipInt shr 8 and 0xFF,
                    ipInt shr 16 and 0xFF,
                    ipInt shr 24 and 0xFF,
                )
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun getNetworkInterfaceIpAddress(): String? {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { iface ->
                    runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
                }
                .flatMap { iface ->
                    iface.inetAddresses.toList()
                        .filterIsInstance<Inet4Address>()
                        .mapNotNull { addr ->
                            val host = addr.hostAddress ?: return@mapNotNull null
                            if (!isUsableRtspHostIp(host)) return@mapNotNull null
                            val name = iface.name.orEmpty()
                            InterfaceAddressCandidate(name, host, interfacePriority(name))
                        }
                }
                .minByOrNull { it.priority }
                ?.hostAddress
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Lower = more likely to be the address QGC should use to reach the phone.
     * Hotspot/tether interfaces serving QGC rank highest, then wlan client
     * mode, then generic prefixes, then anything else (cellular/VPN last).
     */
    private fun interfacePriority(name: String): Int {
        return when {
            name == "ap0" || name == "swlan0" || name == "softap0" -> 0
            name == "rndis0" || name == "usb0" -> 1
            name == "wlan0" -> 2
            name.startsWith("ap") -> 3
            name.startsWith("wlan") -> 4
            name.startsWith("rndis") || name.startsWith("usb") -> 5
            else -> 100
        }
    }

    private fun ipv4StringOrNull(a: Int, b: Int, c: Int, d: Int): String? {
        val host = "$a.$b.$c.$d"
        return if (isUsableRtspHostIp(host)) host else null
    }

    private fun isUsableRtspHostIp(host: String): Boolean {
        return host != "0.0.0.0" &&
            !host.startsWith("127.") &&
            !host.startsWith("169.254.")
    }

    private data class InterfaceAddressCandidate(
        val interfaceName: String,
        val hostAddress: String,
        val priority: Int,
    )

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
        val passthroughStats: H264PassthroughController.Stats?,
        val pipelineMode: PipelineMode,
        val sourceCodec: SourceCodec?,
        val glFramesRendered: Long,
        val previewAttached: Boolean,
        val rtspUri: String,
    )

    fun fullStats(): FullStats {
        return FullStats(
            totalVideoBytes = totalVideoBytesReceived,
            h12Stats = h12Assembler?.stats(),
            decoderStats = decoderController?.stats(),
            encoderStats = encoderController?.stats(),
            passthroughStats = passthroughController?.stats(),
            pipelineMode = pipelineMode,
            sourceCodec = sourceCodec,
            glFramesRendered = glRelay?.framesRendered ?: 0L,
            previewAttached = previewSurface != null,
            rtspUri = getRtspUri(),
        )
    }
}
