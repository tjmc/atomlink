package com.atomlink.aoabridge.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class RtspFrameReaderTest {

    @Test
    fun parsesRtspRequestWithHeaders() {
        val input = ascii(
            "OPTIONS rtsp://host/atom2 RTSP/1.0\r\n" +
                "CSeq: 1\r\n" +
                "User-Agent: test\r\n" +
                "\r\n"
        )
        val reader = RtspFrameReader(ByteArrayInputStream(input))

        val event = reader.readEvent()

        require(event is RtspReadEvent.Request)
        assertEquals("OPTIONS rtsp://host/atom2 RTSP/1.0", event.requestLine)
        assertEquals("1", event.headers["cseq"])
        assertEquals("test", event.headers["user-agent"])
    }

    @Test
    fun parsesInterleavedFrame() {
        val payload = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val input = buildFrame {
            writeByte('$'.code)
            writeByte(1)                       // channel
            writeByte(0); writeByte(4)         // length = 4
            write(payload)
        }
        val reader = RtspFrameReader(ByteArrayInputStream(input))

        val event = reader.readEvent()

        require(event is RtspReadEvent.Interleaved)
        assertEquals(1, event.channel)
        assertArrayEquals(payload, event.payload)
    }

    @Test
    fun parsesRequestThenInterleavedThenRequest() {
        val input = buildFrame {
            writeAscii("OPTIONS rtsp://host/atom2 RTSP/1.0\r\nCSeq: 1\r\n\r\n")
            // Interleaved frame with payload containing CR, LF, and $ bytes.
            writeByte('$'.code)
            writeByte(1)
            writeByte(0); writeByte(6)
            write(byteArrayOf(0x0A, 0x0D, 0x00, 0xFF.toByte(), 0x20, 0x24))
            writeAscii("TEARDOWN rtsp://host/atom2 RTSP/1.0\r\nCSeq: 2\r\n\r\n")
        }
        val reader = RtspFrameReader(ByteArrayInputStream(input))

        val e1 = reader.readEvent()
        require(e1 is RtspReadEvent.Request)
        assertEquals("OPTIONS rtsp://host/atom2 RTSP/1.0", e1.requestLine)
        assertEquals("1", e1.headers["cseq"])

        val e2 = reader.readEvent()
        require(e2 is RtspReadEvent.Interleaved)
        assertEquals(1, e2.channel)
        assertArrayEquals(byteArrayOf(0x0A, 0x0D, 0x00, 0xFF.toByte(), 0x20, 0x24), e2.payload)

        val e3 = reader.readEvent()
        require(e3 is RtspReadEvent.Request)
        assertEquals("TEARDOWN rtsp://host/atom2 RTSP/1.0", e3.requestLine)
        assertEquals("2", e3.headers["cseq"])

        assertNull(reader.readEvent())
    }

    @Test
    fun interleavedPayloadContainingCrLfAndDollarDoesNotDesyncParser() {
        // Payload is specifically chosen to include bytes that would break
        // a readLine()-based parser: \r\n sequences and $ (0x24).
        val evilPayload = byteArrayOf(
            '\r'.code.toByte(), '\n'.code.toByte(),  // fake CRLF
            '$'.code.toByte(), 0x01, 0x00, 0x04,     // fake $ frame header
            'P'.code.toByte(), 'L'.code.toByte(),     // fake "PL" (start of "PLAY")
            '\r'.code.toByte(), '\n'.code.toByte(),   // another fake CRLF
        )
        val input = buildFrame {
            writeByte('$'.code)
            writeByte(1)
            writeByte((evilPayload.size shr 8) and 0xFF)
            writeByte(evilPayload.size and 0xFF)
            write(evilPayload)
            writeAscii("PLAY rtsp://host/atom2 RTSP/1.0\r\nCSeq: 3\r\n\r\n")
        }
        val reader = RtspFrameReader(ByteArrayInputStream(input))

        val e1 = reader.readEvent()
        require(e1 is RtspReadEvent.Interleaved)
        assertArrayEquals(evilPayload, e1.payload)

        val e2 = reader.readEvent()
        require(e2 is RtspReadEvent.Request)
        assertEquals("PLAY rtsp://host/atom2 RTSP/1.0", e2.requestLine)
        assertEquals("3", e2.headers["cseq"])
    }

    @Test
    fun eofBetweenEventsReturnsNull() {
        val input = ascii("OPTIONS rtsp://host/atom2 RTSP/1.0\r\nCSeq: 1\r\n\r\n")
        val reader = RtspFrameReader(ByteArrayInputStream(input))

        val event = reader.readEvent()
        require(event is RtspReadEvent.Request)

        assertNull(reader.readEvent())
    }

    @Test
    fun eofInInterleavedHeaderThrowsIOException() {
        // Only $ and channel byte — missing length bytes.
        val input = byteArrayOf('$'.code.toByte(), 0x01)
        val reader = RtspFrameReader(ByteArrayInputStream(input))

        try {
            reader.readEvent()
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("EOF"))
        }
    }

    @Test
    fun eofInInterleavedPayloadThrowsIOException() {
        // Header says 4 bytes but only 2 are available.
        val input = buildFrame {
            writeByte('$'.code)
            writeByte(1)
            writeByte(0); writeByte(4)
            writeByte(0xDE); writeByte(0xAD)
        }
        val reader = RtspFrameReader(ByteArrayInputStream(input))

        try {
            reader.readEvent()
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("EOF"))
        }
    }

    @Test
    fun acceptsBareLfLineEndings() {
        val input = ascii("OPTIONS rtsp://host/atom2 RTSP/1.0\nCSeq: 1\n\n")
        val reader = RtspFrameReader(ByteArrayInputStream(input))

        val event = reader.readEvent()

        require(event is RtspReadEvent.Request)
        assertEquals("OPTIONS rtsp://host/atom2 RTSP/1.0", event.requestLine)
        assertEquals("1", event.headers["cseq"])
    }

    @Test
    fun acceptsBareCrLineEndings() {
        val input = ascii("OPTIONS rtsp://host/atom2 RTSP/1.0\rCSeq: 1\r\r")
        val reader = RtspFrameReader(ByteArrayInputStream(input))

        val event = reader.readEvent()

        require(event is RtspReadEvent.Request)
        assertEquals("OPTIONS rtsp://host/atom2 RTSP/1.0", event.requestLine)
        assertEquals("1", event.headers["cseq"])
    }

    @Test
    fun zeroLengthInterleavedFrameIsParsed() {
        val input = buildFrame {
            writeByte('$'.code)
            writeByte(0)
            writeByte(0); writeByte(0)  // length = 0
        }
        val reader = RtspFrameReader(ByteArrayInputStream(input))

        val event = reader.readEvent()

        require(event is RtspReadEvent.Interleaved)
        assertEquals(0, event.channel)
        assertEquals(0, event.payload.size)
    }

    // -- helpers --

    private fun ascii(s: String): ByteArray = s.toByteArray(Charsets.US_ASCII)

    private fun buildFrame(block: FrameBuilder.() -> Unit): ByteArray {
        val builder = FrameBuilder()
        builder.block()
        return builder.toByteArray()
    }

    private class FrameBuilder {
        private val out = ByteArrayOutputStream()

        fun writeByte(b: Int) { out.write(b) }
        fun write(bytes: ByteArray) { out.write(bytes) }
        fun writeAscii(s: String) { out.write(s.toByteArray(Charsets.US_ASCII)) }
        fun toByteArray(): ByteArray = out.toByteArray()
    }
}
