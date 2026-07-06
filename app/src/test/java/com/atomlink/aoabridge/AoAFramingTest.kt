package com.atomlink.aoabridge

import com.atomlink.aoabridge.mission.WaypointProtocol
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

class AoAFramingTest {

    private val framing = AoAFraming()

    @Test
    fun testParseCompleteAoAFrame() {
        val inner = byteArrayOf(0xFF.toByte(), 0xFD.toByte(), 0x10, 0x00, 0x21, 0x0D)
        val wrapped = framing.wrapAoA(inner)
        val frames = framing.parseFrames(wrapped)
        assertTrue(frames.isNotEmpty())
        assertEquals(0x14, frames[0].type)
        assertEquals(inner.size, frames[0].payload.size)
    }

    @Test
    fun testInferControlType() {
        val controlFrame = byteArrayOf(
            0xFF.toByte(), 0xFD.toByte(), 0x10.toByte(), 0x00.toByte(),
            0x21.toByte(), 0x0D.toByte(), 0x00.toByte(), 0x00.toByte(),
            0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(),
            0x00.toByte(), 0x00.toByte(), 0x00.toByte()
        )
        assertEquals(0x14, framing.inferAoAType(controlFrame))
    }

    @Test
    fun testInferMediaType() {
        val payload = "test".toByteArray()
        val inner = byteArrayOf(
            0xFF.toByte(), 0xFD.toByte(), 0x04.toByte(), 0x00.toByte(),
            0x00.toByte(), 0x12.toByte(), 0x6E.toByte(), 0x01.toByte()
        ) + payload
        assertEquals(0x15, framing.inferAoAType(inner))
    }

    @Test
    fun testInferMediaTypeD8() {
        val inner = byteArrayOf(
            0xFF.toByte(), 0xFD.toByte(), 0x04.toByte(), 0x00.toByte(),
            0x00.toByte(), 0x12.toByte(), 0xD8.toByte(), 0x01.toByte()
        )
        assertEquals(0x15, framing.inferAoAType(inner))
    }

    @Test
    fun testInferMediaTypeD9() {
        val inner = byteArrayOf(
            0xFF.toByte(), 0xFD.toByte(), 0x04.toByte(), 0x00.toByte(),
            0x00.toByte(), 0x12.toByte(), 0xD9.toByte(), 0x01.toByte()
        )
        assertEquals(0x15, framing.inferAoAType(inner))
    }

    @Test
    fun testWrapAndParseRoundTrip() {
        val testFrames = listOf(
            byteArrayOf(0xFF.toByte(), 0xFD.toByte(), 0x10, 0x00, 0x21, 0x0D, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
            byteArrayOf(0xFF.toByte(), 0xFD.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x12.toByte(), 0x6E.toByte(), 0x01.toByte())
        )
        testFrames.forEach { inner ->
            val wrapped = framing.wrapAoA(inner)
            val parsed = framing.parseFrames(wrapped)
            assertTrue(parsed.isNotEmpty())
            assertEquals(inner.size, parsed[0].payload.size)
            assertTrue(inner.contentEquals(parsed[0].payload))
        }
    }

    @Test
    fun testParseEmptyData() {
        val frames = framing.parseFrames(byteArrayOf())
        assertTrue(frames.isEmpty())
    }

    @Test
    fun testParseNoFrameMarker() {
        val data = byteArrayOf(0x00, 0x01, 0x02, 0x03)
        val frames = framing.parseFrames(data)
        assertTrue(frames.isEmpty())
    }

    @Test
    fun testZeroLengthPayload() {
        val zeroPayload = byteArrayOf(
            0xFE.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x14,
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00
        )
        val frames = framing.parseFrames(zeroPayload)
        assertTrue(frames.isNotEmpty())
        assertEquals(0x14, frames[0].type)
        assertEquals(0, frames[0].payload.size)
    }

    @Test
    fun testMultipleFramesInOneRead() {
        val inner = byteArrayOf(0xFF.toByte(), 0xFD.toByte(), 0x10, 0x00, 0x21, 0x0D)
        val wrapped = framing.wrapAoA(inner)
        val multi = wrapped + wrapped
        val frames = framing.parseFrames(multi)
        assertEquals(2, frames.size)
        assertEquals(0x14, frames[0].type)
        assertEquals(0x14, frames[1].type)
    }

    @Test
    fun testGarbageBeforeFrame() {
        val inner = byteArrayOf(0xFF.toByte(), 0xFD.toByte(), 0x10, 0x00, 0x21, 0x0D)
        val wrapped = framing.wrapAoA(inner)
        val garbage = byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04) + wrapped
        val frames = framing.parseFrames(garbage)
        assertEquals(1, frames.size)
        assertEquals(0x14, frames[0].type)
    }

