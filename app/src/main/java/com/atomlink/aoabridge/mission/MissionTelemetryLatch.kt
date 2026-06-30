package com.atomlink.aoabridge.mission

import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.atomlink.aoabridge.telemetry.WaypointDataAckLite
import com.atomlink.aoabridge.telemetry.WaypointHeadAckLite
import com.atomlink.aoabridge.telemetry.WaypointProgressLite
import com.atomlink.aoabridge.telemetry.WaypointTaskAckLite
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class MissionTelemetryLatch {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    private var latestHeadAck: WaypointHeadAckLite? = null
    private var latestDataAck: WaypointDataAckLite? = null
    private var latestTaskAck: WaypointTaskAckLite? = null
    private var latestProgress: WaypointProgressLite? = null

    private var headAckVersion = 0L
    private var dataAckVersion = 0L
    private var taskAckVersion = 0L
    private var progressVersion = 0L

    fun reset() {
        lock.withLock {
            latestHeadAck = null
            latestDataAck = null
            latestTaskAck = null
            latestProgress = null
            headAckVersion = 0L
            dataAckVersion = 0L
            taskAckVersion = 0L
            progressVersion = 0L
            changed.signalAll()
        }
    }

    fun onSnapshot(snapshot: TelemetrySnapshotLite) {
        lock.withLock {
            var didChange = false

            snapshot.waypointHeadAck?.let { ack ->
                if (ack !== latestHeadAck) {
                    latestHeadAck = ack
                    headAckVersion += 1
                    didChange = true
                }
            }
            snapshot.waypointDataAck?.let { ack ->
                if (ack !== latestDataAck) {
                    latestDataAck = ack
                    dataAckVersion += 1
                    didChange = true
                }
            }
            snapshot.waypointTaskAck?.let { ack ->
                if (ack !== latestTaskAck) {
                    latestTaskAck = ack
                    taskAckVersion += 1
                    didChange = true
                }
            }
            snapshot.waypointProgress?.let { progress ->
                if (progress !== latestProgress) {
                    latestProgress = progress
                    progressVersion += 1
                    didChange = true
                }
            }

            if (didChange) {
                changed.signalAll()
            }
        }
    }

    fun headAckVersion(): Long = lock.withLock { headAckVersion }

    fun dataAckVersion(): Long = lock.withLock { dataAckVersion }

    fun taskAckVersion(): Long = lock.withLock { taskAckVersion }

    fun progressVersion(): Long = lock.withLock { progressVersion }

    fun waitForHeadAck(afterVersion: Long, timeoutMs: Long): WaypointHeadAckLite? =
        waitForVersion(afterVersion, timeoutMs, { headAckVersion }, { latestHeadAck })

    fun waitForDataAck(afterVersion: Long, timeoutMs: Long): WaypointDataAckLite? =
        waitForVersion(afterVersion, timeoutMs, { dataAckVersion }, { latestDataAck })

    fun waitForTaskAck(afterVersion: Long, timeoutMs: Long): WaypointTaskAckLite? =
        waitForVersion(afterVersion, timeoutMs, { taskAckVersion }, { latestTaskAck })

    fun waitForProgress(afterVersion: Long, timeoutMs: Long): WaypointProgressLite? =
        waitForVersion(afterVersion, timeoutMs, { progressVersion }, { latestProgress })

    private fun <T> waitForVersion(
        afterVersion: Long,
        timeoutMs: Long,
        versionProvider: () -> Long,
        valueProvider: () -> T?,
    ): T? {
        lock.withLock {
            var remainingNs = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (versionProvider() <= afterVersion) {
                if (remainingNs <= 0L) {
                    return null
                }
                remainingNs = changed.awaitNanos(remainingNs)
            }
            return valueProvider()
        }
    }
}
