package com.atomlink.aoabridge.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

class InnerFrameParserFlightSettingsTest {
    @Test
    fun parsesOfficialFlightSettingsAckPayload() {
        val payload = byteArrayOf(
            0x01, // subtype: current/set flight settings response
            0x34, 0x12, // request id echoed by firmware/app parser metadata
            0x00, // success
            0x78, 0x00, // limitHeight 120m
            0xF4.toByte(), 0x01, // limitDistance 500m
            0x1E, 0x00, // returnHeight 30m
            0x00, // beginner off
            0x00, // rocker mode
            0x00, // lost action
            0x01, // speed mode normal
            0x00, 0x00, 0x00, 0x00, // channel mapping
        )
        val frame = slinkFrame(cmd = 0x020A, payload = payload)
        val updates = mutableListOf<InnerFrameParser.PartialTelemetryUpdate>()

        InnerFrameParser.parse(outerType = 0x21, data = frame) { updates += it }

        val settings = updates.single().flightSettings
        assertNotNull(settings)
        settings!!
        assertEquals(0x1234, settings.requestId)
        assertEquals(120, settings.limitHeightM)
        assertEquals(500, settings.limitDistanceM)
        assertEquals(30, settings.returnHeightM)
        assertFalse(settings.beginnerMode)
        assertEquals(0, settings.rockerMode)
        assertEquals(0, settings.lostAction)
        assertEquals(1, settings.speedMode)
    }

    private fun slinkFrame(cmd: Int, payload: ByteArray): ByteArray {
        val len = payload.size + 3
        val frame = ByteArray(6 + payload.size)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xFD.toByte()
        frame[2] = (len and 0xFF).toByte()
        frame[3] = ((len ushr 8) and 0xFF).toByte()
        frame[4] = (cmd and 0xFF).toByte()
        frame[5] = ((cmd ushr 8) and 0xFF).toByte()
        payload.copyInto(frame, destinationOffset = 6)
        return frame + xor(frame, start = 2)
    }

    private fun xor(data: ByteArray, start: Int): Byte {
        var x = 0
        for (i in start until data.size) {
            x = x xor (data[i].toInt() and 0xFF)
        }
        return x.toByte()
    }
}
