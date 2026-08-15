package com.atomlink.aoabridge.video

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/** Trace for one attempted RTP packet send. */
data class RtpPacketTrace(
    val sequenceNumber: Int,
    val timestamp: Int,
    val marker: Boolean,
    val payloadBytes: Int,
    val nalType: Int,
    val fuStart: Boolean,
    val fuEnd: Boolean,
    val sent: Boolean,
)

/** Summary for one encoded access unit sent over RTP. */
data class RtpAccessUnitSendStats(
    val auBytes: Int,
    val nalCount: Int,
    val keyFrame: Boolean,
    val ptsUs: Long,
    val attemptedPackets: Int,
    val sentPackets: Int,
    val sendErrors: Int,
    val firstSequenceNumber: Int?,
    val lastSequenceNumber: Int?,
    val timestamp: Int?,
    val markerPackets: Int,
    val firstPackets: List<RtpPacketTrace>,
)

/**
 * H.264 RTP packetizer (RFC 3984).
 *
 * Supports:
 *  - Single NAL unit packets
 *  - FU-A fragmentation (type 28 with FU-A header)
 *
 * Uses payload type 96 and 90 kHz RTP clock.
 */
class RtpPacketizer private constructor(
    /** RTP payload type (96 for dynamic H.264). */
    private val payloadType: Int = 96,
    /** Maximum packet payload size (MTU - IP/UDP/RTP headers). */
    private val maxPayloadSize: Int = 1400,
    /** UDP socket for sending RTP packets. */
    private val rtpSocket: DatagramSocket?,
    /** Destination address for RTP. */
    private val destination: InetSocketAddress?,
    /** Alternate raw RTP packet sink (e.g. RTSP interleaved TCP). */
    private val packetSink: ((ByteArray) -> Unit)?,
    /** Optional close hook for the packet sink. */
    private val closeTarget: (() -> Unit)?,
    /** Called after each access unit has been packetized and attempted. */
    private val onAccessUnitSent: (RtpAccessUnitSendStats) -> Unit = {},
    /** Called for every transport send exception. */
    private val onSendError: (Exception) -> Unit = {},
) {

    constructor(
        payloadType: Int = 96,
        maxPayloadSize: Int = 1400,
        rtpSocket: DatagramSocket,
        destination: InetSocketAddress,
        onAccessUnitSent: (RtpAccessUnitSendStats) -> Unit = {},
        onSendError: (Exception) -> Unit = {},
    ) : this(
        payloadType = payloadType,
        maxPayloadSize = maxPayloadSize,
        rtpSocket = rtpSocket,
        destination = destination,
        packetSink = null,
        closeTarget = null,
        onAccessUnitSent = onAccessUnitSent,
        onSendError = onSendError,
    )

    constructor(
        payloadType: Int = 96,
        maxPayloadSize: Int = 1400,
        packetSink: (ByteArray) -> Unit,
        closeTarget: (() -> Unit)? = null,
        onAccessUnitSent: (RtpAccessUnitSendStats) -> Unit = {},
        onSendError: (Exception) -> Unit = {},
    ) : this(
        payloadType = payloadType,
        maxPayloadSize = maxPayloadSize,
        rtpSocket = null,
        destination = null,
        packetSink = packetSink,
        closeTarget = closeTarget,
        onAccessUnitSent = onAccessUnitSent,
        onSendError = onSendError,
    )

    companion object {
        private const val RTP_HEADER_SIZE = 12
        private const val FU_A_HEADER_SIZE = 2  // FU indicator + FU header
        private const val NAL_TYPE_FU_A = 28
        private const val FIRST_PACKET_TRACE_LIMIT = 8
        private const val NOMINAL_FRAME_TICKS = 90_000L / 30L
    }

    // RTP state.
    private var ssrc = (0x1000000L..0xFFFFFFFL).random()
    private var sequenceNumber = (0..65535).random()
    private var firstPtsUs: Long? = null
    private var lastRtpTimestampLong: Long? = null
    private var emittedAccessUnits = 0L
    private val rtpTimestampBase = (0..0x7FFFFFFF).random()

    /**
     * Packetize an H.264 access unit and send it as one or more RTP packets.
     *
     * @param au The encoded access unit.
     */
    fun sendAccessUnit(au: EncodedAccessUnit) {
        val nals = splitNalUnits(au.data)
        if (nals.isEmpty()) return

        var attemptedPackets = 0
        var sentPackets = 0
        var sendErrors = 0
        var markerPackets = 0
        var firstSequence: Int? = null
        var lastSequence: Int? = null
        val rtpTimestamp = rtpTimestampForAccessUnit(au.ptsUs)
        val firstPacketTraces = mutableListOf<RtpPacketTrace>()

        for ((index, nal) in nals.withIndex()) {
            val markerOnNal = index == nals.lastIndex
            val payloads = if (nal.size <= maxPayloadSize) {
                listOf(nal to markerOnNal)
            } else {
                buildFuAPayloads(nal, markerOnNal)
            }

            for ((payload, marker) in payloads) {
                attemptedPackets++
                if (marker) markerPackets++
                val result = sendRtpPacket(payload, rtpTimestamp, marker)
                if (result.sent) {
                    sentPackets++
                } else {
                    sendErrors++
                    result.error?.let { onSendErrorSafely(it) }
                }
                if (firstSequence == null) firstSequence = result.trace.sequenceNumber
                lastSequence = result.trace.sequenceNumber
                if (firstPacketTraces.size < FIRST_PACKET_TRACE_LIMIT) {
                    firstPacketTraces += result.trace
                }
            }
        }

        onAccessUnitSentSafely(
            RtpAccessUnitSendStats(
                auBytes = au.data.size,
                nalCount = nals.size,
                keyFrame = au.isKeyFrame,
                ptsUs = au.ptsUs,
                attemptedPackets = attemptedPackets,
                sentPackets = sentPackets,
                sendErrors = sendErrors,
                firstSequenceNumber = firstSequence,
                lastSequenceNumber = lastSequence,
                timestamp = rtpTimestamp,
                markerPackets = markerPackets,
                firstPackets = firstPacketTraces,
            )
        )
    }

    /**
     * Fragment a large NAL unit using FU-A (RFC 3984).
     */
    private fun buildFuAPayloads(nal: ByteArray, markerOnLastFragment: Boolean): List<Pair<ByteArray, Boolean>> {
        if (nal.size <= 1) return emptyList()
        val payloads = mutableListOf<Pair<ByteArray, Boolean>>()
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

            val rtpPayload = ByteArray(FU_A_HEADER_SIZE + chunkSize)
            rtpPayload[0] = fuIndicator.toByte()
            rtpPayload[1] = fuHeader.toByte()
            System.arraycopy(nal, offset, rtpPayload, FU_A_HEADER_SIZE, chunkSize)

            payloads += rtpPayload to (markerOnLastFragment && isLastFragment)
            offset += chunkSize
        }

        return payloads
    }

    /**
     * Build and send an RTP packet.
     */
    private fun sendRtpPacket(payload: ByteArray, timestamp: Int, marker: Boolean): PacketSendResult {
        val packet = ByteArray(RTP_HEADER_SIZE + payload.size)
        val currentSequenceNumber = sequenceNumber

        // RTP header.
        packet[0] = 0x80.toByte()  // Version=2, P=0, X=0, CC=0
        packet[1] = (payloadType or if (marker) 0x80 else 0x00).toByte()
        // Sequence number (big-endian).
        packet[2] = (currentSequenceNumber shr 8).toByte()
        packet[3] = currentSequenceNumber.toByte()
        // Timestamp (90 kHz clock, big-endian).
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

        val trace = buildPacketTrace(
            payload = payload,
            sequenceNumber = currentSequenceNumber,
            timestamp = timestamp,
            marker = marker,
            sent = false,
        )

        return try {
            val sink = packetSink
            if (sink != null) {
                sink(packet)
            } else {
                val udpDestination = destination
                    ?: throw IllegalStateException("RTP UDP destination unavailable")
                val dg = DatagramPacket(packet, packet.size, udpDestination)
                rtpSocket?.send(dg)
                    ?: throw IllegalStateException("RTP UDP socket unavailable")
            }
            PacketSendResult(
                sent = true,
                error = null,
                trace = trace.copy(sent = true),
            )
        } catch (e: Exception) {
            PacketSendResult(
                sent = false,
                error = e,
                trace = trace,
            )
        } finally {
            incrementSequenceNumber()
        }
    }

    /**
     * RTP timestamp for an access unit, from a per-AU picture-cadence clock.
     *
     * The source's own PTS (USB arrival time) is bursty garbage (deltas from
     * 1.5 ms to 170 ms for a nominal 33 ms frame period) because h12 frames
     * arrive in USB bursts. QGC's rtpjitterbuffer schedules strictly off RTP
     * timestamps: AUs stamped 1.5 ms apart that arrive 33 ms apart look
     * 'late' and get dropped mid-AU, rendering as tearing. mpv fabricates its
     * own clock ("No video PTS!") which is why mpv played cleanly while QGC
     * tore on the same stream.
     *
     * So ignore source PTS entirely and advance one nominal frame period
     * (3000 ticks @ 90 kHz = 30 fps, matching the drone's ~29-30 fps source
     * and the SDP a=framerate:30) per emitted AU. Strictly monotonic by
     * construction.
     */
    private fun rtpTimestampForAccessUnit(@Suppress("UNUSED_PARAMETER") ptsUs: Long): Int {
        val ticks = rtpTimestampBase.toLong() + emittedAccessUnits * NOMINAL_FRAME_TICKS
        emittedAccessUnits++
        lastRtpTimestampLong = ticks
        return (ticks and 0xFFFFFFFFL).toInt()
    }

    private fun buildPacketTrace(
        payload: ByteArray,
        sequenceNumber: Int,
        timestamp: Int,
        marker: Boolean,
        sent: Boolean,
    ): RtpPacketTrace {
        val payloadNalType = if (payload.isNotEmpty()) payload[0].toInt() and 0x1F else -1
        val isFuA = payloadNalType == NAL_TYPE_FU_A && payload.size >= FU_A_HEADER_SIZE
        val nalType = if (isFuA) payload[1].toInt() and 0x1F else payloadNalType
        val fuHeader = if (isFuA) payload[1].toInt() and 0xFF else 0
        return RtpPacketTrace(
            sequenceNumber = sequenceNumber,
            timestamp = timestamp,
            marker = marker,
            payloadBytes = payload.size,
            nalType = nalType,
            fuStart = isFuA && (fuHeader and 0x80) != 0,
            fuEnd = isFuA && (fuHeader and 0x40) != 0,
            sent = sent,
        )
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

    private fun onAccessUnitSentSafely(stats: RtpAccessUnitSendStats) {
        try {
            onAccessUnitSent(stats)
        } catch (_: Throwable) {
            // Keep RTP delivery independent from diagnostics.
        }
    }

    private fun onSendErrorSafely(error: Exception) {
        try {
            onSendError(error)
        } catch (_: Throwable) {
            // Keep RTP delivery independent from diagnostics.
        }
    }

    /** Close the underlying RTP transport. */
    fun close() {
        val sinkClose = closeTarget
        if (sinkClose != null) {
            sinkClose()
            return
        }
        val socket = rtpSocket
        if (socket != null && !socket.isClosed) {
            socket.close()
        }
    }

    private data class PacketSendResult(
        val sent: Boolean,
        val error: Exception?,
        val trace: RtpPacketTrace,
    )
}
