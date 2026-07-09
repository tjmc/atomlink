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
    fun resetAssemblerDropsPendingPartialAccessUnit() {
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

        assertEquals(0, accessUnits.size)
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
