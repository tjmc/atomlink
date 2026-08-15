package com.atomlink.aoabridge.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

class RtpPacketizerTest {

    @Test
    fun supportsCustomPacketSinkForInterleavedTcp() {
        val packets = mutableListOf<ByteArray>()
        val packetizer = RtpPacketizer(
            packetSink = { packet -> packets += packet.copyOf() },
        )

        packetizer.sendAccessUnit(
            EncodedAccessUnit(
                data = h264PFrame(),
                isKeyFrame = false,
                ptsUs = 123_456L,
            )
        )

        assertEquals(1, packets.size)
        assertTrue(packets.single().size > 12)
        assertEquals(0x80.toByte(), packets.single()[0])
        assertEquals(96.toByte(), (packets.single()[1].toInt() and 0x7F).toByte())
        assertArrayEquals(byteArrayOf(0x61, 0x9A.toByte(), 0x10), packets.single().copyOfRange(12, 15))
    }

    @Test
    fun usesOneRtpTimestampForEveryPacketInAccessUnit() {
        val packets = mutableListOf<ByteArray>()
        val stats = mutableListOf<RtpAccessUnitSendStats>()
        val packetizer = RtpPacketizer(
            packetSink = { packet -> packets += packet.copyOf() },
            onAccessUnitSent = { stats += it },
        )

        packetizer.sendAccessUnit(
            EncodedAccessUnit(
                data = h264TwoNalPFrame(),
                isKeyFrame = false,
                ptsUs = 123_456L,
            )
        )

        assertEquals(2, packets.size)
        val firstTimestamp = readRtpTimestamp(packets[0])
        assertEquals(firstTimestamp, readRtpTimestamp(packets[1]))
        assertEquals(firstTimestamp, stats.single().timestamp)
        assertEquals(2, stats.single().sentPackets)
        assertEquals(1, stats.single().markerPackets)
    }

    @Test
    fun advancesRtpTimestampWhenPtsRepeatsOrMovesBackward() {
        val packets = mutableListOf<ByteArray>()
        val packetizer = RtpPacketizer(
            packetSink = { packet -> packets += packet.copyOf() },
        )

        packetizer.sendAccessUnit(
            EncodedAccessUnit(
                data = h264PFrame(),
                isKeyFrame = false,
                ptsUs = 123_456L,
            )
        )
        packetizer.sendAccessUnit(
            EncodedAccessUnit(
                data = h264PFrame(),
                isKeyFrame = false,
                ptsUs = 123_456L,
            )
        )
        packetizer.sendAccessUnit(
            EncodedAccessUnit(
                data = h264PFrame(),
                isKeyFrame = false,
                ptsUs = 100_000L,
            )
        )

        assertEquals(3, packets.size)
        val firstTimestamp = readRtpTimestampUnsigned(packets[0])
        val secondTimestamp = readRtpTimestampUnsigned(packets[1])
        val thirdTimestamp = readRtpTimestampUnsigned(packets[2])
        assertEquals(3000L, rtpTimestampDeltaUnsigned(firstTimestamp, secondTimestamp))
        assertEquals(3000L, rtpTimestampDeltaUnsigned(secondTimestamp, thirdTimestamp))
    }

    @Test
    fun normalizesHugePtsToSessionLocalRtpTimestamp() {
        DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 1000
            DatagramSocket().use { sender ->
                val stats = mutableListOf<RtpAccessUnitSendStats>()
                val packetizer = RtpPacketizer(
                    rtpSocket = sender,
                    destination = InetSocketAddress("127.0.0.1", receiver.localPort),
                    onAccessUnitSent = { stats += it },
                )

                packetizer.sendAccessUnit(
                    EncodedAccessUnit(
                        data = h264PFrame(),
                        isKeyFrame = false,
                        ptsUs = 188_337_652_623L,
                    )
                )

                val buf = ByteArray(2048)
                val packet = DatagramPacket(buf, buf.size)
                receiver.receive(packet)

                assertEquals(1, stats.size)
                assertEquals(1, stats.single().sentPackets)
                val timestamp = readRtpTimestamp(buf)
                assertTrue("initial RTP timestamp should be session-local/non-negative", timestamp in 0..0x7FFFFFFF)
                assertEquals(timestamp, stats.single().timestamp)
            }
        }
    }

    private fun readRtpTimestamp(packet: ByteArray): Int {
        return ((packet[4].toInt() and 0xFF) shl 24) or
            ((packet[5].toInt() and 0xFF) shl 16) or
            ((packet[6].toInt() and 0xFF) shl 8) or
            (packet[7].toInt() and 0xFF)
    }

    private fun readRtpTimestampUnsigned(packet: ByteArray): Long {
        return readRtpTimestamp(packet).toLong() and 0xFFFFFFFFL
    }

    private fun rtpTimestampDeltaUnsigned(previous: Long, current: Long): Long {
        return (current - previous) and 0xFFFFFFFFL
    }

    private fun h264PFrame(): ByteArray {
        return byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x61, 0x9A.toByte(), 0x10,
        )
    }

    private fun h264TwoNalPFrame(): ByteArray {
        return byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x61, 0x9A.toByte(), 0x10,
            0x00, 0x00, 0x00, 0x01,
            0x61, 0x40.toByte(),
        )
    }
}
