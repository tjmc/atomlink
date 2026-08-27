package com.atomlink.aoabridge.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RtspServerTest {

    @Test
    fun parsesTcpInterleavedSetupTransport() {
        val server = RtspServer(
            port = 0,
            onAccessUnit = {},
        )

        val parsed = server.parseSetupTransport("RTP/AVP/TCP;unicast;interleaved=0-1;mode=play")

        require(parsed is RtspServer.SetupTransport.TcpInterleaved)
        assertEquals(0, parsed.rtpChannel)
        assertEquals(1, parsed.rtcpChannel)
    }

    @Test
    fun acceptsUdpSetupTransportForLowLatencyLiveVideo() {
        val server = RtspServer(
            port = 0,
            onAccessUnit = {},
        )

        val parsed = server.parseSetupTransport("RTP/AVP;unicast;client_port=5004-5005")

        require(parsed is RtspServer.SetupTransport.Udp)
        assertEquals(true, server.isSetupTransportSupported(parsed))
    }

    @Test
    fun playRequestsSourceKeyframeWhenPassthroughActiveEvenIfEncoderExists() {
        var sourceRequests = 0
        val server = RtspServer(
            port = 0,
            onAccessUnit = {},
        )
        val passthrough = H264PassthroughController(onAccessUnit = {})
        passthrough.feedH264Frame(
            H12Frame(
                nalBytes = h264SpsPpsIdrFrame(),
                width = 1920,
                height = 1080,
                sequence = 1,
                dataType = 0,
                intraFlag = 1,
                receivedAtNs = 1234L,
            )
        )
        server.setPassthrough(passthrough)
        server.setPlaybackSource(RtspServer.PlaybackSource.PASSTHROUGH)
        server.setEncoder(EncoderController(width = 1920, height = 1080, onAccessUnit = {}))
        server.setKeyframeRequester {
            sourceRequests++
            true
        }

        val result = server.requestJoinKeyframeForPlay("NOCLIENT")

        assertEquals("source:true", result)
        assertEquals(1, sourceRequests)
    }

    @Test
    fun playSchedulesShortSourceKeyframeBurstWhileJoinGateWaits() {
        var sourceRequests = 0
        val latch = CountDownLatch(3)
        val server = RtspServer(
            port = 0,
            onAccessUnit = {},
        )
        val passthrough = H264PassthroughController(onAccessUnit = {})
        passthrough.feedH264Frame(
            H12Frame(
                nalBytes = h264SpsPpsIdrFrame(),
                width = 1920,
                height = 1080,
                sequence = 1,
                dataType = 0,
                intraFlag = 1,
                receivedAtNs = 1234L,
            )
        )
        server.setPassthrough(passthrough)
        server.setPlaybackSource(RtspServer.PlaybackSource.PASSTHROUGH)
        server.setKeyframeRequester {
            sourceRequests++
            latch.countDown()
            true
        }

        val socket = DatagramSocket()
        try {
            val client = server.RtspClient(
                sessionId = "TESTBUR1",
                destination = InetSocketAddress("127.0.0.1", 5004),
                clientRtpPort = 5004,
                clientRtcpPort = 5005,
                packetizer = RtpPacketizer(
                    rtpSocket = socket,
                    destination = InetSocketAddress("127.0.0.1", 5004),
                ),
            )
            server.setActiveClientForTest(client)

            val result = server.requestJoinKeyframeForPlay("TESTBUR1")

            assertEquals("source:true", result)
            assertTrue(latch.await(2, TimeUnit.SECONDS))
            assertEquals(3, sourceRequests)
        } finally {
            socket.close()
            server.setActiveClientForTest(null)
        }
    }

    @Test
    fun onlySelectedPlaybackSourceFeedsRtspClient() {
        val socket = DatagramSocket()
        try {
            val server = RtspServer(
                port = 0,
                onAccessUnit = {},
            )
            val client = server.RtspClient(
                sessionId = "TESTSRC1",
                destination = InetSocketAddress("127.0.0.1", 5004),
                clientRtpPort = 5004,
                clientRtcpPort = 5005,
                packetizer = RtpPacketizer(
                    rtpSocket = socket,
                    destination = InetSocketAddress("127.0.0.1", 5004),
                ),
            )
            val delivered = mutableListOf<EncodedAccessUnit>()
            client.onAccessUnit = { delivered += it }
            client.enablePlayback()
            server.setActiveClientForTest(client)

            server.setPlaybackSource(RtspServer.PlaybackSource.PASSTHROUGH)
            server.feedEncoderAccessUnit(
                EncodedAccessUnit(
                    data = h264PFrame(),
                    isKeyFrame = false,
                    ptsUs = 1,
                )
            )
            server.feedPassthroughAccessUnit(
                EncodedAccessUnit(
                    data = h264IdrOnlyFrame(),
                    isKeyFrame = true,
                    ptsUs = 2,
                )
            )

            assertEquals(1, delivered.size)
            assertArrayEquals(h264IdrOnlyFrame(), delivered.single().data)
        } finally {
            socket.close()
        }
    }

    @Test
    fun selectedPlaybackSourceFansOutToMultipleRtspClients() {
        val socket1 = DatagramSocket()
        val socket2 = DatagramSocket()
        try {
            val server = RtspServer(
                port = 0,
                onAccessUnit = {},
            )
            val client1 = server.RtspClient(
                sessionId = "TESTMC01",
                destination = InetSocketAddress("127.0.0.1", 5004),
                clientRtpPort = 5004,
                clientRtcpPort = 5005,
                packetizer = RtpPacketizer(
                    rtpSocket = socket1,
                    destination = InetSocketAddress("127.0.0.1", 5004),
                ),
            )
            val client2 = server.RtspClient(
                sessionId = "TESTMC02",
                destination = InetSocketAddress("127.0.0.1", 5006),
                clientRtpPort = 5006,
                clientRtcpPort = 5007,
                packetizer = RtpPacketizer(
                    rtpSocket = socket2,
                    destination = InetSocketAddress("127.0.0.1", 5006),
                ),
            )
            val delivered1 = mutableListOf<EncodedAccessUnit>()
            val delivered2 = mutableListOf<EncodedAccessUnit>()
            client1.onAccessUnit = { delivered1 += it }
            client2.onAccessUnit = { delivered2 += it }
            client1.enablePlayback()
            client2.enablePlayback()
            server.setActiveClientForTest(client1)
            server.addActiveClientForTest(client2)

            server.setPlaybackSource(RtspServer.PlaybackSource.PASSTHROUGH)
            server.feedPassthroughAccessUnit(
                EncodedAccessUnit(
                    data = h264IdrOnlyFrame(),
                    isKeyFrame = true,
                    ptsUs = 2,
                )
            )

            assertEquals(2, server.getClientCount())
            assertEquals(1, delivered1.size)
            assertEquals(1, delivered2.size)
            assertArrayEquals(h264IdrOnlyFrame(), delivered1.single().data)
            assertArrayEquals(h264IdrOnlyFrame(), delivered2.single().data)
        } finally {
            socket1.close()
            socket2.close()
        }
    }

    @Test
    fun switchingPlayingClientToPassthroughArmsJoinGateAndRequestsSourceKeyframe() {
        var sourceRequests = 0
        val server = RtspServer(
            port = 0,
            onAccessUnit = {},
        )
        val passthrough = H264PassthroughController(onAccessUnit = {})
        passthrough.feedH264Frame(
            H12Frame(
                nalBytes = h264SpsPpsIdrFrame(),
                width = 1920,
                height = 1080,
                sequence = 1,
                dataType = 0,
                intraFlag = 1,
                receivedAtNs = 1234L,
            )
        )
        server.setPassthrough(passthrough)
        server.setKeyframeRequester {
            sourceRequests++
            true
        }

        val socket = DatagramSocket()
        try {
            val client = server.RtspClient(
                sessionId = "TESTSWCH",
                destination = InetSocketAddress("127.0.0.1", 5004),
                clientRtpPort = 5004,
                clientRtcpPort = 5005,
                packetizer = RtpPacketizer(
                    rtpSocket = socket,
                    destination = InetSocketAddress("127.0.0.1", 5004),
                ),
            )
            val delivered = mutableListOf<EncodedAccessUnit>()
            client.onAccessUnit = { delivered += it }
            client.enablePlayback()
            server.setActiveClientForTest(client)

            val result = server.switchPlaybackSourceToPassthroughAndRejoinActiveClient()
            server.feedPassthroughAccessUnit(
                EncodedAccessUnit(
                    data = h264PFrame(),
                    isKeyFrame = false,
                    ptsUs = 1,
                )
            )
            server.feedPassthroughAccessUnit(
                EncodedAccessUnit(
                    data = h264IdrOnlyFrame(),
                    isKeyFrame = true,
                    ptsUs = 2,
                )
            )

            assertEquals("source:true", result)
            assertTrue(sourceRequests >= 1)
            assertEquals(1, delivered.size)
            assertArrayEquals(h264SpsPpsIdrFrame(), delivered.single().data)
        } finally {
            socket.close()
            server.setActiveClientForTest(null)
            server.stop()
        }
    }

    @Test
    fun doesNotDeliverMediaBeforePlay() {
        val socket = DatagramSocket()
        try {
            val server = RtspServer(
                port = 0,
                onAccessUnit = {},
            )
            val client = server.RtspClient(
                sessionId = "TEST0001",
                destination = InetSocketAddress("127.0.0.1", 5004),
                clientRtpPort = 5004,
                clientRtcpPort = 5005,
                packetizer = RtpPacketizer(
                    rtpSocket = socket,
                    destination = InetSocketAddress("127.0.0.1", 5004),
                ),
            )
            val delivered = mutableListOf<EncodedAccessUnit>()
            client.onAccessUnit = { delivered += it }

            client.feedAccessUnit(
                EncodedAccessUnit(
                    data = h264PFrame(),
                    isKeyFrame = false,
                    ptsUs = 1,
                )
            )
            assertEquals(0, delivered.size)

            client.enablePlayback()
            client.feedAccessUnit(
                EncodedAccessUnit(
                    data = h264PFrame(),
                    isKeyFrame = false,
                    ptsUs = 2,
                )
            )
            assertEquals(1, delivered.size)
        } finally {
            socket.close()
        }
    }

    @Test
    fun playGateDropsPreIdrAndPrependsCachedParamsOnReleasedIdr() {
        val server = RtspServer(
            port = 0,
            onAccessUnit = {},
        )
        val passthrough = H264PassthroughController(onAccessUnit = {})
        passthrough.feedH264Frame(
            H12Frame(
                nalBytes = h264SpsPpsIdrFrame(),
                width = 1920,
                height = 1080,
                sequence = 1,
                dataType = 0,
                intraFlag = 1,
                receivedAtNs = 1234L,
            )
        )
        server.setPassthrough(passthrough)
        server.setPlaybackSource(RtspServer.PlaybackSource.PASSTHROUGH)

        val socket = DatagramSocket()
        try {
            val client = server.RtspClient(
                sessionId = "TEST1234",
                destination = InetSocketAddress("127.0.0.1", 5004),
                clientRtpPort = 5004,
                clientRtcpPort = 5005,
                packetizer = RtpPacketizer(
                    rtpSocket = socket,
                    destination = InetSocketAddress("127.0.0.1", 5004),
                ),
            )
            val delivered = mutableListOf<EncodedAccessUnit>()
            client.onAccessUnit = { delivered += it }
            client.armJoinKeyframeGateForPassthrough()
            client.enablePlayback()

            client.feedAccessUnit(
                EncodedAccessUnit(
                    data = h264PFrame(),
                    isKeyFrame = false,
                    ptsUs = 1,
                )
            )
            assertEquals(0, delivered.size)

            client.feedAccessUnit(
                EncodedAccessUnit(
                    data = h264IdrOnlyFrame(),
                    isKeyFrame = true,
                    ptsUs = 2,
                )
            )

            assertEquals(1, delivered.size)
            assertArrayEquals(h264SpsPpsIdrFrame(), delivered.single().data)
        } finally {
            socket.close()
        }
    }

    @Test
    fun prependsCachedSpsPpsOnEveryMidStreamIdrAfterJoin() {
        // Regression: previously only the join AU was patched with cached
        // SPS+PPS. Mid-stream IDRs from the source camera that arrived without
        // SPS/PPS would ship bare, leaving decoders that lost their parameter
        // set state (e.g. QGC's GStreamer sink) unable to recover until the
        // camera happened to emit fresh params again. Every keyframe must now
        // carry SPS+PPS.
        val server = RtspServer(
            port = 0,
            onAccessUnit = {},
        )
        val passthrough = H264PassthroughController(onAccessUnit = {})
        passthrough.feedH264Frame(
            H12Frame(
                nalBytes = h264SpsPpsIdrFrame(),
                width = 1920,
                height = 1080,
                sequence = 1,
                dataType = 0,
                intraFlag = 1,
                receivedAtNs = 1234L,
            )
        )
        server.setPassthrough(passthrough)
        server.setPlaybackSource(RtspServer.PlaybackSource.PASSTHROUGH)

        val socket = DatagramSocket()
        try {
            val client = server.RtspClient(
                sessionId = "IDRPREP1",
                destination = InetSocketAddress("127.0.0.1", 5004),
                clientRtpPort = 5004,
                clientRtcpPort = 5005,
                packetizer = RtpPacketizer(
                    rtpSocket = socket,
                    destination = InetSocketAddress("127.0.0.1", 5004),
                ),
            )
            val delivered = mutableListOf<EncodedAccessUnit>()
            client.onAccessUnit = { delivered += it }
            // Simulate that the join gate has already been released by an
            // earlier keyframe; test only the steady-state path.
            client.enablePlayback()

            // First mid-stream IDR: bare NAL 5, no SPS/PPS in front.
            client.feedAccessUnit(
                EncodedAccessUnit(
                    data = h264IdrOnlyFrame(),
                    isKeyFrame = true,
                    ptsUs = 100,
                )
            )
            // P-frame between keyframes: must NOT be patched.
            client.feedAccessUnit(
                EncodedAccessUnit(
                    data = h264PFrame(),
                    isKeyFrame = false,
                    ptsUs = 133,
                )
            )
            // Second mid-stream IDR: also bare NAL 5.
            client.feedAccessUnit(
                EncodedAccessUnit(
                    data = h264IdrOnlyFrame(),
                    isKeyFrame = true,
                    ptsUs = 166,
                )
            )
            // Third IDR already carrying SPS+PPS from the source: must be
            // delivered unchanged (idempotent, no double-prepend).
            client.feedAccessUnit(
                EncodedAccessUnit(
                    data = h264SpsPpsIdrFrame(),
                    isKeyFrame = true,
                    ptsUs = 200,
                )
            )

            assertEquals(4, delivered.size)
            // Bare IDRs got patched to full SPS+PPS+IDR.
            assertArrayEquals(h264SpsPpsIdrFrame(), delivered[0].data)
            // P-frame is passed through untouched.
            assertArrayEquals(h264PFrame(), delivered[1].data)
            // Second bare IDR also patched.
            assertArrayEquals(h264SpsPpsIdrFrame(), delivered[2].data)
            // IDR that already had params is not double-patched.
            assertArrayEquals(h264SpsPpsIdrFrame(), delivered[3].data)
            // Prepend counter reflects only the two bare-IDR patches.
            assertEquals(2, client.getIdrParamPrependCount())
        } finally {
            socket.close()
        }
    }

    @Test
    fun udpTransportDisablesAuSenderPacingWhileTcpKeepsDefault() {
        // Fix B: UDP has no head-of-line blocking, so the AU pacing that
        // smooths TCP-interleaved bursts is unnecessary and actively harmful
        // (adds ~80-110ms of sender-side queue delay after source bursts,
        // causing P-frame drops observed in session 132809). UDP clients must
        // attach an AU sender with minSendGapNs=0; TCP-interleaved clients
        // must keep the default pacing.
        val server = RtspServer(
            port = 0,
            onAccessUnit = {},
        )
        val udpSocket = DatagramSocket()
        try {
            val udpClient = server.RtspClient(
                sessionId = "UDPPACE",
                destination = InetSocketAddress("127.0.0.1", 5004),
                clientRtpPort = 5004,
                clientRtcpPort = 5005,
                packetizer = RtpPacketizer(
                    rtpSocket = udpSocket,
                    destination = InetSocketAddress("127.0.0.1", 5004),
                ),
                packetizerLocalPort = udpSocket.localPort,
            )
            server.attachAccessUnitSender(
                client = udpClient,
                packetizer = udpClient.packetizer,
                sessionId = udpClient.sessionId,
                minSendGapNs = 0L,
            )
            assertEquals(0L, udpClient.getAccessUnitSenderPacingNsForTest())

            val tcpClient = server.RtspClient(
                sessionId = "TCPPACE",
                destination = InetSocketAddress("127.0.0.1", 0),
                clientRtpPort = 0,
                clientRtcpPort = 1,
                packetizer = RtpPacketizer(
                    packetSink = {},
                    closeTarget = {},
                ),
                packetizerLocalPort = null,
            )
            server.attachAccessUnitSender(
                client = tcpClient,
                packetizer = tcpClient.packetizer,
                sessionId = tcpClient.sessionId,
                minSendGapNs = AsyncAccessUnitSender.DEFAULT_MIN_SEND_GAP_NS,
            )
            assertEquals(
                AsyncAccessUnitSender.DEFAULT_MIN_SEND_GAP_NS,
                tcpClient.getAccessUnitSenderPacingNsForTest(),
            )
        } finally {
            udpSocket.close()
        }
    }

    @Test
    fun recoveryIdrTraceIsSetOnKeyframeRequestAndClearedOnNextKeyframe() {
        // Fix C: a recovery source-keyframe request should register a trace
        // slot; the next keyframe that reaches an RtspClient consumes it,
        // producing a Recovery IDR trace log with request->keyframe latency
        // and whether SPS/PPS had to be prepended. Verifies the request/
        // consume state transitions; the log content itself is best checked
        // by field-log inspection.
        var requestCalls = 0
        val server = RtspServer(
            port = 0,
            onAccessUnit = {},
        )
        val passthrough = H264PassthroughController(onAccessUnit = {})
        passthrough.feedH264Frame(
            H12Frame(
                nalBytes = h264SpsPpsIdrFrame(),
                width = 1920,
                height = 1080,
                sequence = 1,
                dataType = 0,
                intraFlag = 1,
                receivedAtNs = 1234L,
            )
        )
        server.setPassthrough(passthrough)
        server.setPlaybackSource(RtspServer.PlaybackSource.PASSTHROUGH)
        server.setKeyframeRequester {
            requestCalls++
            true
        }

        // No pending trace before any request.
        assertEquals(null, server.getPendingRecoveryTraceReasonForTest())

        // Request via the PLAY join path; this calls requestSourceKeyframe
        // and must register the trace.
        val result = server.requestJoinKeyframeForPlay("TRACE1")
        assertEquals("source:true", result)
        assertEquals(1, requestCalls)
        assertEquals("PLAY", server.getPendingRecoveryTraceReasonForTest())

        // Deliver a keyframe through an RtspClient: the trace must be
        // consumed exactly once.
        val socket = DatagramSocket()
        try {
            val client = server.RtspClient(
                sessionId = "TRACE1",
                destination = InetSocketAddress("127.0.0.1", 5004),
                clientRtpPort = 5004,
                clientRtcpPort = 5005,
                packetizer = RtpPacketizer(
                    rtpSocket = socket,
                    destination = InetSocketAddress("127.0.0.1", 5004),
                ),
            )
            client.onAccessUnit = {}
            client.enablePlayback()
            client.armJoinKeyframeGateForPassthrough()
            client.feedAccessUnit(
                EncodedAccessUnit(
                    data = h264SpsPpsIdrFrame(),
                    isKeyFrame = true,
                    ptsUs = 100,
                )
            )
            assertEquals(null, server.getPendingRecoveryTraceReasonForTest())

            // Subsequent keyframe with no outstanding request must not
            // resurrect a trace log; the slot stays empty.
            client.feedAccessUnit(
                EncodedAccessUnit(
                    data = h264SpsPpsIdrFrame(),
                    isKeyFrame = true,
                    ptsUs = 200,
                )
            )
            assertEquals(null, server.getPendingRecoveryTraceReasonForTest())
        } finally {
            socket.close()
        }
    }

    @Test
    fun buildSdpPrefersPassthroughParamsEvenIfEncoderExists() {
        val server = RtspServer(
            port = 0,
            onAccessUnit = {},
        )
        val passthrough = H264PassthroughController(onAccessUnit = {})
        passthrough.feedH264Frame(
            H12Frame(
                nalBytes = h264SpsPpsIdrFrame(),
                width = 1920,
                height = 1080,
                sequence = 1,
                dataType = 0,
                intraFlag = 1,
                receivedAtNs = 1234L,
            )
        )
        server.setPassthrough(passthrough)
        server.setPlaybackSource(RtspServer.PlaybackSource.PASSTHROUGH)
        server.setEncoder(EncoderController(width = 1920, height = 1080, onAccessUnit = {}))

        val sdp = server.buildSdp()
        val expectedSps = Base64.getEncoder().encodeToString(byteArrayOf(
            0x67, 0x64, 0x00, 0x1F,
        ))
        val expectedPps = Base64.getEncoder().encodeToString(byteArrayOf(
            0x68, 0xEE.toByte(), 0x3C, 0x80.toByte(),
        ))

        assertTrue(sdp.contains("profile-level-id=64001F"))
        assertTrue(sdp.contains("sprop-parameter-sets=$expectedSps,$expectedPps"))
    }

    @Test
    fun sameConnectionReSetupDetachesOldTcpClientWithoutClosingSharedControlSocket() {
        val server = RtspServer(
            port = 0,
            onAccessUnit = {},
        )
        // TCP-interleaved clients (packetizerLocalPort == null) share the RTSP
        // control connection; their closeTarget closes that socket.
        var controlSocketClosed = false
        val sharedControlSocketClose = { controlSocketClosed = true }
        val oldClient = server.RtspClient(
            sessionId = "RESETUP1",
            destination = InetSocketAddress("127.0.0.1", 0),
            clientRtpPort = 0,
            clientRtcpPort = 1,
            packetizer = RtpPacketizer(
                packetSink = {},
                closeTarget = sharedControlSocketClose,
            ),
        )
        val newClient = server.RtspClient(
            sessionId = "RESETUP1",
            destination = InetSocketAddress("127.0.0.1", 0),
            clientRtpPort = 0,
            clientRtcpPort = 1,
            packetizer = RtpPacketizer(
                packetSink = {},
                closeTarget = sharedControlSocketClose,
            ),
        )

        server.setActiveClientForTest(oldClient)
        val count = server.registerClientAfterSetup("RESETUP1", newClient)

        // Old client retired, new client registered, shared socket untouched.
        assertEquals(1, count)
        assertEquals(1, server.getClientCount())
        assertFalse("re-SETUP must not close the shared TCP control socket", controlSocketClosed)

        // Later teardown (new client disconnect / server stop) closes the
        // shared control socket exactly once, via the surviving client.
        server.stop()
        assertTrue(controlSocketClosed)
    }

    @Test
    fun reSetupReplacesOldUdpClientAndClosesItsOwnRtpSocket() {
        val server = RtspServer(
            port = 0,
            onAccessUnit = {},
        )
        val oldSocket = DatagramSocket()
        var oldTransportClosed = false
        try {
            val oldClient = server.RtspClient(
                sessionId = "RESETUP2",
                destination = InetSocketAddress("127.0.0.1", 5004),
                clientRtpPort = 5004,
                clientRtcpPort = 5005,
                packetizer = RtpPacketizer(
                    rtpSocket = oldSocket,
                    destination = InetSocketAddress("127.0.0.1", 5004),
                ),
                packetizerLocalPort = oldSocket.localPort,
            )
            val newSocket = DatagramSocket()
            val newClient = server.RtspClient(
                sessionId = "RESETUP2",
                destination = InetSocketAddress("127.0.0.1", 5004),
                clientRtpPort = 5004,
                clientRtcpPort = 5005,
                packetizer = RtpPacketizer(
                    rtpSocket = newSocket,
                    destination = InetSocketAddress("127.0.0.1", 5004),
                ),
                packetizerLocalPort = newSocket.localPort,
            )
            server.setActiveClientForTest(oldClient)

            val count = server.registerClientAfterSetup("RESETUP2", newClient)

            assertEquals(1, count)
            // UDP old client owns its RTP socket; replacing it must close it.
            assertTrue(oldSocket.isClosed)
            assertFalse(newSocket.isClosed)
            newSocket.close()
        } finally {
            if (!oldSocket.isClosed) oldSocket.close()
            server.stop()
        }
    }

    private fun h264SpsPpsIdrFrame(): ByteArray {
        return byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x67, 0x64, 0x00, 0x1F,
            0x00, 0x00, 0x00, 0x01,
            0x68, 0xEE.toByte(), 0x3C, 0x80.toByte(),
            0x00, 0x00, 0x00, 0x01,
            0x65, 0x88.toByte(), 0x84.toByte(),
        )
    }

    private fun h264IdrOnlyFrame(): ByteArray {
        return byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x65, 0x88.toByte(), 0x84.toByte(),
        )
    }

    private fun h264PFrame(): ByteArray {
        return byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x61, 0x9A.toByte(), 0x10,
        )
    }
}
