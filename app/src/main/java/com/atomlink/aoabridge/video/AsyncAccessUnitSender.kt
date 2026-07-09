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
) {

    companion object {
        private const val DEFAULT_QUEUE_CAPACITY = 8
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

    fun close() {
        if (closed) return
        closed = true
        synchronized(lock) {
            queue.clear()
            lock.notifyAll()
        }
        closeSendTarget()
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
