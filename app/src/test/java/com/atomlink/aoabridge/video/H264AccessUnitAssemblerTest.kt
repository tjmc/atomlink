package com.atomlink.aoabridge.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class H264AccessUnitAssemblerTest {

    @Test
    fun emitsCompletedIdrAuWhenNextPictureStarts() {
        val assembler = H264AccessUnitAssembler()

        val first = assembler.feed(h264SpsPpsIdrSlice0Frame(), ptsUs = 1000)
        assertTrue(first.isEmpty())

        val second = assembler.feed(h264PSlice0Frame(), ptsUs = 2000)
        assertEquals(1, second.size)
        assertTrue(second.single().isKeyFrame)
        assertEquals(1000, second.single().ptsUs)
        assertArrayEquals(h264SpsPpsIdrSlice0Frame(), second.single().data)
    }

    @Test
    fun groupsMultiSlicePictureAcrossFrames() {
        val assembler = H264AccessUnitAssembler()

        assertTrue(assembler.feed(h264PSlice0Frame(), ptsUs = 1000).isEmpty())
        assertTrue(assembler.feed(h264PSliceContinuationFrame(), ptsUs = 1500).isEmpty())

        val emitted = assembler.feed(h264PSlice0Frame(), ptsUs = 2000)
        assertEquals(1, emitted.size)
        assertFalse(emitted.single().isKeyFrame)
        assertEquals(1000, emitted.single().ptsUs)
        assertArrayEquals(h264PSlice0Frame() + h264PSliceContinuationFrame(), emitted.single().data)
    }

    private fun h264SpsPpsIdrSlice0Frame(): ByteArray {
        return byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x67, 0x64, 0x00, 0x1F,
            0x00, 0x00, 0x00, 0x01,
            0x68, 0xEE.toByte(), 0x3C, 0x80.toByte(),
            0x00, 0x00, 0x00, 0x01,
            0x65, 0x80.toByte(),
        )
    }

    private fun h264PSlice0Frame(): ByteArray {
        return byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x61, 0x80.toByte(),
        )
    }

    private fun h264PSliceContinuationFrame(): ByteArray {
        return byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x61, 0x40.toByte(),
        )
    }
}