    @Test
    fun testOversizedLengthSkipped() {
        val badLen = byteArrayOf(
            0xFE.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x14,
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x01, 0x86.toByte(), 0xA0.toByte(),  // 100000 > 65536
            0x00, 0x00, 0x00, 0x00
        )
        val frames = framing.parseFrames(badLen)
        assertTrue(frames.isEmpty())
    }

    @Test
    fun testPartialFrameNotParsed() {
        val inner = byteArrayOf(0xFF.toByte(), 0xFD.toByte(), 0x10, 0x00, 0x21, 0x0D)
        val wrapped = framing.wrapAoA(inner)
        val partial = wrapped.copyOfRange(0, 12)
        val frames = framing.parseFrames(partial)
        assertTrue(frames.isEmpty())
    }

    @Test
    fun testInferMediaType16() {
        // sub=0x16 is CameraFunction (e.g. H.265 preview toggle)
        val inner = byteArrayOf(
            0xFF.toByte(), 0xFD.toByte(), 0x08.toByte(), 0x00.toByte(),
            0x00.toByte(), 0x12.toByte(), 0x16.toByte(), 0xa6.toByte(), 0x00.toByte(), 0x01.toByte()
        )
        assertEquals(0x15, framing.inferAoAType(inner))
    }

    @Test
    fun testCameraSettingFramesUseMediaType() {
        val frames = listOf(
            WaypointProtocol.buildSetCameraModeFrame(WaypointProtocol.CAML_MODE_RECORD, WaypointProtocol.CAML_SUB_SINGLE),
            WaypointProtocol.buildSetPhotoResolutionFrame(0),
            WaypointProtocol.buildSetRecordResolutionFrame(0),
            WaypointProtocol.buildSetWbExposureFrame(iso = 100, ssUp = 1, ssDown = 1000),
        )

        frames.forEach { inner ->
            assertEquals(0x15, framing.inferAoAType(inner))
            assertEquals(0x15, framing.wrapAoA(inner)[7].toInt() and 0xFF)
        }
    }

    @Test
    fun testInferenceShortFrame() {
        val short = byteArrayOf(0xFF.toByte(), 0xFD.toByte(), 0x10, 0x00)
        assertEquals(0x14, framing.inferAoAType(short))
    }

    @Test
    fun testInferFpvTypeSetMacs() {
        // cmd=0x1611 (set MACs) — drone switching frame
        // fffd0c00111666000000e5156765009f
        val inner = byteArrayOf(
            0xFF.toByte(), 0xFD.toByte(), 0x0C.toByte(), 0x00.toByte(),
            0x11.toByte(), 0x16.toByte(),  // cmd = 0x1611 (LE)
            0x66.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(),  // local_mac
            0xE5.toByte(), 0x15.toByte(), 0x67.toByte(), 0x65.toByte(),  // ap_mac
            0x00.toByte(),  // trailing 0x00
            0x9F.toByte()   // checksum
        )
        assertEquals(0x16, framing.inferAoAType(inner))
    }

    @Test
    fun testInferFpvTypeStartPair() {
        // cmd=0x1603 (start pairing) — drone switching frame
        // fffd0300031616
        val inner = byteArrayOf(
            0xFF.toByte(), 0xFD.toByte(), 0x03.toByte(), 0x00.toByte(),
            0x03.toByte(), 0x16.toByte(),  // cmd = 0x1603 (LE)
            0x16.toByte()   // checksum
        )
        assertEquals(0x16, framing.inferAoAType(inner))
    }

    @Test
    fun testInferFpvTypeOtherCmds() {
        // Other 0x16xx commands (e.g. 0x1601 freq sweep) also use type 0x16
        val inner = byteArrayOf(
            0xFF.toByte(), 0xFD.toByte(), 0x03.toByte(), 0x00.toByte(),
            0x01.toByte(), 0x16.toByte(),  // cmd = 0x1601 (LE)
            0x00.toByte()
        )
        assertEquals(0x16, framing.inferAoAType(inner))
    }

    @Test
    fun testInferenceNonMatchingStart() {
        val nonMatching = byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06)
        assertEquals(0x14, framing.inferAoAType(nonMatching))
    }
}
