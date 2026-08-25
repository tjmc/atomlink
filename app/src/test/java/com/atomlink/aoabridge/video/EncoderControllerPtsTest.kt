package com.atomlink.aoabridge.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [EncoderController.nextPtsUs] virtual RTP clock.
 *
 * Guards the fix for asymmetric drift handling: the original implementation
 * only snapped forward when behind wall clock, so a persistently slow encoder
 * (~27 fps vs configured 30) would advance the virtual clock unboundedly
 * ahead of wall clock. See commit 80daaa2 review notes.
 */
class EncoderControllerPtsTest {

    private fun newController() = EncoderController(1280, 720) { }

    private val frameDurUs = 1_000_000L / EncoderController.SOURCE_FPS
    private val threshold = 100_000L

    @Test
    fun firstFrameSeedsFromWallClock() {
        val c = newController()
        assertEquals(10_000_000L, c.nextPtsUs(10_000_000L))
    }

    @Test
    fun steadyCadenceProducesConstantDeltas() {
        val c = newController()
        var wall = 1_000_000L
        val ptss = mutableListOf<Long>()
        repeat(10) {
            ptss += c.nextPtsUs(wall)
            wall += frameDurUs
        }
        val deltas = ptss.zipWithNext { a, b -> b - a }.toSet()
        assertEquals("expected exactly one constant delta", 1, deltas.size)
        assertEquals(frameDurUs, deltas.single())
    }

    @Test
    fun snapsForwardWhenEncoderStalls() {
        val c = newController()
        c.nextPtsUs(1_000_000L)
        // Wall clock jumps forward by 1s (stall). Virtual candidate is now
        // far behind wall clock; should snap to nowUs.
        val pts = c.nextPtsUs(2_000_000L)
        assertEquals(2_000_000L, pts)
    }

    @Test
    fun capsForwardAdvanceWhenEncoderRunsSlow() {
        // Simulate the observed real-world case: SOURCE_FPS=30 but encoder
        // emits at 24 fps. Virtual clock advances 1/30s per call; wall clock
        // advances 1/24s per call. Without a cap, virtual pulls ahead
        // unboundedly. With the cap, drift stays <= threshold.
        val c = newController()
        val slowFrameDurUs = 1_000_000L / 24
        var wall = 1_000_000L
        var lastPts = c.nextPtsUs(wall)
        var maxAhead = 0L
        repeat(600) { // 25s of slow emission
            wall += slowFrameDurUs
            val pts = c.nextPtsUs(wall)
            assertTrue("PTS must be monotonic (prev=$lastPts, cur=$pts)", pts > lastPts)
            val ahead = pts - wall
            if (ahead > maxAhead) maxAhead = ahead
            lastPts = pts
        }
        assertTrue(
            "virtual clock ran ahead of wall clock by $maxAhead us (cap=$threshold)",
            maxAhead <= threshold,
        )
    }

    @Test
    fun monotonicUnderWallClockJitter() {
        val c = newController()
        var lastPts = c.nextPtsUs(5_000_000L)
        // Wall clock wanders backward slightly (should not happen with
        // nanoTime, but the +1 floor must still hold).
        val wallSequence = longArrayOf(
            5_000_000L, 5_030_000L, 4_990_000L, 5_050_000L, 5_100_000L,
        )
        for (w in wallSequence) {
            val pts = c.nextPtsUs(w)
            assertTrue("PTS regressed: prev=$lastPts, cur=$pts, wall=$w", pts > lastPts)
            lastPts = pts
        }
    }
}
