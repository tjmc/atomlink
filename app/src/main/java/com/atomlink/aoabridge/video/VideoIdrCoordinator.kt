package com.atomlink.aoabridge.video

import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal fun interface CancelHandle {
    fun cancel()
}

internal interface RetryScheduler {
    fun scheduleAtFixedRate(
        initialDelayMs: Long,
        periodMs: Long,
        task: () -> Unit,
    ): CancelHandle

    fun shutdown()
}

internal class ExecutorRetryScheduler(
    threadName: String,
) : RetryScheduler {
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, threadName).apply { isDaemon = true }
        }

    override fun scheduleAtFixedRate(
        initialDelayMs: Long,
        periodMs: Long,
        task: () -> Unit,
    ): CancelHandle {
        val future: ScheduledFuture<*> = executor.scheduleAtFixedRate(
            { task() },
            initialDelayMs,
            periodMs,
            TimeUnit.MILLISECONDS,
        )
        return CancelHandle { future.cancel(false) }
    }

    override fun shutdown() {
        executor.shutdownNow()
    }
}

internal interface VideoIdrLogger {
    fun info(message: String)
    fun debug(message: String)
    fun warn(message: String)
}

private class AndroidVideoIdrLogger(
    private val tag: String,
) : VideoIdrLogger {
    override fun info(message: String) {
        Log.i(tag, message)
    }

    override fun debug(message: String) {
        Log.d(tag, message)
    }

    override fun warn(message: String) {
        Log.w(tag, message)
    }
}

/**
 * Coordinates source-IDR retry policy for the Android bridge video pipeline.
 *
 * Patch 5 status: bootstrap retry stops on real parameter-set arrival and
 * decoder initialization, decoder watchdog recovery and H12/source frame loss
 * can trigger a separate recovery IDR retry loop, and USB transport reconnects
 * can trigger an immediate 2-shot IDR burst as an Atom 2 approximation of the
 * stock app's link-switch burst semantics.
 *
 * Startup bootstrap already gets one immediate IDR request from
 * [PreviewBootstrapper.bootstrap], so the bootstrap retry loop itself can wait
 * for its first 1 Hz tick. Recovery is different: once a running stream is
 * judged unhealthy, the first recovery IDR request should go out immediately,
 * then continue at 1 Hz until fresh SPS/VPS arrives, preview stops, or input
 * activity has been idle long enough that the transport no longer looks alive.
 *
 * Atom 2 has no 4G/cellular video path, so this coordinator should track only
 * USB/AoA + RC-link behavior for this hardware.
 */
