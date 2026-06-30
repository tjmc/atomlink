package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.atomlink.aoabridge.telemetry.WaypointProgressLite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MissionProgressTrackerTest {

    @Test
    fun emitsCurrentAndReachedOnFirstProgress() {
        val tracker = MissionProgressTracker()
        val event = tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 0, wpProgress = 5, wpSum = 3)))
        assertNotNull(event)
        assertEquals(0, event!!.itemReachedSeq)
        assertEquals(0, event.progress.wpIndex)
    }

    @Test
    fun suppressesDuplicateProgress() {
        val tracker = MissionProgressTracker()
        val snap = snapshot(progress(routeId = 10L, wpIndex = 0, wpProgress = 5, wpSum = 3))
        assertNotNull(tracker.onSnapshot(snap))
        assertNull(tracker.onSnapshot(snap))
    }

    @Test
    fun emitsCurrentWithoutReachedWhenOnlyPercentChanges() {
        val tracker = MissionProgressTracker()
        tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 0, wpProgress = 5, wpSum = 3)))
        val event = tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 0, wpProgress = 50, wpSum = 3)))
        assertNotNull(event)
        assertNull(event!!.itemReachedSeq)
        assertEquals(50, event.progress.wpProgress)
    }

    @Test
    fun emitsReachedWhenWaypointIndexChanges() {
        val tracker = MissionProgressTracker()
        tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 0, wpProgress = 100, wpSum = 3)))
        val event = tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 1, wpProgress = 10, wpSum = 3)))
        assertNotNull(event)
        assertEquals(1, event!!.itemReachedSeq)
    }

    private fun snapshot(progress: WaypointProgressLite?): TelemetrySnapshotLite = TelemetrySnapshotLite(
        gps = null,
        flightState = null,
        flightSettings = null,
        waypointHeadAck = null,
        waypointDataAck = null,
        waypointTaskAck = null,
        waypointProgress = progress,
        lastUpdatedAtMs = 1L,
    )

    private fun progress(routeId: Long, wpIndex: Int, wpProgress: Int, wpSum: Int) = WaypointProgressLite(
        routeId = routeId,
        wpIndex = wpIndex,
        wpProgress = wpProgress,
        wpHoverCounter = 0,
        wpSum = wpSum,
        currentTimeS = 0,
        totalTimeS = 0,
        currentDistanceM = 0,
        totalDistanceM = 0,
    )
}
