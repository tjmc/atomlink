package com.atomlink.aoabridge.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end replay test scoped by
 * atom_docs/docs/plans/2026-08-25-minimal-rtsp-stability-plan.md step 4:
 *
 * Feed synthetic Annex-B through H264PassthroughController and confirm:
 *  - SPS/PPS is detected and cached,
 *  - SDP can be generated from cached parameter sets,
 *  - at least one RTP packet is produced by the packetizer sink,
 *  - the RTSP PLAY keyframe-request callback is invoked.
 *
 * Intentionally does not open sockets or exercise real RTSP transport.
 */
class PassthroughReplayTest {

    @Test
    fun replaysSourceStreamThroughPassthroughSdpAndRtp() {
        // 1) Wire passthrough into an RtspServer and feed one keyframe AU.
        val forwarded = mutableListOf<EncodedAccessUnit>()
        val rtspServer = RtspServer(port = 0, onAccessUnit = {})
        val passthrough = H264PassthroughController(
            onAccessUnit = { au ->
                forwarded += au
                rtspServer.feedPassthroughAccessUnit(au)
            },
        )
        rtspServer.setPassthrough(passthrough)
        rtspServer.setPlaybackSource(RtspServer.PlaybackSource.PASSTHROUGH)

        var keyframeRequests = 0
        rtspServer.setKeyframeRequester {
            keyframeRequests++
            true
        }

        passthrough.feedH264Frame(
            H12Frame(
                nalBytes = h264SpsPpsIdrFrame(),
                width = 640,
                height = 360,
                sequence = 1,
                dataType = 0,
                intraFlag = 1,
                receivedAtNs = 1_000_000L,
            )
        )
        passthrough.feedH264Frame(
            H12Frame(
                nalBytes = h264PFrame(),
                width = 640,
                height = 360,
                sequence = 2,
                dataType = 0,
                intraFlag = 0,
                receivedAtNs = 2_000_000L,
            )
        )

        assertTrue("SPS/PPS not detected", passthrough.hasParameterSets)
        assertNotNull(passthrough.getSps())
        assertNotNull(passthrough.getPps())
        assertNotNull(passthrough.getProfileLevelId())
        assertFalse("passthrough forwarded no AUs", forwarded.isEmpty())
        assertTrue("first AU should be keyframe", forwarded.first().isKeyFrame)

        // 2) SDP generated from cached params contains H.264 payload type,
        //    a sprop-parameter-sets fmtp, and the atom2 control track.
        val sdp = rtspServer.buildSdp()
        assertTrue("SDP missing rtpmap: $sdp", sdp.contains("a=rtpmap:96 H264/90000"))
        assertTrue("SDP missing sprop-parameter-sets: $sdp",
            sdp.contains("sprop-parameter-sets="))
        assertTrue("SDP missing control track: $sdp",
            sdp.contains("a=control:track1"))

        // 3) Packetize a keyframe AU into RTP through the sink constructor and
        //    confirm at least one packet lands with H.264 payload type 96.
        val packets = mutableListOf<ByteArray>()
        val packetizer = RtpPacketizer(
            payloadType = 96,
            maxPayloadSize = 1400,
            packetSink = { packets += it.copyOf() },
        )
        packetizer.sendAccessUnit(forwarded.first())
        assertFalse("packetizer produced no RTP", packets.isEmpty())
        val first = packets.first()
        assertTrue("RTP packet too short", first.size >= 12)
        assertEquals("wrong RTP payload type",
            96, first[1].toInt() and 0x7F)

        // 4) PLAY on the passthrough source must request a source keyframe.
        val playResult = rtspServer.requestJoinKeyframeForPlay("TESTPLAY")
        assertEquals("source:true", playResult)
        assertEquals(1, keyframeRequests)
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

    private fun h264PFrame(): ByteArray {
        return byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x61, 0x9A.toByte(), 0x10,
        )
    }
}