internal class VideoIdrCoordinator(
    private val requestIdr: (source: String) -> Boolean,
    private val scheduler: RetryScheduler = ExecutorRetryScheduler("video-idr"),
    private val bootstrapIntervalMs: Long = 1000L,
    private val bootstrapMaxAttempts: Int = 15,
    private val recoveryIntervalMs: Long = 1000L,
    private val recoveryMaxAttempts: Int = 0,
    private val recoveryIdleTimeoutMs: Long = 5000L,
    private val reconnectBurstCount: Int = 2,
    private val logger: VideoIdrLogger = AndroidVideoIdrLogger(TAG),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {

    data class State(
        val bootstrapActive: Boolean,
        val bootstrapAttempts: Int,
        val recoveryActive: Boolean,
        val recoveryAttempts: Int,
        val decoderInitialized: Boolean,
        val spsOrVpsSeen: Boolean,
        val stopped: Boolean,
        val lastStopReason: String?,
        val lastVideoInputAtMs: Long,
        val recoveryStartedAtMs: Long,
    )

    @Volatile private var stopped = false
    @Volatile private var decoderInitialized = false
    @Volatile private var spsOrVpsSeen = false

    private var bootstrapHandle: CancelHandle? = null
    private var bootstrapAttempts = 0
    private var recoveryHandle: CancelHandle? = null
    private var recoveryAttempts = 0
    private var lastStopReason: String? = null
    @Volatile private var lastVideoInputAtMs = 0L
    @Volatile private var recoveryStartedAtMs = 0L

    @Synchronized
    fun onPreviewStarted() {
        if (stopped) return
        if (bootstrapHandle != null) return
        if (decoderInitialized || spsOrVpsSeen) return

        stopRecoveryLoop("preview_started")
        bootstrapAttempts = 0
        lastStopReason = null
        bootstrapHandle = scheduler.scheduleAtFixedRate(
            initialDelayMs = bootstrapIntervalMs,
            periodMs = bootstrapIntervalMs,
        ) {
            runBootstrapTick()
        }
        logger.info("Bootstrap IDR loop started")
    }

    @Synchronized
    fun onDecoderInitialized() {
        decoderInitialized = true
        stopBootstrapLoop("decoder_initialized")
    }

    @Synchronized
    fun onVideoInputSeen(now: Long = nowMs()) {
        lastVideoInputAtMs = now
    }

    @Synchronized
    fun onDecoderRecoveryRequested(reason: String) {
        startRecoveryLoop("decoder_recovery:$reason")
    }

    @Synchronized
    fun onFrameLossDetected(reason: String) {
        startRecoveryLoop("frame_loss:$reason")
    }

    @Synchronized
    fun onSpsOrVpsSeen() {
        spsOrVpsSeen = true
        stopBootstrapLoop("sps_or_vps_seen")
        // NOTE: intentionally does NOT stop the recovery loop. An SPS sighting
        // is not evidence that an IDR followed — after source loss a corrupted
        // NAL header (type 1 → 7) can fake an SPS, and the drone's stream has
        // no periodic IDRs, so recovery must continue until a VERIFIED IDR
        // (keyframe AU with SPS+PPS) actually arrives (see [onIdrSeen]).
    }

    /**
     * A verified IDR access unit was emitted by the passthrough controller
     * (keyframe AU carrying SPS+PPS — the drone's real keyframe layout). This
     * is the only trustworthy signal that the reference chain is intact
     * again, so it is what stops the post-loss recovery loop.
     */
    @Synchronized
    fun onIdrSeen() {
        stopRecoveryLoop("verified_idr_seen")
    }

    @Synchronized
    fun onTransportReconnected() {
        if (stopped) return
        repeat(reconnectBurstCount) { index ->
            val burstIndex = index + 1
            val sent = try {
                requestIdr("video_idr_reconnect_burst")
            } catch (t: Throwable) {
                logger.warn("Reconnect IDR burst request threw on burstIndex=$burstIndex: ${t.message}")
                false
            }
            logger.info("Reconnect IDR burst sent=$sent burstIndex=$burstIndex/$reconnectBurstCount")
        }
    }

    @Synchronized
    fun stop() {
        stopped = true
        stopBootstrapLoop("controller_stopped")
        stopRecoveryLoop("controller_stopped")
        scheduler.shutdown()
    }

    @Synchronized
    fun snapshot(): State {
        return State(
            bootstrapActive = bootstrapHandle != null,
            bootstrapAttempts = bootstrapAttempts,
            recoveryActive = recoveryHandle != null,
            recoveryAttempts = recoveryAttempts,
            decoderInitialized = decoderInitialized,
            spsOrVpsSeen = spsOrVpsSeen,
            stopped = stopped,
            lastStopReason = lastStopReason,
            lastVideoInputAtMs = lastVideoInputAtMs,
            recoveryStartedAtMs = recoveryStartedAtMs,
        )
    }

    @Synchronized
    internal fun runBootstrapTick() {
        if (stopped) {
            stopBootstrapLoop("stopped")
            return
        }
        if (decoderInitialized) {
            stopBootstrapLoop("decoder_initialized")
            return
        }
        if (spsOrVpsSeen) {
            stopBootstrapLoop("sps_or_vps_seen")
            return
        }
        if (bootstrapAttempts >= bootstrapMaxAttempts) {
            stopBootstrapLoop("max_attempts")
            return
        }

        bootstrapAttempts++
        val sent = try {
            requestIdr("video_idr_bootstrap")
        } catch (t: Throwable) {
            logger.warn("Bootstrap IDR request threw on attempt=$bootstrapAttempts: ${t.message}")
            false
        }
        logger.debug("Bootstrap IDR tick attempt=$bootstrapAttempts sent=$sent")
    }

    @Synchronized
    internal fun runRecoveryTick() {
        if (stopped) {
            stopRecoveryLoop("stopped")
            return
        }
        // Do NOT stop on spsOrVpsSeen here: SPS sightings (especially
        // corrupted-NAL phantoms right after loss) are not evidence an IDR
        // arrived. Keep requesting until onIdrSeen() confirms a verified IDR.
        if (!isRecoveryInputAlive(nowMs())) {
            stopRecoveryLoop("video_input_idle")
            return
        }
        if (recoveryMaxAttempts > 0 && recoveryAttempts >= recoveryMaxAttempts) {
            stopRecoveryLoop("max_attempts")
            return
        }

        recoveryAttempts++
        val sent = try {
            requestIdr("video_idr_recovery")
        } catch (t: Throwable) {
            logger.warn("Recovery IDR request threw on attempt=$recoveryAttempts: ${t.message}")
            false
        }
        logger.debug("Recovery IDR tick attempt=$recoveryAttempts sent=$sent")
    }

    @Synchronized
    private fun startRecoveryLoop(reason: String) {
        if (stopped) return
        spsOrVpsSeen = false
        stopBootstrapLoop(reason)
        if (recoveryHandle != null) return

        recoveryAttempts = 0
        recoveryStartedAtMs = nowMs()
        lastStopReason = null
        recoveryHandle = scheduler.scheduleAtFixedRate(
            initialDelayMs = 0L,
            periodMs = recoveryIntervalMs,
        ) {
            runRecoveryTick()
        }
        logger.info("Recovery IDR loop started: reason=$reason")
    }

    @Synchronized
    private fun stopBootstrapLoop(reason: String) {
        val handle = bootstrapHandle ?: return
        handle.cancel()
        bootstrapHandle = null
        lastStopReason = reason
        logger.info("Bootstrap IDR loop stopped: reason=$reason attempts=$bootstrapAttempts")
    }

    @Synchronized
    private fun stopRecoveryLoop(reason: String) {
        val handle = recoveryHandle ?: return
        handle.cancel()
        recoveryHandle = null
        lastStopReason = reason
        logger.info("Recovery IDR loop stopped: reason=$reason attempts=$recoveryAttempts")
    }

    private fun isRecoveryInputAlive(now: Long): Boolean {
        val referenceMs = maxOf(lastVideoInputAtMs, recoveryStartedAtMs)
        if (referenceMs <= 0L) return true
        return (now - referenceMs) <= recoveryIdleTimeoutMs
    }

    companion object {
        private const val TAG = "VideoIdrCoordinator"
    }
}
