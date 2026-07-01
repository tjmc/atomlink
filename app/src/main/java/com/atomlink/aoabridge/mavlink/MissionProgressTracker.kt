package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.atomlink.aoabridge.telemetry.WaypointProgressLite
import com.divpundir.mavlink.definitions.common.MissionState

class MissionProgressTracker {
    companion object {
        const val COMPLETION_TIMEOUT_MS = 10_000L
    }

    enum class CompletionSource {
        STOP_ACK,
        WAYPOINT_MODE_EXIT,
        TIMEOUT,
    }

    data class Event(
        val progress: WaypointProgressLite,
        val missionState: MissionState,
        val itemReachedSeq: Int?,
        val completionSource: CompletionSource? = null,
    )

    private enum class Phase {
        IDLE,
        ACTIVE,
        COMPLETION_PENDING,
        COMPLETE,
    }

    private var phase: Phase = Phase.IDLE
    private var lastProgress: WaypointProgressLite? = null
    private var pendingCompletionAtMs: Long = 0L

    fun reset() {
        phase = Phase.IDLE
        lastProgress = null
        pendingCompletionAtMs = 0L
    }

    fun onSnapshot(snapshot: TelemetrySnapshotLite): Event? {
        val progress = snapshot.waypointProgress
        if (progress != null) {
            val previous = lastProgress
            val changed =
                previous == null ||
                    progress.routeId != previous.routeId ||
                    progress.wpIndex != previous.wpIndex ||
                    progress.wpProgress != previous.wpProgress ||
                    progress.wpSum != previous.wpSum
            if (changed && phase == Phase.COMPLETE && previous != null && progress.routeId == previous.routeId) {
                // Potensic can continue emitting noisy final-route progress after
                // completion.  A sequence observed on-device was final 4/100,
                // then 4/0, then 4/100.  Once COMPLETE is corroborated, never
                // demote the same route back to ACTIVE; only allow additional
                // final-candidate updates to refresh QGC with COMPLETE.
                if (!isFinalWaypointCandidate(progress)) {
                    return null
                }
                val itemReachedSeq = if (progress.wpIndex != previous.wpIndex) progress.wpIndex else null
                lastProgress = progress
                return Event(
                    progress = progress,
                    missionState = MissionState.COMPLETE,
                    itemReachedSeq = itemReachedSeq,
                    completionSource = null,
                )
            }
            if (changed) {
                val itemReachedSeq = if (previous == null || progress.wpIndex != previous.wpIndex) progress.wpIndex else null
                lastProgress = progress
                if (isFinalWaypointCandidate(progress)) {
                    val completionSource = completionSource(snapshot)
                    if (completionSource != null) {
                        phase = Phase.COMPLETE
                        pendingCompletionAtMs = 0L
                        return Event(
                            progress = progress,
                            missionState = MissionState.COMPLETE,
                            itemReachedSeq = itemReachedSeq,
                            completionSource = completionSource,
                        )
                    }
                    phase = Phase.COMPLETION_PENDING
                    pendingCompletionAtMs = snapshot.lastUpdatedAtMs
                } else {
                    phase = Phase.ACTIVE
                    pendingCompletionAtMs = 0L
                }
                return Event(progress = progress, missionState = MissionState.ACTIVE, itemReachedSeq = itemReachedSeq)
            }
        }

        if (phase == Phase.COMPLETION_PENDING) {
            val completionSource = completionSource(snapshot)
            if (completionSource != null) {
                val current = lastProgress ?: return null
                phase = Phase.COMPLETE
                pendingCompletionAtMs = 0L
                return Event(
                    progress = current,
                    missionState = MissionState.COMPLETE,
                    itemReachedSeq = null,
                    completionSource = completionSource,
                )
            }
        }

        return null
    }

    fun onTick(snapshot: TelemetrySnapshotLite?): Event? {
        if (phase != Phase.COMPLETION_PENDING) {
            return null
        }
        val current = lastProgress ?: return null
        val nowMs = snapshot?.lastUpdatedAtMs ?: System.currentTimeMillis()
        if (pendingCompletionAtMs <= 0L || nowMs < pendingCompletionAtMs + COMPLETION_TIMEOUT_MS) {
            return null
        }
        phase = Phase.COMPLETE
        pendingCompletionAtMs = 0L
        return Event(
            progress = current,
            missionState = MissionState.COMPLETE,
            itemReachedSeq = null,
            completionSource = CompletionSource.TIMEOUT,
        )
    }

    private fun isFinalWaypointCandidate(progress: WaypointProgressLite): Boolean {
        val wpCount = progress.wpSum
        if (wpCount <= 0) {
            return false
        }
        return progress.wpIndex in setOf(wpCount, wpCount - 1) && progress.wpProgress >= 100
    }

    private fun completionSource(snapshot: TelemetrySnapshotLite): CompletionSource? {
        val taskAck = snapshot.waypointTaskAck
        if (taskAck != null && !taskAck.isStart && taskAck.ackStatus == 0) {
            return CompletionSource.STOP_ACK
        }
        val flightState = snapshot.flightState
        if (flightState != null && !flightState.waypointMode) {
            return CompletionSource.WAYPOINT_MODE_EXIT
        }
        return null
    }
}
