package com.atomlink.aoabridge.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoIdrCoordinatorTest {

    private class FakeScheduler : RetryScheduler {
        var task: (() -> Unit)? = null
        var scheduleCalls = 0
        var shutdownCalls = 0
        var canceled = false
        var lastInitialDelayMs: Long? = null
        var lastPeriodMs: Long? = null

        override fun scheduleAtFixedRate(
            initialDelayMs: Long,
            periodMs: Long,
            task: () -> Unit,
        ): CancelHandle {
            scheduleCalls++
            lastInitialDelayMs = initialDelayMs
            lastPeriodMs = periodMs
            this.task = task
            canceled = false
            return CancelHandle { canceled = true }
        }

        override fun shutdown() {
            shutdownCalls++
        }

        fun tick() {
            task?.invoke()
        }
    }

    private class NoOpLogger : VideoIdrLogger {
        override fun info(message: String) = Unit
        override fun debug(message: String) = Unit
        override fun warn(message: String) = Unit
    }

    @Test
    fun previewStarted_startsBootstrapOnce() {
        val scheduler = FakeScheduler()
        val coordinator = VideoIdrCoordinator(
            requestIdr = { true },
            scheduler = scheduler,
            logger = NoOpLogger(),
        )

        coordinator.onPreviewStarted()
        coordinator.onPreviewStarted()

        assertEquals(1, scheduler.scheduleCalls)
        assertTrue(coordinator.snapshot().bootstrapActive)
    }

    @Test
    fun bootstrapTick_sendsIdr() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<String>()
        val coordinator = VideoIdrCoordinator(
            requestIdr = {
                sent += it
                true
            },
            scheduler = scheduler,
            bootstrapMaxAttempts = 3,
            logger = NoOpLogger(),
        )

        coordinator.onPreviewStarted()
        scheduler.tick()

        assertEquals(listOf("video_idr_bootstrap"), sent)
        assertEquals(1, coordinator.snapshot().bootstrapAttempts)
    }

    @Test
    fun decoderInitialized_stopsBootstrapBeforeNextTick() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<String>()
        val coordinator = VideoIdrCoordinator(
            requestIdr = {
                sent += it
                true
            },
            scheduler = scheduler,
            logger = NoOpLogger(),
        )

        coordinator.onPreviewStarted()
        coordinator.onDecoderInitialized()
        scheduler.tick()

        assertTrue(scheduler.canceled)
        assertFalse(coordinator.snapshot().bootstrapActive)
        assertTrue(sent.isEmpty())
        assertEquals("decoder_initialized", coordinator.snapshot().lastStopReason)
    }

    @Test
    fun spsOrVpsSeen_stopsBootstrapBeforeNextTick() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<String>()
        val coordinator = VideoIdrCoordinator(
            requestIdr = {
                sent += it
                true
            },
            scheduler = scheduler,
            logger = NoOpLogger(),
        )

        coordinator.onPreviewStarted()
        coordinator.onSpsOrVpsSeen()
        scheduler.tick()

        assertTrue(scheduler.canceled)
        assertFalse(coordinator.snapshot().bootstrapActive)
        assertTrue(sent.isEmpty())
        assertEquals("sps_or_vps_seen", coordinator.snapshot().lastStopReason)
    }

    @Test
    fun decoderRecoveryRequested_startsRecoveryLoop() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<String>()
        val coordinator = VideoIdrCoordinator(
            requestIdr = {
                sent += it
                true
            },
            scheduler = scheduler,
            recoveryMaxAttempts = 3,
            logger = NoOpLogger(),
        )

        coordinator.onDecoderRecoveryRequested("stall_timeout")
        scheduler.tick()

        assertTrue(coordinator.snapshot().recoveryActive)
        assertEquals(0L, scheduler.lastInitialDelayMs)
        assertEquals(listOf("video_idr_recovery"), sent)
        assertEquals(1, coordinator.snapshot().recoveryAttempts)
    }

    @Test
    fun frameLossDetected_startsRecoveryLoop() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<String>()
        val coordinator = VideoIdrCoordinator(
            requestIdr = {
                sent += it
                true
            },
            scheduler = scheduler,
            recoveryMaxAttempts = 3,
            logger = NoOpLogger(),
        )

        coordinator.onFrameLossDetected("h12_gap")
        scheduler.tick()

        assertTrue(coordinator.snapshot().recoveryActive)
        assertEquals(0L, scheduler.lastInitialDelayMs)
        assertEquals(listOf("video_idr_recovery"), sent)
        assertEquals(1, coordinator.snapshot().recoveryAttempts)
    }

    @Test
    fun repeatedFrameLossDoesNotDuplicateRecoveryLoop() {
        val scheduler = FakeScheduler()
        val coordinator = VideoIdrCoordinator(
            requestIdr = { true },
            scheduler = scheduler,
            logger = NoOpLogger(),
        )

        coordinator.onFrameLossDetected("h12_gap")
        coordinator.onFrameLossDetected("h12_gap")

        assertEquals(1, scheduler.scheduleCalls)
        assertTrue(coordinator.snapshot().recoveryActive)
    }

    @Test
    fun decoderInitialized_doesNotStopRecoveryLoop() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<String>()
        val coordinator = VideoIdrCoordinator(
            requestIdr = {
                sent += it
                true
            },
            scheduler = scheduler,
            recoveryMaxAttempts = 3,
            logger = NoOpLogger(),
        )

        coordinator.onDecoderRecoveryRequested("stall_timeout")
        coordinator.onDecoderInitialized()
        scheduler.tick()

        assertTrue(coordinator.snapshot().recoveryActive)
        assertTrue(coordinator.snapshot().decoderInitialized)
        assertEquals(listOf("video_idr_recovery"), sent)
    }

    @Test
    fun transportReconnected_sendsTwoImmediateIdrRequests() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<String>()
        val coordinator = VideoIdrCoordinator(
            requestIdr = {
                sent += it
                true
            },
            scheduler = scheduler,
            reconnectBurstCount = 2,
            logger = NoOpLogger(),
        )

        coordinator.onTransportReconnected()

        assertEquals(listOf("video_idr_reconnect_burst", "video_idr_reconnect_burst"), sent)
        assertEquals(0, scheduler.scheduleCalls)
        assertFalse(coordinator.snapshot().bootstrapActive)
        assertFalse(coordinator.snapshot().recoveryActive)
    }

    @Test
    fun spsOrVpsSeen_doesNotStopRecoveryLoop() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<String>()
        val coordinator = VideoIdrCoordinator(
            requestIdr = {
                sent += it
                true
            },
            scheduler = scheduler,
            logger = NoOpLogger(),
        )

        // Post-loss recovery: an SPS sighting (possibly a corrupted-NAL
        // phantom) must NOT stop the loop — only a verified IDR may.
        coordinator.onFrameLossDetected("h12_gap")
        coordinator.onSpsOrVpsSeen()
        scheduler.tick()

        assertFalse(scheduler.canceled)
        assertTrue(coordinator.snapshot().recoveryActive)
        assertEquals(1, sent.size)

        // A verified IDR stops it.
        coordinator.onIdrSeen()
        assertTrue(scheduler.canceled)
        assertFalse(coordinator.snapshot().recoveryActive)
        assertEquals("verified_idr_seen", coordinator.snapshot().lastStopReason)
    }

    @Test
    fun stop_stopsBootstrapAndShutsDownScheduler() {
        val scheduler = FakeScheduler()
        val coordinator = VideoIdrCoordinator(
            requestIdr = { true },
            scheduler = scheduler,
            logger = NoOpLogger(),
        )

        coordinator.onPreviewStarted()
        coordinator.stop()

        assertTrue(scheduler.canceled)
        assertEquals(1, scheduler.shutdownCalls)
        assertTrue(coordinator.snapshot().stopped)
        assertFalse(coordinator.snapshot().bootstrapActive)
        assertFalse(coordinator.snapshot().recoveryActive)
    }

    @Test
    fun maxAttempts_stopsLoop() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<String>()
        val coordinator = VideoIdrCoordinator(
            requestIdr = {
                sent += it
                true
            },
            scheduler = scheduler,
            bootstrapMaxAttempts = 2,
            logger = NoOpLogger(),
        )

        coordinator.onPreviewStarted()
        scheduler.tick()
        scheduler.tick()
        scheduler.tick()

        assertEquals(2, sent.size)
        assertTrue(scheduler.canceled)
        assertEquals("max_attempts", coordinator.snapshot().lastStopReason)
        assertFalse(coordinator.snapshot().bootstrapActive)
    }

    @Test
    fun recoveryMaxAttempts_stopsLoop() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<String>()
        val coordinator = VideoIdrCoordinator(
            requestIdr = {
                sent += it
                true
            },
            scheduler = scheduler,
            recoveryMaxAttempts = 2,
            logger = NoOpLogger(),
        )

        coordinator.onVideoInputSeen(1000L)
        coordinator.onDecoderRecoveryRequested("stall_timeout")
        scheduler.tick()
        scheduler.tick()
        scheduler.tick()

        assertEquals(2, sent.size)
        assertTrue(scheduler.canceled)
        assertEquals("max_attempts", coordinator.snapshot().lastStopReason)
        assertFalse(coordinator.snapshot().recoveryActive)
    }

    @Test
    fun recoveryStopsWhenVideoInputGoesIdle() {
        val scheduler = FakeScheduler()
        var now = 1_000L
        val sent = mutableListOf<String>()
        val coordinator = VideoIdrCoordinator(
            requestIdr = {
                sent += it
                true
            },
            scheduler = scheduler,
            recoveryIdleTimeoutMs = 1_000L,
            logger = NoOpLogger(),
            nowMs = { now },
        )

        coordinator.onDecoderRecoveryRequested("stall_timeout")
        scheduler.tick()
        now += 1_500L
        scheduler.tick()

        assertEquals(listOf("video_idr_recovery"), sent)
        assertTrue(scheduler.canceled)
        assertEquals("video_input_idle", coordinator.snapshot().lastStopReason)
        assertFalse(coordinator.snapshot().recoveryActive)
    }

    @Test
    fun recentVideoInputKeepsUnlimitedRecoveryAlive() {
        val scheduler = FakeScheduler()
        var now = 1_000L
        val sent = mutableListOf<String>()
        val coordinator = VideoIdrCoordinator(
            requestIdr = {
                sent += it
                true
            },
            scheduler = scheduler,
            recoveryMaxAttempts = 0,
            recoveryIdleTimeoutMs = 1_000L,
            logger = NoOpLogger(),
            nowMs = { now },
        )

        coordinator.onDecoderRecoveryRequested("stall_timeout")
        scheduler.tick()
        now += 900L
        coordinator.onVideoInputSeen(now)
        scheduler.tick()
        now += 900L
        coordinator.onVideoInputSeen(now)
        scheduler.tick()

        assertEquals(3, sent.size)
        assertTrue(coordinator.snapshot().recoveryActive)
        assertFalse(scheduler.canceled)
    }

    @Test
    fun stop_preventsFurtherSends() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<String>()
        val coordinator = VideoIdrCoordinator(
            requestIdr = {
                sent += it
                true
            },
            scheduler = scheduler,
            logger = NoOpLogger(),
        )

        coordinator.onPreviewStarted()
        coordinator.stop()
        scheduler.tick()

        assertTrue(sent.isEmpty())
    }
}
