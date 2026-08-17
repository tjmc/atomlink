package com.atomlink.aoabridge.mission

import com.atomlink.aoabridge.telemetry.CameraModeStatusLite
import com.atomlink.aoabridge.telemetry.FlightStateLite
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.atomlink.aoabridge.telemetry.WaypointDataAckLite
import com.atomlink.aoabridge.telemetry.WaypointHeadAckLite
import com.atomlink.aoabridge.telemetry.WaypointProgressLite
import com.atomlink.aoabridge.telemetry.WaypointTaskAckLite
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class MissionTelemetryLatch {
    data class MissionStartBaseline(
        val taskAckVersion: Long,
        val progressVersion: Long,
        val flightStateVersion: Long,
        val routeId: Long,
    )

    data class MissionStartConfirmation(
        val source: Source,
        val taskAck: WaypointTaskAckLite? = null,
        val progress: WaypointProgressLite? = null,
        val flightState: FlightStateLite? = null,
    ) {
        enum class Source {
            TASK_ACK,
            TASK_ACK_REJECTED,
            PROGRESS,
            FLIGHT_STATE,
        }
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    private var latestHeadAck: WaypointHeadAckLite? = null
    private var latestDataAck: WaypointDataAckLite? = null
    private var latestTaskAck: WaypointTaskAckLite? = null
    private var latestProgress: WaypointProgressLite? = null
    private var latestFlightState: FlightStateLite? = null
    private var latestCameraModeStatus: CameraModeStatusLite? = null

    private var headAckVersion = 0L
    private var dataAckVersion = 0L
    private var taskAckVersion = 0L
    private var progressVersion = 0L
    private var flightStateVersion = 0L
    private var cameraModeVersion = 0L

    fun reset() {
        lock.withLock {
            latestHeadAck = null
            latestDataAck = null
            latestTaskAck = null
            latestProgress = null
            latestFlightState = null
            latestCameraModeStatus = null
            headAckVersion = 0L
            dataAckVersion = 0L
            taskAckVersion = 0L
            progressVersion = 0L
            flightStateVersion = 0L
            cameraModeVersion = 0L
            changed.signalAll()
        }
    }

    fun onSnapshot(snapshot: TelemetrySnapshotLite) {
        lock.withLock {
            var didChange = false

            snapshot.flightState?.let { state ->
                if (state !== latestFlightState) {
                    latestFlightState = state
                    flightStateVersion += 1
                    didChange = true
                }
            }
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
            snapshot.cameraModeStatus?.let { status ->
                if (status !== latestCameraModeStatus) {
                    latestCameraModeStatus = status
                    cameraModeVersion += 1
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

    fun flightStateVersion(): Long = lock.withLock { flightStateVersion }

    fun cameraModeVersion(): Long = lock.withLock { cameraModeVersion }

    fun latestCameraModeStatus(): CameraModeStatusLite? = lock.withLock { latestCameraModeStatus }

    fun latestProgress(): WaypointProgressLite? = lock.withLock { latestProgress }

    fun missionStartBaseline(): MissionStartBaseline = lock.withLock {
        MissionStartBaseline(
            taskAckVersion = taskAckVersion,
            progressVersion = progressVersion,
            flightStateVersion = flightStateVersion,
            routeId = latestProgress?.routeId ?: 0L,
        )
    }

    fun waitForHeadAck(afterVersion: Long, timeoutMs: Long): WaypointHeadAckLite? =
        waitForVersion(afterVersion, timeoutMs, { headAckVersion }, { latestHeadAck })

    fun waitForDataAck(afterVersion: Long, timeoutMs: Long): WaypointDataAckLite? =
        waitForVersion(afterVersion, timeoutMs, { dataAckVersion }, { latestDataAck })

    fun waitForTaskAck(afterVersion: Long, timeoutMs: Long): WaypointTaskAckLite? =
        waitForVersion(afterVersion, timeoutMs, { taskAckVersion }, { latestTaskAck })

    fun waitForProgress(afterVersion: Long, timeoutMs: Long): WaypointProgressLite? =
        waitForVersion(afterVersion, timeoutMs, { progressVersion }, { latestProgress })

    fun waitForFlightState(afterVersion: Long, timeoutMs: Long): FlightStateLite? =
        waitForVersion(afterVersion, timeoutMs, { flightStateVersion }, { latestFlightState })

    /**
     * Wait for a fresh camera-mode heartbeat (version strictly greater than
     * [afterVersion]) that satisfies [predicate]. A version bump alone is not
     * sufficient — the predicate must also accept the fresh status so that a
     * stale-content heartbeat with a new instance does not falsely confirm.
     * Returns the matching status, or null on timeout.
     */
    fun waitForCameraModeAfter(
        afterVersion: Long,
        timeoutMs: Long,
        predicate: (CameraModeStatusLite) -> Boolean,
    ): CameraModeStatusLite? {
        lock.withLock {
            var remainingNs = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (true) {
                val status = latestCameraModeStatus
                if (status != null && cameraModeVersion > afterVersion && predicate(status)) {
                    return status
                }
                if (remainingNs <= 0L) {
                    return null
                }
                remainingNs = changed.awaitNanos(remainingNs)
            }
        }
    }

    fun waitForMissionStartConfirmation(
        taskId: Long,
        baseline: MissionStartBaseline,
        timeoutMs: Long,
    ): MissionStartConfirmation? {
        lock.withLock {
            var remainingNs = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (true) {
                latestTaskAck?.let { ack ->
                    if (
                        taskAckVersion > baseline.taskAckVersion &&
                        ack.isStart &&
                        (taskId == 0L || ack.taskId == taskId)
                    ) {
                        return if (ack.ackStatus == 0) {
                            MissionStartConfirmation(
                                source = MissionStartConfirmation.Source.TASK_ACK,
                                taskAck = ack,
                            )
                        } else {
                            MissionStartConfirmation(
                                source = MissionStartConfirmation.Source.TASK_ACK_REJECTED,
                                taskAck = ack,
                            )
                        }
                    }
                }

                latestProgress?.let { progress ->
                    if (
                        progressVersion > baseline.progressVersion &&
                        progress.routeId != 0L &&
                        progress.routeId != baseline.routeId
                    ) {
                        return MissionStartConfirmation(
                            source = MissionStartConfirmation.Source.PROGRESS,
                            progress = progress,
                        )
                    }
                }

                latestFlightState?.let { state ->
                    if (flightStateVersion > baseline.flightStateVersion && state.waypointMode) {
                        return MissionStartConfirmation(
                            source = MissionStartConfirmation.Source.FLIGHT_STATE,
                            flightState = state,
                        )
                    }
                }

                if (remainingNs <= 0L) {
                    return null
                }
                remainingNs = changed.awaitNanos(remainingNs)
            }
        }
    }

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
