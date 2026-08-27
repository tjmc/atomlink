package com.atomlink.aoabridge.video

import java.util.ArrayDeque

/**
 * Bounded async sender for encoded access units.
 *
 * RTSP delivery must not run on the USB/H12 reader thread. This helper moves
 * packetization/send work onto a dedicated worker thread and applies a small
 * bounded queue with low-latency drop policy when the sender falls behind.
 */
internal class AsyncAccessUnitSender(
    private val queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val sendAccessUnit: (EncodedAccessUnit) -> Unit,
    private val closeSendTarget: () -> Unit = {},
    private val onDrop: (AccessUnitQueueDropEvent) -> Unit = {},
    private val nowNs: () -> Long = { System.nanoTime() },
    threadName: String = "RtspAuSender",
    /**
     * Minimum wall-clock gap between consecutive AU sends. Without pacing,
     * USB input clumps (160-190 ms spikes observed) drain as one network
     * burst; QGC's rtpjitterbuffer (latency=200, drop-on-latency=TRUE) then
     * overflows and drops packets mid-AU, rendering as block artifacts under
     * motion. 30 ms for a ~33 ms frame period paces bursts to <=1 AU in
     * flight extra while still letting a backlog drain at ~1.1x real time.
     * 0 disables pacing.
     */
    private val minSendGapNs: Long = DEFAULT_MIN_SEND_GAP_NS,
) {

    companion object {
        // Keep per-client media latency low under TCP-interleaved backpressure.
        // At the default 30ms AU pacing, capacity=8 allowed ~240-260ms stale
        // queue delay in field logs, which QGC's GStreamer sink then rendered
        // as late/bursty video. Cap at 3 so a slow client drops old P-frames
        // instead of accumulating more than ~90ms of sender-side backlog.
        private const val DEFAULT_QUEUE_CAPACITY = 3
        const val DEFAULT_MIN_SEND_GAP_NS = 30_000_000L
    }

    init {
        require(queueCapacity > 0) { "queueCapacity must be > 0" }
    }

    private val lock = Object()
    private val queue = ArrayDeque<QueuedAccessUnit>()
    @Volatile private var closed = false

    @Volatile private var maxQueueDepth = 0
    @Volatile private var acceptedAccessUnits = 0L
    @Volatile private var processedAccessUnits = 0L
    @Volatile private var droppedQueuedAccessUnits = 0L
    @Volatile private var droppedQueuedKeyframes = 0L
    @Volatile private var droppedIncomingAccessUnits = 0L
    @Volatile private var queueDelaySamples = 0L
    @Volatile private var queueDelayTotalNs = 0L
    @Volatile private var queueDelayMaxNs = 0L
    @Volatile private var sendDurationSamples = 0L
    @Volatile private var sendDurationTotalNs = 0L
    @Volatile private var sendDurationMaxNs = 0L

    private val workerThread = Thread({ runLoop() }, threadName).apply {
        isDaemon = true
        priority = Thread.NORM_PRIORITY + 1
        start()
    }

    fun offer(accessUnit: EncodedAccessUnit): Boolean {
        var dropEvent: AccessUnitQueueDropEvent? = null
        var accepted = true
        synchronized(lock) {
            if (closed) return false

            if (queue.size >= queueCapacity) {
                val event = makeRoomLocked(accessUnit)
                dropEvent = event
                droppedQueuedAccessUnits += event.droppedQueued.toLong()
                droppedQueuedKeyframes += event.droppedQueuedKeyframes.toLong()
                if (event.droppedIncoming) {
                    droppedIncomingAccessUnits++
                    accepted = false
                }
            }

            if (accepted) {
                queue.addLast(QueuedAccessUnit(accessUnit, nowNs()))
                acceptedAccessUnits++
                val depth = queue.size
                if (depth > maxQueueDepth) {
                    maxQueueDepth = depth
                }
                val event = dropEvent
                if (event != null) {
                    dropEvent = event.copy(queueSizeAfter = depth)
                }
                lock.notifyAll()
            }
        }

        dropEvent?.let { notifyDrop(it) }
        return accepted
    }

    /**
     * Configured minimum wall-clock gap between AU sends, in nanoseconds.
     * Exposed for tests that verify transport-conditional pacing (UDP=0,
     * TCP interleaved=default). 0 means pacing disabled.
     */
    internal fun getMinSendGapNsForTest(): Long = minSendGapNs

    fun stats(): Stats {
        val currentQueueDepth = synchronized(lock) { queue.size }
        return Stats(
            currentQueueDepth = currentQueueDepth,
            maxQueueDepth = maxQueueDepth,
            acceptedAccessUnits = acceptedAccessUnits,
            processedAccessUnits = processedAccessUnits,
            droppedQueuedAccessUnits = droppedQueuedAccessUnits,
            droppedQueuedKeyframes = droppedQueuedKeyframes,
            droppedIncomingAccessUnits = droppedIncomingAccessUnits,
            queueDelayAvgMs = nanosAvgToMs(queueDelayTotalNs, queueDelaySamples),
            queueDelayMaxMs = nanosToMsOrNull(queueDelayMaxNs),
            sendDurationAvgMs = nanosAvgToMs(sendDurationTotalNs, sendDurationSamples),
            sendDurationMaxMs = nanosToMsOrNull(sendDurationMaxNs),
        )
    }

    fun close(closeTransport: Boolean = true) {
        if (closed) return
        closed = true
        synchronized(lock) {
            queue.clear()
            lock.notifyAll()
        }
        // Detach mode (closeTransport=false) stops the worker and drains the
        // queue but leaves the transport open. Used when a same-connection
        // re-SETUP replaces a client that shares the TCP control socket with
        // its replacement; closing the transport there would kill the new
        // client's interleaved RTP path.
        if (closeTransport) {
            closeSendTarget()
        }
        workerThread.interrupt()
        if (Thread.currentThread() !== workerThread) {
            try {
                workerThread.join(250)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun runLoop() {
        var nextAllowedSendNs = 0L
        while (true) {
            val queuedAccessUnit = synchronized(lock) {
                while (!closed && queue.isEmpty()) {
                    try {
                        lock.wait()
                    } catch (_: InterruptedException) {
                        if (closed) {
                            return
                        }
                    }
                }
                if (closed) {
                    return
                }
                queue.removeFirst()
            }

            // Pace bursts: when a USB input clump fills the queue, drain it
            // at ~1 AU per frame period instead of blasting the socket, so
            // the client jitter buffer never sees more media than its
            // latency window. Skipped entirely for the first AU and when
            // pacing is disabled.
            if (minSendGapNs > 0L && nextAllowedSendNs != 0L) {
                val now = nowNs()
                val waitNs = nextAllowedSendNs - now
                if (waitNs > 0L) {
                    try {
                        Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                    } catch (_: InterruptedException) {
                        if (closed) {
                            return
                        }
                    }
                }
            }

            val queueDelayNs = (nowNs() - queuedAccessUnit.enqueuedAtNs).coerceAtLeast(0L)
            recordQueueDelay(queueDelayNs)

            val sendStartNs = nowNs()
            try {
                sendAccessUnit(queuedAccessUnit.accessUnit)
            } catch (_: Throwable) {
                // Keep the sender thread alive; socket/packetizer diagnostics
                // happen downstream in the RTSP/RTP layer.
            } finally {
                val sendDurationNs = (nowNs() - sendStartNs).coerceAtLeast(0L)
                recordSendDuration(sendDurationNs)
                processedAccessUnits++
                nextAllowedSendNs = if (minSendGapNs > 0L) {
                    sendStartNs + minSendGapNs
                } else {
                    0L
                }
            }
        }
    }

    private fun recordQueueDelay(delayNs: Long) {
        queueDelaySamples++
        queueDelayTotalNs += delayNs
        if (delayNs > queueDelayMaxNs) {
            queueDelayMaxNs = delayNs
        }
    }

    private fun recordSendDuration(durationNs: Long) {
        sendDurationSamples++
        sendDurationTotalNs += durationNs
        if (durationNs > sendDurationMaxNs) {
            sendDurationMaxNs = durationNs
        }
    }

    private fun makeRoomLocked(incoming: EncodedAccessUnit): AccessUnitQueueDropEvent {
        var droppedQueued = 0
        var droppedQueuedKeyframes = 0

        if (incoming.isKeyFrame) {
            droppedQueued += removeAllMatchingLocked { !it.accessUnit.isKeyFrame }
            while (queue.size >= queueCapacity) {
                val removed = queue.removeFirst()
                droppedQueued++
                if (removed.accessUnit.isKeyFrame) {
                    droppedQueuedKeyframes++
                }
            }
        } else {
            val removed = removeFirstMatchingLocked { !it.accessUnit.isKeyFrame }
            if (removed == null) {
                return AccessUnitQueueDropEvent(
                    droppedQueued = 0,
                    droppedQueuedKeyframes = 0,
                    droppedIncoming = true,
                    incomingKeyFrame = false,
                    queueSizeAfter = queue.size,
                )
            }
            droppedQueued++
            if (removed.accessUnit.isKeyFrame) {
                droppedQueuedKeyframes++
            }
        }

        return AccessUnitQueueDropEvent(
            droppedQueued = droppedQueued,
            droppedQueuedKeyframes = droppedQueuedKeyframes,
            droppedIncoming = false,
            incomingKeyFrame = incoming.isKeyFrame,
            queueSizeAfter = queue.size,
        )
    }

    private fun removeAllMatchingLocked(predicate: (QueuedAccessUnit) -> Boolean): Int {
        var removed = 0
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            if (predicate(iterator.next())) {
                iterator.remove()
                removed++
            }
        }
        return removed
    }

    private fun removeFirstMatchingLocked(predicate: (QueuedAccessUnit) -> Boolean): QueuedAccessUnit? {
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            val next = iterator.next()
            if (predicate(next)) {
                iterator.remove()
                return next
            }
        }
        return null
    }

    private fun notifyDrop(event: AccessUnitQueueDropEvent) {
        try {
            onDrop(event)
        } catch (_: Throwable) {
            // Keep media delivery independent from diagnostics.
        }
    }

    private fun nanosAvgToMs(totalNs: Long, samples: Long): Double? {
        if (samples <= 0L) return null
        return (totalNs / samples) / 1_000_000.0
    }

    private fun nanosToMsOrNull(valueNs: Long): Double? {
        if (valueNs <= 0L) return null
        return valueNs / 1_000_000.0
    }

    private data class QueuedAccessUnit(
        val accessUnit: EncodedAccessUnit,
        val enqueuedAtNs: Long,
    )

    data class Stats(
        val currentQueueDepth: Int,
        val maxQueueDepth: Int,
        val acceptedAccessUnits: Long,
        val processedAccessUnits: Long,
        val droppedQueuedAccessUnits: Long,
        val droppedQueuedKeyframes: Long,
        val droppedIncomingAccessUnits: Long,
        val queueDelayAvgMs: Double?,
        val queueDelayMaxMs: Double?,
        val sendDurationAvgMs: Double?,
        val sendDurationMaxMs: Double?,
    )
}

internal data class AccessUnitQueueDropEvent(
    val droppedQueued: Int,
    val droppedQueuedKeyframes: Int,
    val droppedIncoming: Boolean,
    val incomingKeyFrame: Boolean,
    val queueSizeAfter: Int,
)
