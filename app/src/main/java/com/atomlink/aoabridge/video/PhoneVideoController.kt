package com.atomlink.aoabridge.video

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import android.view.Surface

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
        Log.i(TAG, "Video controller stopping")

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
        totalVideoBytesReceived += payload.size
        h12Assembler?.feed(payload)

        // Periodic stats logging (every 5 seconds).
        val now = System.currentTimeMillis()
        if (now - lastLoggedStatsTime > 5000) {
            lastLoggedStatsTime = now
            val h12s = h12Assembler?.stats()
            val decs = decoderController?.stats()
            val encs = encoderController?.stats()
            Log.d(TAG, "Video stats: bytes_in=$totalVideoBytesReceived " +
                "h12_frames=${h12s?.framesParsed ?: 0} " +
                "h12_errors=${h12s?.parseErrors ?: 0} " +
                "h12_resyncs=${h12s?.resyncs ?: 0} " +
                "decoder_state=${decs?.state ?: "idle"} " +
                "decoder_codec=${decs?.sourceCodec ?: "unknown"} " +
                "decoder_depth=${decs?.queueDepth ?: 0} " +
                "decoder_decoded=${decs?.framesDecoded ?: 0} " +
                "encoder_aus=${encs?.accessUnitsEmitted ?: 0} " +
                "encoder_keyframes=${encs?.keyframesEmitted ?: 0}")
        }
    }

    /**
     * Callback from H12FrameAssembler when a complete frame is parsed.
     *
     * On first frame with valid dimensions, initializes encoder + GL relay
     * with the correct resolution (deferred initialization).
     */
    private fun onH12Frame(frame: H12Frame) {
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
