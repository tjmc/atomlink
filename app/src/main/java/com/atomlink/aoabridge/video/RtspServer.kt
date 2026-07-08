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
    private var onKeyframeRequested: () -> Unit = {},
) {

    companion object {
        private const val TAG = "RtspServer"
        private const val URI_PATH = "/atom2"
    }

    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false

    // Single active client.
    private var activeClient: RtspClient? = null
    private val clientLock = Any()

    // Encoder reference for SDP + sync-frame.
    private var encoderController: EncoderController? = null

    // Passthrough reference for SDP (source SPS/PPS, no sync-frame control).
    @Volatile private var passthroughController: H264PassthroughController? = null

    /**
     * Set the encoder controller for SDP generation and sync-frame requests.
     */
    fun setEncoder(encoder: EncoderController) {
        encoderController = encoder
        // Clear passthrough when encoder is set (transcode mode).
        passthroughController = null
    }

    /**
     * Set the passthrough controller for SDP generation when using H.264 passthrough.
     * Clears the encoder reference.
     */
    fun setPassthrough(passthrough: H264PassthroughController) {
        passthroughController = passthrough
        encoderController = null
    }

    /**
     * Set a callback to request a source keyframe (IDR) from the drone.
     * Used in passthrough mode when QGC sends PLAY.
     */
    fun setKeyframeRequester(callback: () -> Unit) {
        onKeyframeRequested = callback
    }

    /**
     * Feed an encoded access unit to the active RTSP client (if any).
     * Called from the encoder output path.
     */
    fun feedAccessUnit(au: EncodedAccessUnit) {
        synchronized(clientLock) {
            activeClient?.feedAccessUnit(au)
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
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        Log.i(TAG, "RTSP server stopped")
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
                            // Trigger encoder sync-frame for deterministic client join.
                            if (encoderController != null) {
                                encoderController?.requestSyncFrame()
                                Log.d(TAG, "PLAY: encoder sync frame requested")
                            } else {
                                // Passthrough mode: request source IDR from drone.
                                onKeyframeRequested()
                                Log.d(TAG, "PLAY: source keyframe requested")
                            }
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
        val packetizer = RtpPacketizer(
            rtpSocket = rtpSocket,
            destination = destination,
        )

        val client = RtspClient(
            sessionId = sessionId,
            destination = destination,
            clientRtpPort = clientRtpPort,
            clientRtcpPort = clientRtcpPort,
            packetizer = packetizer,
        )

        // Wire up access unit delivery.
        client.onAccessUnit = { au ->
            packetizer.sendAccessUnit(au)
        }

        sendResponse(writer, "1.0", "200 OK", cseq)
        writer.println("Transport: RTP/AVP;UNICAST;destination=${socket.inetAddress.hostAddress};" +
            "client_port=$clientRtpPort-$clientRtcpPort")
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

    /**
     * Build H.264 SDP for the DESCRIBE response.
     *
     * Prefers passthrough SPS/PPS (source codec params) over encoder SPS/PPS
     * (re-encoded params) when passthrough mode is active.
     */
    private fun buildSdp(): String {
        // Prefer passthrough source params, fall back to encoder params.
        val pt = passthroughController
        val enc = encoderController
        val sps = pt?.getSps() ?: enc?.getSps()
        val pps = pt?.getPps() ?: enc?.getPps()
        val spsB64 = sps?.let { encodeBase64(it) }
        val ppsB64 = pps?.let { encodeBase64(it) }
        val profileLevelId = pt?.getProfileLevelId() ?: enc?.getProfileLevelId() ?: "42001E"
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

    private fun encodeBase64(data: ByteArray): String {
        return java.util.Base64.getEncoder().encodeToString(data)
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

        fun feedAccessUnit(au: EncodedAccessUnit) {
            onAccessUnit?.invoke(au)
        }

        fun disconnect() {
            packetizer.close()
            Log.i(TAG, "RTSP client disconnected ($sessionId)")
        }
    }
}
