package com.atomlink.aoabridge.video

import android.util.Log
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Minimal embedded RTSP server for serving H.264 video from the phone.
 *
 * v1 protocol support:
 *  - OPTIONS
 *  - DESCRIBE
 *  - SETUP (UDP unicast only)
 *  - PLAY
 *  - TEARDOWN
 *
 * No authentication, no RTCP, no interleaved TCP RTP in v1.
 * Single active client policy.
 *
 * URI: rtsp://<phone_ip>:8554/atom2
 */
class RtspServer(
    private val port: Int = 8554,
    private val onAccessUnit: (EncodedAccessUnit) -> Unit,
    private val onClientCountChanged: (Int) -> Unit = {},
    private var onKeyframeRequested: () -> Boolean = { false },
) {

    enum class PlaybackSource {
        ENCODER,
        PASSTHROUGH,
    }

    companion object {
        private const val TAG = "RtspServer"
        private const val URI_PATH = "/atom2"
        private val PLAY_SOURCE_IDR_BURST_DELAYS_MS = longArrayOf(0L, 150L, 350L)
    }

    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false

    // Single active client.
    private var activeClient: RtspClient? = null
    private val clientLock = Any()

    @Volatile private var playbackSource = PlaybackSource.ENCODER

    // Encoder reference for SDP + sync-frame.
    private var encoderController: EncoderController? = null

    // Passthrough reference for SDP (source SPS/PPS, no sync-frame control).
    @Volatile private var passthroughController: H264PassthroughController? = null

    // Small delayed source-IDR burst for RTSP PLAY late-join recovery.
    private var playBurstExecutor = newPlayBurstExecutor()

    /**
     * Set the encoder controller for SDP generation and sync-frame requests.
     *
     * Note: the preview transcode encoder may remain active even when RTSP is
     * in H.264 passthrough mode, so do not clear the passthrough controller.
     */
    fun setEncoder(encoder: EncoderController) {
        encoderController = encoder
    }

    /**
     * Set the passthrough controller for SDP generation when using H.264 passthrough.
     *
     * Note: keep the encoder reference intact; the decoder+GL+encoder preview
     * path can stay live while RTSP serves source H.264 directly.
     */
    fun setPassthrough(passthrough: H264PassthroughController) {
        passthroughController = passthrough
    }

    /**
     * Set a callback to request a source keyframe (IDR) from the drone.
     * Used in passthrough mode when QGC sends PLAY.
     */
    fun setKeyframeRequester(callback: () -> Boolean) {
        onKeyframeRequested = callback
    }

    /**
     * Select which upstream video source is allowed to feed the RTSP client.
     */
    fun setPlaybackSource(source: PlaybackSource) {
        synchronized(clientLock) {
            if (playbackSource != source) {
                playbackSource = source
                safeLogDebug("RTSP playback source set to ${source.name.lowercase()}")
            }
        }
    }

    /**
     * Switch an already-playing client to passthrough safely.
     *
     * If a client has sent PLAY before H.264 passthrough was detected, arm the
     * same join gate used by PLAY and request a fresh source IDR before any
     * passthrough AU can be delivered.
     */
    fun switchPlaybackSourceToPassthroughAndRejoinActiveClient(): String? {
        val passthrough = passthroughController
        val sessionId = synchronized(clientLock) {
            if (playbackSource != PlaybackSource.PASSTHROUGH) {
                playbackSource = PlaybackSource.PASSTHROUGH
                safeLogDebug("RTSP playback source set to passthrough")
            }
            val client = activeClient
            if (passthrough == null || client == null || !client.isPlaybackEnabled()) {
                null
            } else {
                client.armJoinKeyframeGateForPassthrough()
                client.sessionId
            }
        } ?: return null
        val pt = passthrough ?: return null

        val sent = requestSourceKeyframe("source_switch", pt)
        safeLogDebug("source switch: source keyframe requested sent=$sent mode=passthrough has_params=${pt.hasParameterSets}")
        schedulePlaySourceKeyframeBurst(sessionId)
        return "source:$sent"
    }

    /**
     * Feed an encoded access unit from the preview transcode encoder.
     */
    fun feedEncoderAccessUnit(au: EncodedAccessUnit) {
        synchronized(clientLock) {
            if (playbackSource == PlaybackSource.ENCODER) {
                activeClient?.feedAccessUnit(au)
            }
        }
    }

    /**
     * Feed an encoded access unit from source H.264 passthrough.
     */
    fun feedPassthroughAccessUnit(au: EncodedAccessUnit) {
        synchronized(clientLock) {
            if (playbackSource == PlaybackSource.PASSTHROUGH) {
                activeClient?.feedAccessUnit(au)
            }
        }
    }

    /** Current active client count (0 or 1 in v1). */
    fun getClientCount(): Int {
        synchronized(clientLock) {
            return if (activeClient != null) 1 else 0
        }
    }

    /**
     * Start the RTSP server.
     */
    fun start() {
        if (running) {
            Log.w(TAG, "RTSP server already running")
            return
        }

        try {
            if (playBurstExecutor.isShutdown || playBurstExecutor.isTerminated) {
                playBurstExecutor = newPlayBurstExecutor()
            }
            serverSocket = ServerSocket(port, 1, InetAddress.getByName("0.0.0.0"))
            running = true
            Thread({ acceptLoop() }, "RtspAccept").start()
            Log.i(TAG, "RTSP server listening on port $port")
        } catch (e: Exception) {
            Log.e(TAG, "RTSP server start failed", e)
            running = false
        }
    }

    /**
     * Stop the RTSP server.
     */
    fun stop() {
        running = false
        synchronized(clientLock) {
            activeClient?.disconnect()
            activeClient = null
        }
        playBurstExecutor.shutdownNow()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        runCatching { Log.i(TAG, "RTSP server stopped") }
    }

    /**
     * Get the RTSP URI for this server.
     */
    fun getUri(phoneIp: String): String {
        return "rtsp://$phoneIp:$port$URI_PATH"
    }

    private fun acceptLoop() {
        while (running) {
            try {
                val clientSocket = serverSocket?.accept() ?: break
                Thread({ handleClient(clientSocket) }, "RtspClient").start()
            } catch (e: Exception) {
                if (running) {
                    Log.w(TAG, "RTSP accept error: ${e.message}")
                }
            }
        }
    }

    private fun handleClient(socket: java.net.Socket) {
        socket.tcpNoDelay = true
        Log.i(TAG, "RTSP client connected from ${socket.inetAddress}")

        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val writer = PrintWriter(socket.getOutputStream(), true)

        // Single-client policy: reject or replace.
        synchronized(clientLock) {
            if (activeClient != null) {
                Log.w(TAG, "Replacing existing RTSP client")
                activeClient?.disconnect()
            }
        }

        var sessionActive = false
        var sessionId = generateSessionId()

        try {
            while (running) {
                val requestLine = reader.readLine() ?: break
                if (requestLine.isBlank()) continue

                // Parse method and URI.
                val parts = requestLine.split(" ", limit = 3)
                if (parts.size < 2) continue
                val method = parts[0]
                val uri = parts[1]

                // Read headers (consume until blank line).
                val headers = mutableMapOf<String, String>()
                var line: String?
                while (true) {
                    line = reader.readLine()
                    if (line.isNullOrBlank()) break
                    val colonIdx = line.indexOf(':')
                    if (colonIdx > 0) {
                        headers[line.substring(0, colonIdx).trim().lowercase()] =
                            line.substring(colonIdx + 1).trim()
                    }
                }

                val cseq = headers["cseq"]

                when (method) {
                    "OPTIONS" -> handleOptions(writer, sessionId, cseq)
                    "DESCRIBE" -> handleDescribe(writer, uri, sessionId, cseq)
                    "SETUP" -> {
                        val setupResult = handleSetup(writer, socket, sessionId, headers, cseq)
                        if (setupResult != null) {
                            synchronized(clientLock) {
                                activeClient = setupResult
                            }
                            onClientCountChanged(1)
                        }
                    }
                    "PLAY" -> {
                        sessionActive = handlePlay(writer, sessionId, headers, cseq)
                        if (sessionActive) {
                            requestJoinKeyframeForPlay()
                        }
                    }
                    "TEARDOWN" -> {
                        handleTeardown(writer, sessionId, cseq)
                        synchronized(clientLock) {
                            if (activeClient?.sessionId == sessionId) {
                                activeClient?.disconnect()
                                activeClient = null
                                onClientCountChanged(0)
                            }
                        }
                        sessionActive = false
                    }
                    else -> {
                        sendResponse(writer, "1.0", "501 Not Implemented", cseq)
                        Log.w(TAG, "Unsupported RTSP method: $method")
                    }
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "RTSP client IO error: ${e.message}")
        } finally {
            synchronized(clientLock) {
                if (activeClient?.sessionId == sessionId) {
                    activeClient?.disconnect()
                    activeClient = null
                    onClientCountChanged(0)
                }
            }
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun handleOptions(writer: PrintWriter, sessionId: String, cseq: String?) {
        sendResponse(writer, "1.0", "200 OK", cseq)
        writer.println("Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN")
        writer.println("Session: $sessionId")
        writer.println()
    }

    private fun handleDescribe(writer: PrintWriter, uri: String, sessionId: String, cseq: String?) {
        if (!uri.endsWith(URI_PATH)) {
            sendResponse(writer, "1.0", "404 Not Found", cseq)
            writer.println()
            return
        }

        val sdp = buildSdp()
        sendResponse(writer, "1.0", "200 OK", cseq)
        writer.println("Content-Type: application/sdp")
        writer.println("Content-Length: ${sdp.toByteArray().size}")
        writer.println("Session: $sessionId")
        writer.println()
        writer.print(sdp)
        writer.flush()
    }

    private fun handleSetup(
        writer: PrintWriter,
        socket: java.net.Socket,
        sessionId: String,
        headers: Map<String, String>,
        cseq: String?,
    ): RtspClient? {
        // Parse Transport header for UDP ports.
        val transport = headers["transport"] ?: "*/*"

        // Extract client ports from "client_port=XXXX-YYYY".
        val portMatch = """client_port=(\d+)-?(\d*)""".toRegex().find(transport)
        if (portMatch == null) {
            sendResponse(writer, "1.0", "461 Unsupported Transport", cseq)
            writer.println()
            return null
        }

        val clientRtpPort = portMatch.groupValues[1].toInt()
        val clientRtcpPort = portMatch.groupValues[2].toIntOrNull() ?: (clientRtpPort + 1)

        Log.i(TAG, "SETUP: client RTP=$clientRtpPort RTCP=$clientRtcpPort")

        // Create RTP socket.
        val rtpSocket = try {
            DatagramSocket().apply {
                broadcast = false
            }
        } catch (e: Exception) {
            Log.e(TAG, "RTP socket creation failed", e)
            sendResponse(writer, "1.0", "500 Internal Server Error", cseq)
            writer.println()
            return null
        }

        val destination = InetSocketAddress(
            socket.inetAddress, clientRtpPort
        )

        // Create packetizer.
        var clientRef: RtspClient? = null
        val packetizer = RtpPacketizer(
            rtpSocket = rtpSocket,
            destination = destination,
            onAccessUnitSent = { stats ->
                clientRef?.onRtpAccessUnitSent(stats)
            },
            onSendError = { error ->
                clientRef?.onRtpSendError(error)
            },
        )

        val client = RtspClient(
            sessionId = sessionId,
            destination = destination,
            clientRtpPort = clientRtpPort,
            clientRtcpPort = clientRtcpPort,
            packetizer = packetizer,
        )
        clientRef = client

        // Wire up access unit delivery.
        client.onAccessUnit = { au ->
            packetizer.sendAccessUnit(au)
        }

        val serverRtpPort = rtpSocket.localPort
        val serverRtcpPort = serverRtpPort + 1
        Log.i(TAG, "SETUP: server RTP=$serverRtpPort RTCP=$serverRtcpPort destination=${socket.inetAddress.hostAddress}")

        sendResponse(writer, "1.0", "200 OK", cseq)
        writer.println("Transport: RTP/AVP;unicast;destination=${socket.inetAddress.hostAddress};" +
            "client_port=$clientRtpPort-$clientRtcpPort;server_port=$serverRtpPort-$serverRtcpPort")
        writer.println("Session: $sessionId")
        writer.println()

        return client
    }

    private fun handlePlay(writer: PrintWriter, sessionId: String, headers: Map<String, String>, cseq: String?): Boolean {
        sendResponse(writer, "1.0", "200 OK", cseq)
        writer.println("Session: $sessionId;timeout=60")
        writer.println()
        return true
    }

    private fun handleTeardown(writer: PrintWriter, sessionId: String, cseq: String?) {
        sendResponse(writer, "1.0", "200 OK", cseq)
        writer.println("Session: $sessionId")
        writer.println()
    }

    private fun sendResponse(writer: PrintWriter, version: String, status: String, cseq: String?) {
        writer.println("RTSP/$version $status")
        if (cseq != null) writer.println("CSeq: $cseq")
        writer.println("Server: atomlink-rtsp")
    }

    internal fun requestJoinKeyframeForPlay(): String {
        var passthrough: H264PassthroughController? = null
        val sessionId = synchronized(clientLock) {
            val pt = if (playbackSource == PlaybackSource.PASSTHROUGH) passthroughController else null
            passthrough = pt
            if (pt != null) {
                activeClient?.armJoinKeyframeGateForPassthrough()
                activeClient?.enablePlayback()
                activeClient?.sessionId
            } else {
                activeClient?.enablePlayback()
                null
            }
        }
        val pt = passthrough
        return if (pt != null) {
            val sent = requestSourceKeyframe("PLAY", pt)
            safeLogDebug("PLAY: source keyframe requested burst_index=1 sent=$sent mode=passthrough has_params=${pt.hasParameterSets}")
            if (sessionId != null) {
                schedulePlaySourceKeyframeBurst(sessionId)
            }
            "source:$sent"
        } else {
            val encoder = encoderController
            if (encoder != null) {
                encoder.requestSyncFrame()
                safeLogDebug("PLAY: encoder sync frame requested mode=transcode")
                "encoder:true"
            } else {
                val sent = try {
                    onKeyframeRequested()
                } catch (t: Throwable) {
                    safeLogWarn("PLAY: fallback source keyframe request threw: ${t.message}")
                    false
                }
                safeLogWarn("PLAY: no encoder or passthrough controller; fallback source keyframe requested sent=$sent")
                "source:$sent"
            }
        }
    }

    private fun requestSourceKeyframe(reason: String, passthrough: H264PassthroughController): Boolean {
        return try {
            onKeyframeRequested()
        } catch (t: Throwable) {
            safeLogWarn("$reason: source keyframe request threw: ${t.message} has_params=${passthrough.hasParameterSets}")
            false
        }
    }

    private fun schedulePlaySourceKeyframeBurst(sessionId: String) {
        for (burstIndex in 2..PLAY_SOURCE_IDR_BURST_DELAYS_MS.size) {
            val delayMs = PLAY_SOURCE_IDR_BURST_DELAYS_MS[burstIndex - 1]
            playBurstExecutor.schedule({
                val shouldRequest = synchronized(clientLock) {
                    val client = activeClient
                    client != null && client.sessionId == sessionId && client.isWaitingForJoinKeyframe()
                }
                if (!shouldRequest) {
                    safeLogDebug("PLAY: skipping scheduled source keyframe request burst_index=$burstIndex awaiting_join=false")
                    return@schedule
                }
                val sent = try {
                    onKeyframeRequested()
                } catch (t: Throwable) {
                    safeLogWarn("PLAY: scheduled source keyframe request threw burst_index=$burstIndex error=${t.message}")
                    false
                }
                safeLogDebug("PLAY: scheduled source keyframe requested burst_index=$burstIndex sent=$sent")
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    internal fun setActiveClientForTest(client: RtspClient?) {
        synchronized(clientLock) {
            activeClient = client
        }
    }

    /**
     * Build H.264 SDP for the DESCRIBE response.
     *
     * Prefers passthrough SPS/PPS (source codec params) over encoder SPS/PPS
     * (re-encoded params) when passthrough mode is active.
     */
    internal fun buildSdp(): String {
        val pt = passthroughController
        val enc = encoderController
        val usePassthrough = playbackSource == PlaybackSource.PASSTHROUGH && pt != null
        val sps = if (usePassthrough) pt.getSps() else enc?.getSps()
        val pps = if (usePassthrough) pt.getPps() else enc?.getPps()
        val spsB64 = sps?.let { encodeBase64(it) }
        val ppsB64 = pps?.let { encodeBase64(it) }
        val profileLevelId = if (usePassthrough) {
            pt.getProfileLevelId()
        } else {
            enc?.getProfileLevelId()
        } ?: "42001E"
        val fmtp = if (spsB64 != null && ppsB64 != null) {
            "a=fmtp:96 packetization-mode=1;sprop-parameter-sets=$spsB64,$ppsB64;profile-level-id=$profileLevelId"
        } else {
            "a=fmtp:96 packetization-mode=1;profile-level-id=$profileLevelId"
        }

        return """
            v=0
            o=- 0 0 IN IP4 127.0.0.1
            s=Atom2 Video Stream
            e=none
            t=0 0
            a=control:*
            m=video 0 RTP/AVP 96
            c=IN IP4 0.0.0.0
            b=AS:6000
            a=rtpmap:96 H264/90000
            $fmtp
            a=control:track1
        """.trimIndent()
    }

    private fun prependPassthroughParameterSetsIfNeeded(au: EncodedAccessUnit): EncodedAccessUnit {
        val passthrough = passthroughController ?: return au
        val sps = passthrough.getSps() ?: return au
        val pps = passthrough.getPps() ?: return au
        val hasSps = containsNalType(au.data, 7)
        val hasPps = containsNalType(au.data, 8)
        if (hasSps && hasPps) return au

        val prefixSize = (if (hasSps) 0 else 4 + sps.size) + (if (hasPps) 0 else 4 + pps.size)
        val joined = ByteArray(prefixSize + au.data.size)
        var offset = 0
        if (!hasSps) {
            offset = appendStartCodeNal(joined, offset, sps)
        }
        if (!hasPps) {
            offset = appendStartCodeNal(joined, offset, pps)
        }
        System.arraycopy(au.data, 0, joined, offset, au.data.size)
        return au.copy(data = joined)
    }

    private fun appendStartCodeNal(target: ByteArray, offset: Int, nal: ByteArray): Int {
        target[offset] = 0x00
        target[offset + 1] = 0x00
        target[offset + 2] = 0x00
        target[offset + 3] = 0x01
        System.arraycopy(nal, 0, target, offset + 4, nal.size)
        return offset + 4 + nal.size
    }

    private fun summarizeH264AccessUnit(au: EncodedAccessUnit): String {
        val nalTypes = mutableListOf<String>()
        var packetCount = 0
        var i = 0
        while (i < au.data.size - 4) {
            val sc = findStartCode(au.data, i) ?: break
            val nalOffset = sc.first + sc.second
            if (nalOffset >= au.data.size) break
            val next = findStartCode(au.data, nalOffset + 1)
            val nalEnd = next?.first ?: au.data.size
            val nalSize = nalEnd - nalOffset
            val nalType = au.data[nalOffset].toInt() and 0x1F
            nalTypes += when (nalType) {
                1 -> "P"
                5 -> "IDR"
                6 -> "SEI"
                7 -> "SPS"
                8 -> "PPS"
                9 -> "AUD"
                else -> "t$nalType"
            }
            packetCount += estimateRtpPacketsForNalSize(nalSize)
            i = next?.first ?: break
        }
        val typeSummary = if (nalTypes.isEmpty()) "none" else nalTypes.joinToString(",")
        return "bytes=${au.data.size} nals=${nalTypes.size} nal_types=[$typeSummary] key=${au.isKeyFrame} packets=$packetCount has_sps=${containsNalType(au.data, 7)} has_pps=${containsNalType(au.data, 8)} has_idr=${containsNalType(au.data, 5)}"
    }

    private fun estimateRtpPacketsForNalSize(nalSize: Int, maxPayloadSize: Int = 1400): Int {
        if (nalSize <= 0) return 0
        return if (nalSize <= maxPayloadSize) {
            1
        } else {
            val fragmentPayload = maxPayloadSize - 2
            ((nalSize - 1) + fragmentPayload - 1) / fragmentPayload
        }
    }

    private fun containsNalType(data: ByteArray, nalType: Int): Boolean {
        var i = 0
        while (i < data.size - 4) {
            val sc = findStartCode(data, i) ?: break
            val nalOffset = sc.first + sc.second
            if (nalOffset >= data.size) break
            if ((data[nalOffset].toInt() and 0x1F) == nalType) {
                return true
            }
            val next = findStartCode(data, nalOffset + 1)
            i = next?.first ?: break
        }
        return false
    }

    private fun findStartCode(data: ByteArray, offset: Int): Pair<Int, Int>? {
        for (i in offset until data.size - 2) {
            if ((data[i].toInt() and 0xFF) == 0x00 &&
                (data[i + 1].toInt() and 0xFF) == 0x00) {
                if (i + 3 < data.size && (data[i + 2].toInt() and 0xFF) == 0x00 &&
                    (data[i + 3].toInt() and 0xFF) == 0x01) {
                    return i to 4
                }
                if ((data[i + 2].toInt() and 0xFF) == 0x01) {
                    return i to 3
                }
            }
        }
        return null
    }

    private fun encodeBase64(data: ByteArray): String {
        return java.util.Base64.getEncoder().encodeToString(data)
    }

    private fun newPlayBurstExecutor() = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "RtspPlayBurst").apply { isDaemon = true }
    }

    private fun safeLogDebug(message: String) {
        runCatching { Log.d(TAG, message) }
    }

    private fun safeLogWarn(message: String) {
        runCatching { Log.w(TAG, message) }
    }

    private fun generateSessionId(): String {
        return java.util.UUID.randomUUID().toString().substring(0, 8).uppercase()
    }

    /**
     * Active RTSP client state.
     */
    inner class RtspClient(
        val sessionId: String,
        val destination: InetSocketAddress,
        val clientRtpPort: Int,
        val clientRtcpPort: Int,
        val packetizer: RtpPacketizer,
    ) {
        var onAccessUnit: ((EncodedAccessUnit) -> Unit)? = null
        private var mediaEnabled = false
        private var droppedBeforePlay = 0
        private var waitForJoinKeyframe = false
        private var droppedBeforeJoin = 0
        private var joinAuEvidenceLogged = false
        private var rtpAuEvidenceLogged = 0

        fun enablePlayback() {
            if (!mediaEnabled) {
                mediaEnabled = true
                droppedBeforePlay = 0
                safeLogDebug("RTSP media delivery enabled after PLAY")
            }
        }

        fun armJoinKeyframeGateForPassthrough() {
            waitForJoinKeyframe = true
            droppedBeforeJoin = 0
            joinAuEvidenceLogged = false
            safeLogDebug("PLAY join gate armed: waiting for passthrough IDR")
        }

        fun feedAccessUnit(au: EncodedAccessUnit) {
            if (!mediaEnabled) {
                droppedBeforePlay++
                if (droppedBeforePlay == 1 || droppedBeforePlay % 30 == 0) {
                    safeLogDebug("Dropping AU before PLAY: dropped=$droppedBeforePlay")
                }
                return
            }
            val deliver = if (waitForJoinKeyframe) {
                if (!au.isKeyFrame) {
                    droppedBeforeJoin++
                    if (droppedBeforeJoin == 1 || droppedBeforeJoin % 30 == 0) {
                        safeLogDebug("Dropping pre-IDR passthrough AU while waiting for join keyframe: dropped=$droppedBeforeJoin")
                    }
                    null
                } else {
                    waitForJoinKeyframe = false
                    val joined = prependPassthroughParameterSetsIfNeeded(au)
                    val prepended = joined.data.size != au.data.size
                    safeLogDebug(
                        "Join gate released on passthrough IDR: dropped_before_keyframe=$droppedBeforeJoin prepended_params=$prepended"
                    )
                    safeLogDebug("Join AU evidence: ${summarizeH264AccessUnit(joined)} prepended_params=$prepended")
                    joinAuEvidenceLogged = true
                    droppedBeforeJoin = 0
                    joined
                }
            } else {
                au
            }
            if (deliver != null) {
                if (!joinAuEvidenceLogged) {
                    safeLogDebug("First passthrough AU after PLAY without gate evidence: ${summarizeH264AccessUnit(deliver)}")
                    joinAuEvidenceLogged = true
                }
                onAccessUnit?.invoke(deliver)
            }
        }

        fun isWaitingForJoinKeyframe(): Boolean {
            return waitForJoinKeyframe
        }

        fun isPlaybackEnabled(): Boolean {
            return mediaEnabled
        }

        fun onRtpAccessUnitSent(stats: RtpAccessUnitSendStats) {
            val shouldLog = rtpAuEvidenceLogged < 8 || stats.sendErrors > 0 || stats.sentPackets != stats.attemptedPackets
            if (shouldLog) {
                val packetTrace = stats.firstPackets.joinToString(prefix = "[", postfix = "]") { trace ->
                    "seq=${trace.sequenceNumber},ts=${trace.timestamp},m=${trace.marker},bytes=${trace.payloadBytes},nal=${trace.nalType},fuS=${trace.fuStart},fuE=${trace.fuEnd},sent=${trace.sent}"
                }
                val message = "RTP AU sent session=$sessionId dest=${destination.address.hostAddress}:$clientRtpPort " +
                    "au_bytes=${stats.auBytes} nals=${stats.nalCount} key=${stats.keyFrame} pts_us=${stats.ptsUs} " +
                    "packets=${stats.sentPackets}/${stats.attemptedPackets} errors=${stats.sendErrors} " +
                    "seq=${stats.firstSequenceNumber}-${stats.lastSequenceNumber} ts=${stats.timestamp} marker_packets=${stats.markerPackets} " +
                    "first_packets=$packetTrace"
                if (stats.sendErrors > 0 || stats.sentPackets != stats.attemptedPackets) {
                    safeLogWarn(message)
                } else {
                    safeLogDebug(message)
                }
                rtpAuEvidenceLogged++
            }
        }

        fun onRtpSendError(error: Exception) {
            safeLogWarn("RTP send error session=$sessionId dest=${destination.address.hostAddress}:$clientRtpPort error=${error.javaClass.simpleName}:${error.message}")
        }

        fun disconnect() {
            packetizer.close()
            Log.i(TAG, "RTSP client disconnected ($sessionId)")
        }
    }
}
