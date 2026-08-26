package com.atomlink.aoabridge.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class H264PassthroughControllerTest {

    @Test
    fun feedH264Frame_notifiesWhenParameterSetsSeen() {
        val accessUnits = mutableListOf<EncodedAccessUnit>()
        var parameterSetSignals = 0
        val controller = H264PassthroughController(
            onAccessUnit = { accessUnits += it },
            onParameterSetsSeen = { parameterSetSignals++ },
        )

        controller.feedH264Frame(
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
        controller.feedH264Frame(
            H12Frame(
                nalBytes = h264PFrame(),
                width = 1920,
                height = 1080,
                sequence = 2,
                dataType = 0,
                intraFlag = 0,
                receivedAtNs = 2234L,
            )
        )

        assertEquals(1, parameterSetSignals)
        assertEquals(1, accessUnits.size)
        assertTrue(accessUnits.single().isKeyFrame)
        assertTrue(controller.hasParameterSets)
    }

    @Test
    fun feedH264Frame_doesNotNotifyWithoutParameterSets() {
        val accessUnits = mutableListOf<EncodedAccessUnit>()
        var parameterSetSignals = 0
        val controller = H264PassthroughController(
            onAccessUnit = { accessUnits += it },
            onParameterSetsSeen = { parameterSetSignals++ },
        )

        controller.feedH264Frame(
            H12Frame(
                nalBytes = h264PFrame(),
                width = 1920,
                height = 1080,
                sequence = 2,
                dataType = 0,
                intraFlag = 0,
                receivedAtNs = 5678L,
            )
        )

        assertEquals(0, parameterSetSignals)
        assertEquals(0, accessUnits.size)
        assertFalse(controller.hasParameterSets)
    }

    @Test
    fun resetAssemblerDropsPendingPartialAccessUnitButForwardsCompleteFrames() {
        val accessUnits = mutableListOf<EncodedAccessUnit>()
        val controller = H264PassthroughController(
            onAccessUnit = { accessUnits += it },
        )

        controller.feedH264Frame(
            H12Frame(
                nalBytes = h264PFrame(),
                width = 1920,
                height = 1080,
                sequence = 1,
                dataType = 0,
                intraFlag = 0,
                receivedAtNs = 1000L,
            )
        )
        controller.resetAssembler()
        controller.feedH264Frame(
            H12Frame(
                nalBytes = h264PFrame(),
                width = 1920,
                height = 1080,
                sequence = 3,
                dataType = 0,
                intraFlag = 0,
                receivedAtNs = 3000L,
            )
        )
        controller.feedH264Frame(
            H12Frame(
                nalBytes = h264PFrame(),
                width = 1920,
                height = 1080,
                sequence = 4,
                dataType = 0,
                intraFlag = 0,
                receivedAtNs = 4000L,
            )
        )

        // The partial AU straddling the reset is dropped, but the complete
        // post-gap P-frame is forwarded (client conceals; intra-refresh heals).
        assertEquals(1, accessUnits.size)
        assertFalse(accessUnits.single().isKeyFrame)
    }

    @Test
    fun feedH264Frame_doesNotTreatIntraFlagAloneAsKeyframe() {
        val accessUnits = mutableListOf<EncodedAccessUnit>()
        val controller = H264PassthroughController(
            onAccessUnit = { accessUnits += it },
        )

        controller.feedH264Frame(
            H12Frame(
                nalBytes = h264PFrame(),
                width = 1920,
                height = 1080,
                sequence = 3,
                dataType = 0,
                intraFlag = 1,
                receivedAtNs = 9999L,
            )
        )

        assertEquals(0, accessUnits.size)
        assertEquals(0, controller.stats().keyframesForwarded)
    }

    @Test
    fun phantomIdrIsForwardedButNotVerified() {
        // A corrupted NAL header (type 1 → 5) after loss fakes an IDR. The
        // AU is forwarded (passthrough is a faithful pipe; the client decoder
        // conceals), but it must NOT signal onVerifiedIdr - that signal stops
        // the recovery IDR loop and must only fire on keyframe AUs that carry
        // SPS+PPS (the drone's real keyframe layout).
        val accessUnits = mutableListOf<EncodedAccessUnit>()
        var verifiedIdrSignals = 0
        val controller = H264PassthroughController(
            onAccessUnit = { accessUnits += it },
            onVerifiedIdr = { verifiedIdrSignals++ },
        )

        controller.resetAssembler()

        // Phantom IDR: NAL type 5 but no SPS/PPS in the frame or AU.
        controller.feedH264Frame(
            H12Frame(
                nalBytes = h264LoneIdrFrame(),
                width = 1920,
                height = 1080,
                sequence = 100,
                dataType = 0,
                intraFlag = 1,
                receivedAtNs = 10_000L,
            )
        )
        // Trailing P-frame flushes the pending phantom IDR AU out of the
        // assembler (AUs complete when the next one starts).
        controller.feedH264Frame(
            H12Frame(
                nalBytes = h264PFrame(),
                width = 1920,
                height = 1080,
                sequence = 101,
                dataType = 0,
                intraFlag = 0,
                receivedAtNs = 15_000L,
            )
        )

        assertEquals(1, accessUnits.size)
        assertTrue(accessUnits.single().isKeyFrame)
        assertEquals(0, verifiedIdrSignals)

        // Real IDR: SPS+PPS+IDR together — verified, forwarded.
        controller.feedH264Frame(
            H12Frame(
                nalBytes = h264SpsPpsIdrFrame(),
                width = 1920,
                height = 1080,
                sequence = 102,
                dataType = 0,
                intraFlag = 1,
                receivedAtNs = 20_000L,
            )
        )
        // Flush the real IDR AU.
        controller.feedH264Frame(
            H12Frame(
                nalBytes = h264PFrame(),
                width = 1920,
                height = 1080,
                sequence = 103,
                dataType = 0,
                intraFlag = 0,
                receivedAtNs = 25_000L,
            )
        )

        // phantom + intervening P + real IDR AU (trailing P stays pending)
        assertEquals(3, accessUnits.size)
        assertTrue(accessUnits.last().isKeyFrame)
        assertEquals(1, verifiedIdrSignals)
    }

    private fun h264LoneIdrFrame(): ByteArray {
        return byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x65, 0x88.toByte(), 0x84.toByte(),
        )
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
