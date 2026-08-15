package com.atomlink.aoabridge.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AsyncAccessUnitSenderTest {

    @Test
    fun stats_trackQueueDepthDropsAndTiming() {
        var nowNs = 0L
        val sendStarted = CountDownLatch(1)
        val allowFirstSendToFinish = CountDownLatch(1)
        val deliveredLatch = CountDownLatch(3)

        val sender = AsyncAccessUnitSender(
            queueCapacity = 2,
            sendAccessUnit = { au ->
                if (au.ptsUs == 1L) {
                    sendStarted.countDown()
                    assertTrue(allowFirstSendToFinish.await(2, TimeUnit.SECONDS))
                }
                nowNs += 2_000_000L
                deliveredLatch.countDown()
            },
            nowNs = { nowNs },
            minSendGapNs = 0L,
            threadName = "AsyncAuSenderStats",
        )

        try {
            nowNs = 1_000_000L
            assertTrue(sender.offer(au(1, key = false)))
            assertTrue(sendStarted.await(1, TimeUnit.SECONDS))

            nowNs = 2_000_000L
            assertTrue(sender.offer(au(2, key = false)))
            nowNs = 3_000_000L
            assertTrue(sender.offer(au(3, key = false)))
            nowNs = 4_000_000L
            assertTrue(sender.offer(au(4, key = false)))

            allowFirstSendToFinish.countDown()
            assertTrue(deliveredLatch.await(2, TimeUnit.SECONDS))

            val stats = sender.stats()
            assertEquals(0, stats.currentQueueDepth)
            assertEquals(2, stats.maxQueueDepth)
            assertEquals(4L, stats.acceptedAccessUnits)
            assertEquals(3L, stats.processedAccessUnits)
            assertEquals(1L, stats.droppedQueuedAccessUnits)
            assertEquals(0L, stats.droppedQueuedKeyframes)
            assertEquals(0L, stats.droppedIncomingAccessUnits)
            assertTrue((stats.queueDelayAvgMs ?: 0.0) > 0.0)
            assertTrue((stats.queueDelayMaxMs ?: 0.0) >= (stats.queueDelayAvgMs ?: 0.0))
            assertTrue((stats.sendDurationAvgMs ?: 0.0) >= 2.0)
            assertTrue((stats.sendDurationMaxMs ?: 0.0) >= (stats.sendDurationAvgMs ?: 0.0))
        } finally {
            allowFirstSendToFinish.countDown()
            sender.close()
        }
    }

    @Test
    fun queueFull_dropsOldestQueuedNonKeyframe() {
        val deliveredPts = CopyOnWriteArrayList<Long>()
        val sendStarted = CountDownLatch(1)
        val allowFirstSendToFinish = CountDownLatch(1)
        val deliveredLatch = CountDownLatch(3)

        val sender = AsyncAccessUnitSender(
            queueCapacity = 2,
            sendAccessUnit = { au ->
                deliveredPts += au.ptsUs
                if (au.ptsUs == 1L) {
                    sendStarted.countDown()
                    assertTrue(allowFirstSendToFinish.await(2, TimeUnit.SECONDS))
                }
                deliveredLatch.countDown()
            },
            minSendGapNs = 0L,
            threadName = "AsyncAuSenderTest1",
        )

        try {
            assertTrue(sender.offer(au(1, key = false)))
            assertTrue(sendStarted.await(1, TimeUnit.SECONDS))

            assertTrue(sender.offer(au(2, key = false)))
            assertTrue(sender.offer(au(3, key = false)))
            assertTrue(sender.offer(au(4, key = false)))

            allowFirstSendToFinish.countDown()
            assertTrue(deliveredLatch.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(1L, 3L, 4L), deliveredPts.toList())
        } finally {
            allowFirstSendToFinish.countDown()
            sender.close()
        }
    }

    @Test
    fun queueFull_dropsIncomingNonKeyframeWhenOnlyKeyframesAreQueued() {
        val deliveredPts = CopyOnWriteArrayList<Long>()
        val sendStarted = CountDownLatch(1)
        val allowFirstSendToFinish = CountDownLatch(1)
        val deliveredLatch = CountDownLatch(3)

        val sender = AsyncAccessUnitSender(
            queueCapacity = 2,
            sendAccessUnit = { au ->
                deliveredPts += au.ptsUs
                if (au.ptsUs == 1L) {
                    sendStarted.countDown()
                    assertTrue(allowFirstSendToFinish.await(2, TimeUnit.SECONDS))
                }
                deliveredLatch.countDown()
            },
            minSendGapNs = 0L,
            threadName = "AsyncAuSenderTest2",
        )

        try {
            assertTrue(sender.offer(au(1, key = true)))
            assertTrue(sendStarted.await(1, TimeUnit.SECONDS))

            assertTrue(sender.offer(au(2, key = true)))
            assertTrue(sender.offer(au(3, key = true)))
            assertFalse(sender.offer(au(4, key = false)))

            allowFirstSendToFinish.countDown()
            assertTrue(deliveredLatch.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(1L, 2L, 3L), deliveredPts.toList())
        } finally {
            allowFirstSendToFinish.countDown()
            sender.close()
        }
    }

    @Test
    fun incomingKeyframe_evictsQueuedNonKeyframesToReduceLatency() {
        val deliveredPts = CopyOnWriteArrayList<Long>()
        val sendStarted = CountDownLatch(1)
        val allowFirstSendToFinish = CountDownLatch(1)
        val deliveredLatch = CountDownLatch(2)

        val sender = AsyncAccessUnitSender(
            queueCapacity = 2,
            sendAccessUnit = { au ->
                deliveredPts += au.ptsUs
                if (au.ptsUs == 1L) {
                    sendStarted.countDown()
                    assertTrue(allowFirstSendToFinish.await(2, TimeUnit.SECONDS))
                }
                deliveredLatch.countDown()
            },
            minSendGapNs = 0L,
            threadName = "AsyncAuSenderTest3",
        )

        try {
            assertTrue(sender.offer(au(1, key = false)))
            assertTrue(sendStarted.await(1, TimeUnit.SECONDS))

            assertTrue(sender.offer(au(2, key = false)))
            assertTrue(sender.offer(au(3, key = false)))
            assertTrue(sender.offer(au(4, key = true)))

            allowFirstSendToFinish.countDown()
            assertTrue(deliveredLatch.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(1L, 4L), deliveredPts.toList())
        } finally {
            allowFirstSendToFinish.countDown()
            sender.close()
        }
    }

    private fun au(ptsUs: Long, key: Boolean): EncodedAccessUnit {
        val nalHeader = if (key) 0x65 else 0x61
        return EncodedAccessUnit(
            data = byteArrayOf(0x00, 0x00, 0x00, 0x01, nalHeader.toByte(), 0x01),
            isKeyFrame = key,
            ptsUs = ptsUs,
        )
    }

    @Test
    fun pacingSpreadsBurstSendsAcrossNominalGap() {
        // Regression (2026-08-26): a USB input clump enqueued as a burst must
        // not be blasted to the socket in one go - QGC's rtpjitterbuffer
        // (drop-on-latency) overflows and drops packets mid-AU (block
        // artifacts under motion). Sends must be spread >= minSendGapNs.
        val sendTimesNs = mutableListOf<Long>()
        val allSent = CountDownLatch(4)
        val realClock = { System.nanoTime() }
        val sender = AsyncAccessUnitSender(
            queueCapacity = 8,
            sendAccessUnit = { _ ->
                sendTimesNs += System.nanoTime()
                allSent.countDown()
            },
            nowNs = realClock,
            threadName = "AsyncAuSenderPacing",
            minSendGapNs = 25_000_000L,
        )
        try {
            // Enqueue a burst of 4 AUs at once (simulates a USB clump).
            repeat(4) { index ->
                sender.offer(EncodedAccessUnit(byteArrayOf(1), false, index.toLong()))
            }
            assertTrue(allSent.await(3, TimeUnit.SECONDS))
            for (i in 1 until sendTimesNs.size) {
                val gapNs = sendTimesNs[i] - sendTimesNs[i - 1]
                assertTrue(
                    "inter-send gap ${gapNs / 1_000_000}ms below pacing floor",
                    gapNs >= 20_000_000L,
                )
            }
        } finally {
            sender.close()
        }
    }
}
