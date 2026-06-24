package com.atomlink.aoabridge.video

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * H.264 RTP packetizer (RFC 3984).
 *
 * Supports:
 *  - Single NAL unit packets (type 28)
 *  - FU-A fragmentation (type 28 with FU-A header)
 *
 * Uses payload type 96 and 90 kHz RTP clock.
 */
class RtpPacketizer(
    /** RTP payload type (96 for dynamic H.264). */
    private val payloadType: Int = 96,
    /** Maximum packet payload size (MTU - IP/UDP/RTP headers). */
    private val maxPayloadSize: Int = 1400,
    /** UDP socket for sending RTP packets. */
    private val rtpSocket: DatagramSocket,
    /** Destination address for RTP. */
    private val destination: InetSocketAddress,
) {

    companion object {
        private const val RTP_HEADER_SIZE = 12
        private const val FU_A_HEADER_SIZE = 2  // FU indicator + FU header
        private const val NAL_TYPE_FU_A = 28
    }

    // RTP state.
    private var ssrc = (0x1000000L..0xFFFFFFFL).random()
    private var sequenceNumber = (0..65535).random()

    /**
     * Packetize an H.264 access unit and send it as one or more RTP packets.
     *
     * @param au The encoded access unit.
     */
    fun sendAccessUnit(au: EncodedAccessUnit) {
        val nals = splitNalUnits(au.data)
        if (nals.isEmpty()) return

        for ((index, nal) in nals.withIndex()) {
            val marker = index == nals.lastIndex
            if (nal.size <= maxPayloadSize) {
                sendSingleNalPacket(nal, au.ptsUs, marker)
            } else {
                sendFuAPackets(nal, au.ptsUs, marker)
            }
        }
    }

    /**
     * Send a single NAL unit as one RTP packet.
     */
    private fun sendSingleNalPacket(nal: ByteArray, ptsUs: Long, marker: Boolean) {
        if (nal.isEmpty()) return
        sendRtpPacket(nal, ptsUs, marker)
    }

    /**
     * Fragment a large NAL unit using FU-A (RFC 3984).
     */
    private fun sendFuAPackets(nal: ByteArray, ptsUs: Long, markerOnLastFragment: Boolean) {
        if (nal.size <= 1) return
        val fragSize = maxPayloadSize - FU_A_HEADER_SIZE
        var offset = 1 // Skip original NAL header.
        val nalEnd = nal.size

        while (offset < nalEnd) {
            val chunkSize = minOf(fragSize, nalEnd - offset)

            val fuIndicator = (nal[0].toInt() and 0xE0) or NAL_TYPE_FU_A
            val startBit = if (offset == 1) 0x80 else 0x00
            val isLastFragment = offset + chunkSize >= nalEnd
            val endBit = if (isLastFragment) 0x40 else 0x00
            val originalType = nal[0].toInt() and 0x1F
            val fuHeader = startBit or endBit or originalType

            val rtpPayload = ByteArray(2 + chunkSize)
            rtpPayload[0] = fuIndicator.toByte()
            rtpPayload[1] = fuHeader.toByte()
            System.arraycopy(nal, offset, rtpPayload, 2, chunkSize)

            sendRtpPacket(rtpPayload, ptsUs, markerOnLastFragment && isLastFragment)

            offset += chunkSize
        }
    }

    /**
     * Build and send an RTP packet.
     */
    private fun sendRtpPacket(payload: ByteArray, ptsUs: Long, marker: Boolean) {
        val packet = ByteArray(RTP_HEADER_SIZE + payload.size)

        // RTP header.
        packet[0] = 0x80.toByte()  // Version=2, P=0, X=0, CC=0
        packet[1] = (payloadType or if (marker) 0x80 else 0x00).toByte()
        // Sequence number (big-endian).
        packet[2] = (sequenceNumber shr 8).toByte()
        packet[3] = sequenceNumber.toByte()
        // Timestamp (90 kHz clock, big-endian).
        val timestamp = (ptsUs * 90 / 1000).toInt()
        packet[4] = (timestamp shr 24).toByte()
        packet[5] = (timestamp shr 16).toByte()
        packet[6] = (timestamp shr 8).toByte()
        packet[7] = timestamp.toByte()
        // SSRC (big-endian).
        packet[8] = (ssrc.toInt() shr 24).toByte()
        packet[9] = (ssrc.toInt() shr 16).toByte()
        packet[10] = (ssrc.toInt() shr 8).toByte()
        packet[11] = ssrc.toInt().toByte()

        // Payload.
        System.arraycopy(payload, 0, packet, RTP_HEADER_SIZE, payload.size)

        try {
            val dg = DatagramPacket(packet, packet.size, destination)
            rtpSocket.send(dg)
        } catch (e: Exception) {
            // Silently drop on send errors (client may have disconnected).
        }

        incrementSequenceNumber()
    }

    /**
     * Split Annex-B data into individual NAL units (excluding start codes).
     */
    private fun splitNalUnits(data: ByteArray): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        var current = findStartCode(data, 0) ?: return emptyList()

        while (true) {
            val nalStart = current.first + current.second
            val next = findStartCode(data, nalStart)
            val nalEnd = next?.first ?: data.size
            if (nalEnd > nalStart) {
                result.add(data.copyOfRange(nalStart, nalEnd))
            }
            if (next == null) break
            current = next
        }

        return result
    }

    /** Find an Annex-B start code at or after [offset]. Returns (position, length) or null. */
    private fun findStartCode(data: ByteArray, offset: Int): Pair<Int, Int>? {
        for (i in offset until data.size - 2) {
            if ((data[i].toInt() and 0xFF) == 0x00 &&
                (data[i + 1].toInt() and 0xFF) == 0x00) {
                // Check 4-byte start code first.
                if (i + 3 < data.size && (data[i + 2].toInt() and 0xFF) == 0x00 &&
                    (data[i + 3].toInt() and 0xFF) == 0x01) {
                    return i to 4
                }
                // Check 3-byte start code.
                if ((data[i + 2].toInt() and 0xFF) == 0x01) {
                    return i to 3
                }
            }
        }
        return null
    }

    private fun incrementSequenceNumber() {
        sequenceNumber = (sequenceNumber + 1) and 0xFFFF
    }

    /** Close the RTP socket. */
    fun close() {
        if (!rtpSocket.isClosed) {
            rtpSocket.close()
        }
    }
}
