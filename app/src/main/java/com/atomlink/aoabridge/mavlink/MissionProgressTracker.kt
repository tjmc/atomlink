package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.atomlink.aoabridge.telemetry.WaypointProgressLite

class MissionProgressTracker {
    data class Event(
        val progress: WaypointProgressLite,
        val itemReachedSeq: Int?,
    )

    private var lastRouteId: Long = 0L
    private var lastWpIndex: Int = -1
    private var lastWpProgress: Int = -1
    private var lastWpSum: Int = -1

    fun reset() {
        lastRouteId = 0L
        lastWpIndex = -1
        lastWpProgress = -1
        lastWpSum = -1
    }

    fun onSnapshot(snapshot: TelemetrySnapshotLite): Event? {
        val progress = snapshot.waypointProgress ?: return null
        val changed =
            progress.routeId != lastRouteId ||
                progress.wpIndex != lastWpIndex ||
                progress.wpProgress != lastWpProgress ||
                progress.wpSum != lastWpSum
        if (!changed) {
            return null
        }

        val itemReachedSeq = if (progress.wpIndex != lastWpIndex) progress.wpIndex else null
        lastRouteId = progress.routeId
        lastWpIndex = progress.wpIndex
        lastWpProgress = progress.wpProgress
        lastWpSum = progress.wpSum
        return Event(progress = progress, itemReachedSeq = itemReachedSeq)
    }
}
