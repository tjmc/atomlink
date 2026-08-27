package com.atomlink.aoabridge.video

import android.util.Log
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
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
 *  - SETUP (RTP-over-UDP or RTP-over-RTSP/TCP interleaved)
 *  - PLAY
 *  - TEARDOWN
 *
 * RTP/UDP is preferred for QGC live video to avoid TCP interleaved
 * head-of-line blocking; interleaved TCP remains supported as fallback.
 * No authentication, no RTCP, and single-track video only.
 * Multiple concurrent clients are supported; each AU fans out to every
 * active client's RTP path.
 *
 * URI: rtsp://<phone_ip>:8554/atom2
 */
private class RtspConnectionWriter(
    private val output: OutputStream,
) {
    private val writeLock = Any()

    fun sendResponse(
        version: String,
        status: String,
        cseq: String?,
        headers: List<String> = emptyList(),
        body: String? = null,
    ) {
        synchronized(writeLock) {
            val builder = StringBuilder()
            builder.append("RTSP/").append(version).append(' ').append(status).append("\r\n")
            if (cseq != null) {
                builder.append("CSeq: ").append(cseq).append("\r\n")
            }
            builder.append("Server: atomlink-rtsp\r\n")
            for (header in headers) {
                builder.append(header).append("\r\n")
            }
            builder.append("\r\n")
            output.write(builder.toString().toByteArray(Charsets.US_ASCII))
            if (body != null) {
                output.write(body.toByteArray(Charsets.US_ASCII))
            }
            output.flush()
        }
    }

    fun sendInterleaved(channel: Int, payload: ByteArray) {
        synchronized(writeLock) {
            val header = byteArrayOf(
                '$'.code.toByte(),
                channel.toByte(),
                ((payload.size ushr 8) and 0xFF).toByte(),
                (payload.size and 0xFF).toByte(),
            )
            output.write(header)
            output.write(payload)
            output.flush()
        }
    }
}

/**
 * Typed events produced by [RtspFrameReader].
 *
 * The RTSP interleaved protocol (RFC 2326 §10.12) multiplexes binary
 * RTP/RTCP frames (prefixed with `$`) and text RTSP request messages on the
 * same TCP connection. This sealed class represents one parsed unit from
 * either stream.
 */
internal sealed class RtspReadEvent {
    data class Request(
        val requestLine: String,
        val headers: Map<String, String>,
    ) : RtspReadEvent()

    data class Interleaved(
        val channel: Int,
        val payload: ByteArray,
    ) : RtspReadEvent()
}

/**
 * Binary-aware RTSP request reader that handles interleaved `$` frames.
 *
 * RTSP over TCP with interleaved transport (RFC 2326 §10.12) multiplexes
 * binary RTP/RTCP data on the same socket as text RTSP messages. A standard
 * [java.io.BufferedReader] / [java.io.InputStreamReader] cannot be used
 * because:
 *
 *  - `InputStreamReader` decodes bytes through a `CharsetDecoder`, corrupting
 *    binary payloads that contain bytes ≥ 0x80.
 *  - `readLine()` splits on `\n` / `\r` bytes that appear inside binary
 *    payloads, desynchronising the parser.
 *  - `BufferedReader` reads ahead at the char level, consuming bytes that
 *    belong to the next frame.
 *
 * This reader operates on raw bytes via [BufferedInputStream] and dispatches:
 *
 *  - First byte `$` (0x24) → interleaved binary frame
 *  - Any other first byte → ASCII RTSP request line + headers
 */
internal class RtspFrameReader(input: InputStream) {

    private val input = BufferedInputStream(input)

    /**
     * Read the next event from the stream.
     *
     * @return the next [RtspReadEvent], or `null` on clean EOF between events.
     * @throws IOException if EOF occurs mid-frame or on I/O error.
     */
    fun readEvent(): RtspReadEvent? {
        val first = input.read()
        if (first < 0) return null

        return if (first == '$'.code) {
            readInterleavedFrame()
        } else {
            readRequest(firstByte = first)
        }
    }

    private fun readInterleavedFrame(): RtspReadEvent.Interleaved {
        val channel = readByteOrThrow()
        val hi = readByteOrThrow()
        val lo = readByteOrThrow()
        val length = (hi shl 8) or lo
        val payload = ByteArray(length)
        readFullyOrThrow(payload)
        return RtspReadEvent.Interleaved(channel, payload)
    }

