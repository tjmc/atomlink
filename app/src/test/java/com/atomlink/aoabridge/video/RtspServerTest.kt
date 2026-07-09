package com.atomlink.aoabridge.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
    fun rejectsUdpSetupTransportDuringTcpOnlyExperiment() {
        val server = RtspServer(
            port = 0,
            onAccessUnit = {},
        )

        val parsed = server.parseSetupTransport("RTP/AVP;unicast;client_port=5004-5005")

        require(parsed is RtspServer.SetupTransport.Udp)
        assertEquals(false, server.isSetupTransportSupported(parsed))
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

        val result = server.requestJoinKeyframeForPlay()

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

            val result = server.requestJoinKeyframeForPlay()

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

        assertTrue(sdp.contains("profile-level-id=676400"))
        assertTrue(sdp.contains("sprop-parameter-sets=$expectedSps,$expectedPps"))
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
