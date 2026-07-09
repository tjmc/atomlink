package com.atomlink.aoabridge.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue

class DecoderQueueBackpressureTest {

    private fun frame(sequence: Int) = H12Frame(
        nalBytes = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67.toByte()),
        width = 1920,
        height = 1080,
        sequence = sequence,
        dataType = 1,
        intraFlag = 1,
        receivedAtNs = sequence.toLong(),
    )

    @Test
    fun belowCapacity_doesNotDrainOrTriggerOverflow() {
        val queue = LinkedBlockingQueue<H12Frame>(16)
        repeat(15) { queue.offer(frame(it)) }

        var dropped = 0
        var overflowCalls = 0
        val drained = drainDecoderQueueBackpressure(
            frameQueue = queue,
            maxQueueSize = 16,
            drainThreshold = 8,
            onFrameDropped = { dropped++ },
            onOverflowDrained = { overflowCalls++ },
        )

        assertEquals(0, drained)
        assertEquals(0, dropped)
        assertEquals(0, overflowCalls)
        assertEquals(15, queue.size)
    }

    @Test
    fun atCapacity_drainsOldestAndTriggersOverflowOnce() {
        val queue = LinkedBlockingQueue<H12Frame>(16)
        repeat(16) { queue.offer(frame(it)) }

        var dropped = 0
        var overflowDrained: Int? = null
        val drained = drainDecoderQueueBackpressure(
            frameQueue = queue,
            maxQueueSize = 16,
            drainThreshold = 8,
            onFrameDropped = { dropped++ },
            onOverflowDrained = { overflowDrained = it },
        )

        assertEquals(8, drained)
        assertEquals(8, dropped)
        assertEquals(8, overflowDrained)
        assertEquals(8, queue.size)
        assertTrue(queue.remainingCapacity() >= 8)
    }
}
