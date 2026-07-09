package com.atomlink.aoabridge.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PreviewBootstrapperTest {

    @Test
    fun buildIdrRequestFrame_matchesKnownWorkingBytes() {
        val bootstrapper = PreviewBootstrapper(UsbTxQueue())

        val frame = bootstrapper.buildIdrRequestFrame()

        assertEquals("fffd04000012d9cf", frame.toHex())
    }

    @Test
    fun buildLiveviewParamFrame_usesLittleEndianRates() {
        val bootstrapper = PreviewBootstrapper(UsbTxQueue())

        val frame = bootstrapper.buildLiveviewParamFrame(
            h264Level = 1,
            h264Rate = 0x1234,
            h265Level = 2,
            h265Rate = 0x5678,
        )

        assertEquals(14, frame.size)
        assertEquals(0xFF.toByte(), frame[0])
        assertEquals(0xFD.toByte(), frame[1])
        assertEquals(0x0A.toByte(), frame[2])
        assertEquals(0x00.toByte(), frame[3])
        assertEquals(0x00.toByte(), frame[4])
        assertEquals(0x12.toByte(), frame[5])
        assertEquals(0xD8.toByte(), frame[6])

        val payload = frame.copyOfRange(7, 13)
        assertArrayEquals(
            byteArrayOf(
                0x01,
                0x34,
                0x12,
                0x02,
                0x78,
                0x56,
            ),
            payload,
        )
    }

    @Test
    fun bootstrap_enqueuesExpectedFrameOrder() {
        val queue = UsbTxQueue()
        val bootstrapper = PreviewBootstrapper(queue)

        bootstrapper.bootstrap(preferH265 = false)

        val items = queue.drain(maxItems = 8)
        assertEquals(
            listOf(
                "video_bootstrap_preview_off",
                "video_bootstrap_liveview",
                "video_bootstrap_preview_on",
                "video_bootstrap_idr",
            ),
            items.map { it.source },
        )
        assertEquals("fffd04000012d9cf", items.last().inner.toHex())
    }

    @Test
    fun bootstrap_liveviewDefaultFrame_matchesExpectedBytes() {
        val bootstrapper = PreviewBootstrapper(UsbTxQueue())

        val frame = bootstrapper.buildLiveviewParamFrame()

        assertEquals("fffd0a000012d8008813008813c0", frame.toHex())
    }

    @Test
    fun bootstrap_preferH265ChangesPreviewOnFrame() {
        val queueA = UsbTxQueue()
        val queueB = UsbTxQueue()
        val bootstrapperA = PreviewBootstrapper(queueA)
        val bootstrapperB = PreviewBootstrapper(queueB)

        bootstrapperA.bootstrap(preferH265 = false)
        bootstrapperB.bootstrap(preferH265 = true)

        val startA = queueA.drain(maxItems = 8)[2].inner
        val startB = queueB.drain(maxItems = 8)[2].inner

        assertTrue(!startA.contentEquals(startB))
        assertEquals(startA[7], startB[7]) // same mask byte
        assertEquals(startA[9], startB[9]) // same remote-semi-button byte
    }

    private fun ByteArray.toHex(): String = joinToString(separator = "") { "%02x".format(it) }
}