    private fun readRequest(firstByte: Int): RtspReadEvent.Request {
        val requestLine = readAsciiLine(firstByte) ?: throw IOException("EOF reading RTSP request line")
        // TODO: consume Content-Length body if present to prevent desync.
        //       No known RTSP client sends request bodies for methods this
        //       server handles (OPTIONS/DESCRIBE/SETUP/PLAY/TEARDOWN).
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readAsciiLine() ?: break
            if (line.isEmpty()) break
            val colonIdx = line.indexOf(':')
            if (colonIdx > 0) {
                headers[line.substring(0, colonIdx).trim().lowercase()] =
                    line.substring(colonIdx + 1).trim()
            }
        }
        return RtspReadEvent.Request(requestLine, headers)
    }

    /**
     * Read a CRLF- or LF-terminated ASCII line from raw bytes.
     *
     * Accepts `\r\n`, bare `\n`, and bare `\r` as line terminators to match
     * the behaviour of [java.io.BufferedReader.readLine].
     *
     * @param firstByte if non-negative, used as the already-consumed first byte.
     * @return the line content (excluding terminator), or `null` on EOF.
     */
    private fun readAsciiLine(firstByte: Int = -1): String? {
        val sb = StringBuilder()
        if (firstByte >= 0) sb.append(firstByte.toChar())
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            when (b) {
                '\r'.code -> {
                    // Consume optional following LF.
                    input.mark(1)
                    val next = input.read()
                    if (next >= 0 && next != '\n'.code) input.reset()
                    return sb.toString()
                }
                '\n'.code -> return sb.toString()
                else -> sb.append(b.toChar())
            }
        }
    }

    private fun readByteOrThrow(): Int {
        val b = input.read()
        if (b < 0) throw IOException("EOF in interleaved frame header")
        return b
    }

    private fun readFullyOrThrow(buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw IOException("EOF in interleaved frame payload")
            off += n
        }
    }
}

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
        // Prefer RTSP/RTP over UDP for live video. Field logs with QGC over
        // interleaved TCP showed healthy source video but client AU queue
        // drops and 70-100ms socket stalls from head-of-line blocking. UDP
        // lets live video drop late/lost packets instead of backing up the
        // RTSP control socket. TCP interleaved remains supported as fallback
        // for clients that request it explicitly.
        private const val ALLOW_RTSP_UDP_TRANSPORT = true
        private const val RTP_SEND_ERROR_LOG_CAP = 8
        private const val IDR_PARAM_PREPEND_LOG_CAP = 4
        private const val DROP_RECOVERY_IDR_MIN_INTERVAL_MS = 1_000L
        // Fix C: cap recovery-IDR trace log lines so bursty recovery activity
        // can't flood logcat, while still giving enough samples per session
        // to characterize request->keyframe latency and prepend behavior.
        private const val RECOVERY_TRACE_LOG_CAP = 24
        private val PLAY_SOURCE_IDR_BURST_DELAYS_MS = longArrayOf(0L, 150L, 350L)
    }

    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false

    // Active RTSP clients keyed by RTSP session id. Each client owns its own
    // AU sender/packetizer so slow clients backpressure independently.
    private val activeClients = LinkedHashMap<String, RtspClient>()
    private val clientLock = Any()

    @Volatile private var playbackSource = PlaybackSource.ENCODER

    // Encoder reference for SDP + sync-frame.
    private var encoderController: EncoderController? = null

    // Passthrough reference for SDP (source SPS/PPS, no sync-frame control).
    @Volatile private var passthroughController: H264PassthroughController? = null

    // Small delayed source-IDR burst for RTSP PLAY late-join recovery.
    private var playBurstExecutor = newPlayBurstExecutor()

    @Volatile private var lastDropRecoveryIdrRequestMs = 0L

    // Fix C: single-slot recovery-IDR request trace. Set when RtspServer
    // itself requests a source keyframe (PLAY, source_switch, rtsp_queue_drop);
    // consumed and logged by the next keyframe that reaches an RtspClient.
    // Diagnostic-only: with multiple concurrent clients the newest request
    // supersedes the slot and any client's next keyframe consumes it.
    @Volatile private var pendingRecoveryTrace: RecoveryTrace? = null
    @Volatile private var recoveryTraceLogs = 0

    /**
     * Reason string of the currently pending recovery-IDR trace, or null if
     * none is pending. Exposed for tests that verify request/consume flow.
     */
    internal fun getPendingRecoveryTraceReasonForTest(): String? = pendingRecoveryTrace?.reason

    private data class RecoveryTrace(
        val reason: String,
        val requestedAtNs: Long,
        val sent: Boolean,
        val sourceIdrRequestCount: Long,
    )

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
            val clients = activeClients.values.filter { it.isPlaybackEnabled() }
            if (passthrough == null || clients.isEmpty()) {
                null
            } else {
                clients.forEach { it.armJoinKeyframeGateForPassthrough() }
                clients.firstOrNull()?.sessionId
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
                activeClients.values.forEach { it.feedAccessUnit(au) }
            }
        }
    }

    /**
     * Feed an encoded access unit from source H.264 passthrough.
     */
    fun feedPassthroughAccessUnit(au: EncodedAccessUnit) {
        synchronized(clientLock) {
            if (playbackSource == PlaybackSource.PASSTHROUGH) {
                activeClients.values.forEach { it.feedAccessUnit(au) }
            }
        }
    }

    /** Current active RTSP media session count. */
    fun getClientCount(): Int {
        synchronized(clientLock) {
            return activeClients.size
        }
    }

    internal fun stats(): Stats {
        synchronized(clientLock) {
            val clients = activeClients.values.toList()
            val firstClient = clients.firstOrNull()
            return Stats(
                activeClientCount = clients.size,
                activeSessionId = firstClient?.sessionId,
                playbackSource = playbackSource,
                senderStats = firstClient?.accessUnitSender?.stats(),
            )
        }
    }

    internal data class Stats(
        val activeClientCount: Int,
        val activeSessionId: String?,
        val playbackSource: PlaybackSource,
        val senderStats: AsyncAccessUnitSender.Stats?,
    )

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
            activeClients.values.forEach { it.disconnect() }
            activeClients.clear()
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

    internal sealed class SetupTransport {
        data class Udp(
            val clientRtpPort: Int,
            val clientRtcpPort: Int,
        ) : SetupTransport()

        data class TcpInterleaved(
            val rtpChannel: Int,
            val rtcpChannel: Int,
        ) : SetupTransport()
    }

    internal fun parseSetupTransport(transportHeader: String): SetupTransport? {
        val tcp = transportHeader.contains("RTP/AVP/TCP", ignoreCase = true)
        return if (tcp) {
            val match = """interleaved=(\d+)-?(\d*)""".toRegex(RegexOption.IGNORE_CASE).find(transportHeader)
                ?: return null
            val rtpChannel = match.groupValues[1].toInt()
            val rtcpChannel = match.groupValues[2].toIntOrNull() ?: (rtpChannel + 1)
            SetupTransport.TcpInterleaved(rtpChannel = rtpChannel, rtcpChannel = rtcpChannel)
        } else {
            val match = """client_port=(\d+)-?(\d*)""".toRegex(RegexOption.IGNORE_CASE).find(transportHeader)
                ?: return null
            val clientRtpPort = match.groupValues[1].toInt()
            val clientRtcpPort = match.groupValues[2].toIntOrNull() ?: (clientRtpPort + 1)
            SetupTransport.Udp(clientRtpPort = clientRtpPort, clientRtcpPort = clientRtcpPort)
        }
    }

    internal fun isSetupTransportSupported(transport: SetupTransport): Boolean {
        return when (transport) {
            is SetupTransport.Udp -> ALLOW_RTSP_UDP_TRANSPORT
            is SetupTransport.TcpInterleaved -> true
        }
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

        val reader = RtspFrameReader(socket.getInputStream())
        val writer = RtspConnectionWriter(socket.getOutputStream())

        // Single-client policy: only replace on SETUP, NOT on TCP accept.
        // Some clients (QGC, ffprobe, mpv configuration-testing) open probe
        // connections that do OPTIONS/DESCRIBE and close without SETUP.
        // Kicking the active client on TCP accept caused the real player to
        // die whenever any probe touched the URL. The replace decision now
        // happens in the SETUP path once we know the new connection actually
        // wants a media session.
        //

        var sessionActive = false
        var sessionId = generateSessionId()
        var interleavedFramesReceived = 0

        try {
            while (running) {
                val event = reader.readEvent() ?: break

                when (event) {
                    is RtspReadEvent.Interleaved -> {
                        if (interleavedFramesReceived < 4) {
                            safeLogDebug("RTSP interleaved frame from client: ch=${event.channel} bytes=${event.payload.size}")
                        }
                        interleavedFramesReceived++
                        continue
                    }
                    is RtspReadEvent.Request -> { /* handled below */ }
                }

                val parts = event.requestLine.split(" ", limit = 3)
                if (parts.size < 2) continue
                val method = parts[0]
                val uri = parts[1]
                val headers = event.headers
                val cseq = headers["cseq"]

                when (method) {
                    "OPTIONS" -> handleOptions(writer, sessionId, cseq)
                    "DESCRIBE" -> handleDescribe(writer, uri, sessionId, cseq)
                    "SETUP" -> {
                        val setupResult = handleSetup(writer, socket, sessionId, headers, cseq)
                        if (setupResult != null) {
                            val count = registerClientAfterSetup(sessionId, setupResult)
                            onClientCountChanged(count)
                        }
                    }
                    "PLAY" -> {
                        sessionActive = handlePlay(writer, sessionId, headers, cseq)
                        if (sessionActive) {
                            requestJoinKeyframeForPlay(sessionId)
                        }
                    }
                    "TEARDOWN" -> {
                        handleTeardown(writer, sessionId, cseq)
                        val count = synchronized(clientLock) {
                            activeClients.remove(sessionId)?.disconnect()
                            activeClients.size
                        }
                        onClientCountChanged(count)
                        sessionActive = false
                    }
                    else -> {
                        writer.sendResponse(version = "1.0", status = "501 Not Implemented", cseq = cseq)
                        Log.w(TAG, "Unsupported RTSP method: $method")
                    }
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "RTSP client IO error: ${e.message}")
        } finally {
            val count = synchronized(clientLock) {
                activeClients.remove(sessionId)?.disconnect()
                activeClients.size
            }
            onClientCountChanged(count)
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun handleOptions(writer: RtspConnectionWriter, sessionId: String, cseq: String?) {
        writer.sendResponse(
            version = "1.0",
            status = "200 OK",
            cseq = cseq,
            headers = listOf(
                "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN",
                "Session: $sessionId",
            ),
        )
    }

    private fun handleDescribe(writer: RtspConnectionWriter, uri: String, sessionId: String, cseq: String?) {
        if (!uri.endsWith(URI_PATH)) {
            writer.sendResponse(version = "1.0", status = "404 Not Found", cseq = cseq)
            return
        }

        val sdp = buildSdp()
        writer.sendResponse(
            version = "1.0",
            status = "200 OK",
            cseq = cseq,
            headers = listOf(
                "Content-Type: application/sdp",
                "Content-Length: ${sdp.toByteArray().size}",
                "Session: $sessionId",
            ),
            body = sdp,
        )
    }

    private fun handleSetup(
        writer: RtspConnectionWriter,
        socket: java.net.Socket,
        sessionId: String,
        headers: Map<String, String>,
        cseq: String?,
    ): RtspClient? {
        val transportHeader = headers["transport"] ?: "*/*"
        val transport = parseSetupTransport(transportHeader)
        if (transport == null) {
            writer.sendResponse(version = "1.0", status = "461 Unsupported Transport", cseq = cseq)
            return null
        }
        if (!isSetupTransportSupported(transport)) {
            Log.i(TAG, "SETUP: rejecting unsupported transport transport=$transport")
            writer.sendResponse(version = "1.0", status = "461 Unsupported Transport", cseq = cseq)
            return null
        }

        val client = when (transport) {
            is SetupTransport.Udp -> {
                Log.i(TAG, "SETUP: UDP client RTP=${transport.clientRtpPort} RTCP=${transport.clientRtcpPort}")
                buildUdpClient(
                    socket = socket,
                    sessionId = sessionId,
                    clientRtpPort = transport.clientRtpPort,
                    clientRtcpPort = transport.clientRtcpPort,
                ) ?: run {
                    writer.sendResponse(version = "1.0", status = "500 Internal Server Error", cseq = cseq)
                    return null
                }
            }
            is SetupTransport.TcpInterleaved -> {
                Log.i(TAG, "SETUP: TCP interleaved RTP=${transport.rtpChannel} RTCP=${transport.rtcpChannel}")
                buildTcpInterleavedClient(
                    writer = writer,
                    socket = socket,
                    sessionId = sessionId,
                    rtpChannel = transport.rtpChannel,
                    rtcpChannel = transport.rtcpChannel,
                )
            }
        }

        val responseTransport = when (transport) {
            is SetupTransport.Udp -> {
                val serverRtpPort = client.packetizerLocalPort ?: 0
                val serverRtcpPort = if (serverRtpPort > 0) serverRtpPort + 1 else 0
                Log.i(TAG, "SETUP: server RTP=$serverRtpPort RTCP=$serverRtcpPort destination=${socket.inetAddress.hostAddress}")
                "Transport: RTP/AVP;unicast;destination=${socket.inetAddress.hostAddress};" +
                    "client_port=${transport.clientRtpPort}-${transport.clientRtcpPort};server_port=$serverRtpPort-$serverRtcpPort"
            }
            is SetupTransport.TcpInterleaved -> {
                "Transport: RTP/AVP/TCP;unicast;interleaved=${transport.rtpChannel}-${transport.rtcpChannel}"
            }
        }

        writer.sendResponse(
            version = "1.0",
            status = "200 OK",
            cseq = cseq,
            headers = listOf(
                responseTransport,
                "Session: $sessionId",
            ),
        )

        return client
    }

    private fun buildUdpClient(
        socket: java.net.Socket,
        sessionId: String,
        clientRtpPort: Int,
        clientRtcpPort: Int,
    ): RtspClient? {
        val rtpSocket = try {
            DatagramSocket().apply {
                broadcast = false
            }
        } catch (e: Exception) {
            Log.e(TAG, "RTP socket creation failed", e)
            return null
        }

        val destination = InetSocketAddress(socket.inetAddress, clientRtpPort)
        var clientRef: RtspClient? = null
        val packetizer = RtpPacketizer(
            rtpSocket = rtpSocket,
            destination = destination,
            onAccessUnitSent = { stats -> clientRef?.onRtpAccessUnitSent(stats) },
            onSendError = { error -> clientRef?.onRtpSendError(error) },
        )
        val client = RtspClient(
            sessionId = sessionId,
            destination = destination,
            clientRtpPort = clientRtpPort,
            clientRtcpPort = clientRtcpPort,
            packetizer = packetizer,
            transportDescription = "udp:${socket.inetAddress.hostAddress}:$clientRtpPort",
            packetizerLocalPort = rtpSocket.localPort,
        )
        clientRef = client
        // Fix B: UDP has no head-of-line blocking; the 30ms AU pacing was a
        // TCP-interleaved smoothing hack. On UDP it just adds ~80-110ms of
        // sender-side queue delay after any source burst, causing P-frame
        // queue drops observed in session 132809. Disable pacing for UDP so
        // bursts flush at socket speed; loss (if any) shows up as packet loss
        // at the client instead of stale-queue drops on our side.
        attachAccessUnitSender(client, packetizer, sessionId, minSendGapNs = 0L)
        return client
    }

    private fun buildTcpInterleavedClient(
        writer: RtspConnectionWriter,
        socket: java.net.Socket,
        sessionId: String,
        rtpChannel: Int,
        rtcpChannel: Int,
    ): RtspClient {
        val destination = InetSocketAddress(socket.inetAddress, 0)
        var clientRef: RtspClient? = null
        val packetizer = createTcpInterleavedPacketizer(
            controlSocket = socket,
            writeInterleaved = { packet -> writer.sendInterleaved(rtpChannel, packet) },
            onAccessUnitSent = { stats -> clientRef?.onRtpAccessUnitSent(stats) },
            onSendError = { error -> clientRef?.onRtpSendError(error) },
        )
        val client = RtspClient(
            sessionId = sessionId,
            destination = destination,
            clientRtpPort = rtpChannel,
            clientRtcpPort = rtcpChannel,
            packetizer = packetizer,
            transportDescription = "tcp:${socket.inetAddress.hostAddress}:interleaved=$rtpChannel-$rtcpChannel",
            packetizerLocalPort = null,
        )
        clientRef = client
        attachAccessUnitSender(client, packetizer, sessionId, minSendGapNs = AsyncAccessUnitSender.DEFAULT_MIN_SEND_GAP_NS)
        return client
    }

    internal fun attachAccessUnitSender(
        client: RtspClient,
        packetizer: RtpPacketizer,
        sessionId: String,
        minSendGapNs: Long,
    ) {
        val accessUnitSender = AsyncAccessUnitSender(
            minSendGapNs = minSendGapNs,
            sendAccessUnit = { au ->
                packetizer.sendAccessUnit(au)
            },
            closeSendTarget = {
                packetizer.close()
            },
            onDrop = { event ->
                client.onRtpQueueDrop(event)
                requestDropRecoveryKeyframeIfNeeded(sessionId, event)
            },
            threadName = "RtspAuSender-$sessionId",
        )
        client.accessUnitSender = accessUnitSender
        client.onAccessUnit = { au ->
            accessUnitSender.offer(au)
        }
    }

    private fun handlePlay(writer: RtspConnectionWriter, sessionId: String, headers: Map<String, String>, cseq: String?): Boolean {
        writer.sendResponse(
            version = "1.0",
            status = "200 OK",
            cseq = cseq,
            headers = listOf("Session: $sessionId;timeout=60"),
        )
        return true
    }

    private fun handleTeardown(writer: RtspConnectionWriter, sessionId: String, cseq: String?) {
        writer.sendResponse(
            version = "1.0",
            status = "200 OK",
            cseq = cseq,
            headers = listOf("Session: $sessionId"),
        )
    }

    internal fun requestJoinKeyframeForPlay(sessionId: String): String {
        var passthrough: H264PassthroughController? = null
        val joinedSessionId = synchronized(clientLock) {
            val pt = if (playbackSource == PlaybackSource.PASSTHROUGH) passthroughController else null
            val client = activeClients[sessionId]
            passthrough = pt
            if (pt != null) {
                client?.armJoinKeyframeGateForPassthrough()
                client?.enablePlayback()
                client?.sessionId
            } else {
                client?.enablePlayback()
                null
            }
        }
        val pt = passthrough
        return if (pt != null) {
            val sent = requestSourceKeyframe("PLAY", pt)
            safeLogDebug("PLAY: source keyframe requested burst_index=1 sent=$sent mode=passthrough has_params=${pt.hasParameterSets}")
            if (joinedSessionId != null) {
                schedulePlaySourceKeyframeBurst(joinedSessionId)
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
        val sent = try {
            onKeyframeRequested()
        } catch (t: Throwable) {
            safeLogWarn("$reason: source keyframe request threw: ${t.message} has_params=${passthrough.hasParameterSets}")
            markRecoveryTrace(reason, sent = false)
            return false
        }
        markRecoveryTrace(reason, sent = sent)
        return sent
    }

    private fun markRecoveryTrace(reason: String, sent: Boolean) {
        // Overwrite: the newest request is the one users care about tracing.
        // If a previous request hadn't been consumed yet, log it as unmatched
        // so we can see when recovery requests stack without a keyframe reply.
        val previous = pendingRecoveryTrace
        if (previous != null && recoveryTraceLogs < RECOVERY_TRACE_LOG_CAP) {
            recoveryTraceLogs++
            safeLogWarn(
                "Recovery IDR trace unmatched reason=${previous.reason} sent=${previous.sent} " +
                    "age_ms=${(System.nanoTime() - previous.requestedAtNs) / 1_000_000L} " +
                    "superseded_by=$reason"
            )
        }
        pendingRecoveryTrace = RecoveryTrace(
            reason = reason,
            requestedAtNs = System.nanoTime(),
            sent = sent,
            sourceIdrRequestCount = 0L,
        )
    }

    private fun consumeRecoveryTraceOnKeyframe(sessionId: String, au: EncodedAccessUnit, prepended: Boolean) {
        val trace = pendingRecoveryTrace ?: return
        pendingRecoveryTrace = null
        if (recoveryTraceLogs >= RECOVERY_TRACE_LOG_CAP) return
        recoveryTraceLogs++
        val latencyMs = (System.nanoTime() - trace.requestedAtNs) / 1_000_000L
        val suffix = if (recoveryTraceLogs == RECOVERY_TRACE_LOG_CAP) " (further trace logs suppressed)" else ""
        safeLogWarn(
            "Recovery IDR trace reason=${trace.reason} sent=${trace.sent} " +
                "latency_ms=$latencyMs session=$sessionId prepended_params=$prepended " +
                "au_bytes=${au.data.size} pts_us=${au.ptsUs}$suffix"
        )
    }

    private fun requestDropRecoveryKeyframeIfNeeded(sessionId: String, event: AccessUnitQueueDropEvent) {
        val passthrough = if (playbackSource == PlaybackSource.PASSTHROUGH) passthroughController else null
        if (passthrough == null || !passthrough.hasParameterSets) return
        val nowMs = System.currentTimeMillis()
        val shouldRequest = synchronized(clientLock) {
            val client = activeClients[sessionId]
            if (client == null || !client.isPlaybackEnabled()) {
                false
            } else if (nowMs - lastDropRecoveryIdrRequestMs < DROP_RECOVERY_IDR_MIN_INTERVAL_MS) {
                false
            } else {
                lastDropRecoveryIdrRequestMs = nowMs
                true
            }
        }
        if (!shouldRequest) return
        val sent = requestSourceKeyframe("rtsp_queue_drop", passthrough)
        safeLogWarn(
            "RTSP queue drop recovery IDR requested session=$sessionId sent=$sent " +
                "dropped_queued=${event.droppedQueued} dropped_incoming=${event.droppedIncoming} " +
                "incoming_key=${event.incomingKeyFrame} queue_after=${event.queueSizeAfter}"
        )
    }

    private fun schedulePlaySourceKeyframeBurst(sessionId: String) {
        for (burstIndex in 2..PLAY_SOURCE_IDR_BURST_DELAYS_MS.size) {
            val delayMs = PLAY_SOURCE_IDR_BURST_DELAYS_MS[burstIndex - 1]
            playBurstExecutor.schedule({
                val shouldRequest = synchronized(clientLock) {
                    val client = activeClients[sessionId]
                    client != null && client.isWaitingForJoinKeyframe()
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

    /**
     * Register a freshly built client after a successful SETUP.
     *
     * If the same session id already has a client, that is a re-SETUP on the
     * same TCP connection (session ids are per-connection). The old client
     * must be retired WITHOUT closing its transport in that case: a
     * TCP-interleaved client's disconnect() closes the control socket, which
     * is shared with the just-registered replacement and would kill it.
     * Old UDP clients own their RTP socket, so their transport can be closed.
     */
    internal fun registerClientAfterSetup(sessionId: String, client: RtspClient): Int {
        synchronized(clientLock) {
            val previous = activeClients.remove(sessionId)
            previous?.disconnect(closeTransport = previous.packetizerLocalPort != null)
            activeClients[sessionId] = client
            return activeClients.size
        }
    }

    internal fun setActiveClientForTest(client: RtspClient?) {
        synchronized(clientLock) {
            activeClients.clear()
            if (client != null) {
                activeClients[client.sessionId] = client
            }
        }
    }

    internal fun addActiveClientForTest(client: RtspClient) {
        synchronized(clientLock) {
            activeClients[client.sessionId] = client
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
            a=framerate:${EncoderController.SOURCE_FPS}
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

    private fun closeSocketQuietly(socket: java.net.Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
            // Already closed or racing another close; nothing to do.
        }
    }

    /**
     * Build the [RtpPacketizer] used for RTSP interleaved TCP transport.
     *
     * The control [socket] carries both RTSP requests/responses and the RTP
     * media stream (RFC 2326 §10.12). Closing that socket is the only reliable
     * way to unblock a sender stuck in [java.io.OutputStream.write] under TCP
     * backpressure and to unblock the reader thread's [java.io.InputStream.read].
     * [Thread.interrupt] does not unblock native socket I/O.
     *
     * Exposed as `internal` so unit tests can guard the closeTarget wiring
     * against regressing back to a no-op.
     */
    internal fun createTcpInterleavedPacketizer(
        controlSocket: java.net.Socket,
        writeInterleaved: (ByteArray) -> Unit,
        onAccessUnitSent: (RtpAccessUnitSendStats) -> Unit = {},
        onSendError: (Exception) -> Unit = {},
    ): RtpPacketizer {
        return RtpPacketizer(
            packetSink = writeInterleaved,
            closeTarget = { closeSocketQuietly(controlSocket) },
            onAccessUnitSent = onAccessUnitSent,
            onSendError = onSendError,
        )
    }

    private fun safeLogDebug(message: String) {
        runCatching { Log.d(TAG, message) }
    }

    private fun safeLogInfo(message: String) {
        runCatching { Log.i(TAG, message) }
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
        val transportDescription: String = "${destination.address.hostAddress}:$clientRtpPort",
        val packetizerLocalPort: Int? = null,
    ) {
        var onAccessUnit: ((EncodedAccessUnit) -> Unit)? = null
        internal var accessUnitSender: AsyncAccessUnitSender? = null
        private var mediaEnabled = false
        private var droppedBeforePlay = 0
        private var waitForJoinKeyframe = false
        private var droppedBeforeJoin = 0
        private var joinAuEvidenceLogged = false
        private var rtpAuEvidenceLogged = 0
        private var rtpQueueDropLogs = 0
        private var rtpSendErrorLogs = 0
        private var idrParamPrependCount = 0
        private var idrParamPrependLogs = 0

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
                    if (prepended) idrParamPrependCount++
                    safeLogDebug(
                        "Join gate released on passthrough IDR: dropped_before_keyframe=$droppedBeforeJoin prepended_params=$prepended"
                    )
                    safeLogDebug("Join AU evidence: ${summarizeH264AccessUnit(joined)} prepended_params=$prepended")
                    joinAuEvidenceLogged = true
                    droppedBeforeJoin = 0
                    consumeRecoveryTraceOnKeyframe(sessionId, joined, prepended)
                    joined
                }
            } else if (au.isKeyFrame) {
                // Ensure every IDR delivered to the client is preceded by SPS+PPS.
                // The source camera does not always emit SPS/PPS in front of every
                // IDR (they typically only appear at long GOP boundaries or after
                // a source recovery). Without in-band params, a decoder that lost
                // or never latched its parameter set state has no way to recover on
                // a normal mid-stream IDR, which manifests as persistent tearing
                // until the camera happens to emit fresh SPS+PPS again. RFC 6184
                // explicitly permits repeated in-band parameter sets, and mainstream
                // RTSP servers (live555, gst-rtsp-server, most IP cameras) do this
                // by default. Cost is ~20-50 bytes per keyframe.
                val patched = prependPassthroughParameterSetsIfNeeded(au)
                val prepended = patched.data.size != au.data.size
                if (prepended) {
                    idrParamPrependCount++
                    if (idrParamPrependLogs < IDR_PARAM_PREPEND_LOG_CAP) {
                        idrParamPrependLogs++
                        val suffix = if (idrParamPrependLogs == IDR_PARAM_PREPEND_LOG_CAP) " (further prepend logs suppressed)" else ""
                        safeLogDebug(
                            "Prepended SPS+PPS to mid-stream IDR session=$sessionId count=$idrParamPrependCount" + suffix
                        )
                    }
                }
                consumeRecoveryTraceOnKeyframe(sessionId, patched, prepended)
                patched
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

        /**
         * Number of times SPS+PPS were prepended to an IDR delivered on this
         * client's session. Exposed for tests and diagnostics.
         */
        internal fun getIdrParamPrependCount(): Int = idrParamPrependCount

        /**
         * Attached AU sender's pacing configuration, for transport-aware
         * pacing tests (UDP=0, TCP interleaved=default). Null if no sender
         * has been attached (e.g. tests that construct RtspClient directly).
         */
        internal fun getAccessUnitSenderPacingNsForTest(): Long? = accessUnitSender?.getMinSendGapNsForTest()

        fun isPlaybackEnabled(): Boolean {
            return mediaEnabled
        }

        fun onRtpAccessUnitSent(stats: RtpAccessUnitSendStats) {
            val shouldLog = rtpAuEvidenceLogged < 8 || stats.sendErrors > 0 || stats.sentPackets != stats.attemptedPackets
            if (shouldLog) {
                val packetTrace = stats.firstPackets.joinToString(prefix = "[", postfix = "]") { trace ->
                    "seq=${trace.sequenceNumber},ts=${trace.timestamp},m=${trace.marker},bytes=${trace.payloadBytes},nal=${trace.nalType},fuS=${trace.fuStart},fuE=${trace.fuEnd},sent=${trace.sent}"
                }
                val message = "RTP AU sent session=$sessionId dest=$transportDescription " +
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
            // Rate-limit: a single AU can produce many failing packets when the
            // transport goes down (e.g. socket closed mid-IDR), so cap the log
            // volume rather than flooding logcat.
            if (rtpSendErrorLogs >= RTP_SEND_ERROR_LOG_CAP) return
            rtpSendErrorLogs++
            val suffix = if (rtpSendErrorLogs == RTP_SEND_ERROR_LOG_CAP) " (further RTP send errors suppressed)" else ""
            safeLogWarn("RTP send error session=$sessionId dest=$transportDescription error=${error.javaClass.simpleName}:${error.message}$suffix")
        }

        internal fun onRtpQueueDrop(event: AccessUnitQueueDropEvent) {
            val shouldLog = rtpQueueDropLogs < 8 || event.droppedIncoming || event.droppedQueuedKeyframes > 0
            if (!shouldLog) return
            safeLogWarn(
                "RTP AU queue drop session=$sessionId dest=$transportDescription " +
                    "dropped_queued=${event.droppedQueued} dropped_queued_keyframes=${event.droppedQueuedKeyframes} " +
                    "dropped_incoming=${event.droppedIncoming} incoming_key=${event.incomingKeyFrame} queue_after=${event.queueSizeAfter}"
            )
            rtpQueueDropLogs++
        }

        fun disconnect(closeTransport: Boolean = true) {
            val sender = accessUnitSender
            val queueDepthBeforeClose = sender?.stats()?.currentQueueDepth ?: 0
            if (sender != null) {
                sender.close(closeTransport)
            } else if (closeTransport) {
                packetizer.close()
            }
            val senderStats = sender?.stats()
            if (senderStats != null) {
                safeLogInfo(
                    "RTSP client disconnected ($sessionId) transport_closed=$closeTransport sender_summary=" +
                        "accepted=${senderStats.acceptedAccessUnits} " +
                        "processed=${senderStats.processedAccessUnits} " +
                        "queue_before_close=$queueDepthBeforeClose " +
                        "queue_max=${senderStats.maxQueueDepth} " +
                        "drop_queued=${senderStats.droppedQueuedAccessUnits} " +
                        "drop_queued_key=${senderStats.droppedQueuedKeyframes} " +
                        "drop_incoming=${senderStats.droppedIncomingAccessUnits} " +
                        "queue_delay_avg_ms=${senderStats.queueDelayAvgMs?.let { String.format("%.1f", it) } ?: "-"} " +
                        "queue_delay_max_ms=${senderStats.queueDelayMaxMs?.let { String.format("%.1f", it) } ?: "-"} " +
                        "send_avg_ms=${senderStats.sendDurationAvgMs?.let { String.format("%.1f", it) } ?: "-"} " +
                        "send_max_ms=${senderStats.sendDurationMaxMs?.let { String.format("%.1f", it) } ?: "-"}"
                )
            } else {
                safeLogInfo("RTSP client disconnected ($sessionId) transport_closed=$closeTransport")
            }
        }
    }
}
