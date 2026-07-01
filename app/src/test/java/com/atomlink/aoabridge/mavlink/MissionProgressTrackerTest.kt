package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.FlightStateLite
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.atomlink.aoabridge.telemetry.WaypointProgressLite
import com.atomlink.aoabridge.telemetry.WaypointTaskAckLite
import com.divpundir.mavlink.definitions.common.MissionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MissionProgressTrackerTest {

    @Test
    fun emitsActiveCurrentAndReachedOnFirstProgress() {
        val tracker = MissionProgressTracker()
        val event = tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 0, wpProgress = 5, wpSum = 3)))
        assertNotNull(event)
        assertEquals(MissionState.ACTIVE, event!!.missionState)
        assertEquals(0, event.itemReachedSeq)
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
    fun emitsActiveCurrentWithoutReachedWhenOnlyPercentChanges() {
        val tracker = MissionProgressTracker()
        tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 0, wpProgress = 5, wpSum = 3)))
        val event = tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 0, wpProgress = 50, wpSum = 3)))
        assertNotNull(event)
        assertEquals(MissionState.ACTIVE, event!!.missionState)
        assertNull(event.itemReachedSeq)
        assertEquals(50, event.progress.wpProgress)
    }

    @Test
    fun emitsReachedWhenWaypointIndexChanges() {
        val tracker = MissionProgressTracker()
        tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 0, wpProgress = 100, wpSum = 3)))
        val event = tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 1, wpProgress = 10, wpSum = 3)))
        assertNotNull(event)
        assertEquals(MissionState.ACTIVE, event!!.missionState)
        assertEquals(1, event.itemReachedSeq)
    }

    @Test
    fun doesNotConfirmCompletionFromSameSnapshotStateAsFinalCandidate() {
        val tracker = MissionProgressTracker()
        val active = tracker.onSnapshot(
            snapshot(
                progress(routeId = 10L, wpIndex = 4, wpProgress = 100, wpSum = 5),
                flightState = flightState(waypointMode = false),
                lastUpdatedAtMs = 1000L,
            )
        )
        assertNotNull(active)
        assertEquals(MissionState.ACTIVE, active!!.missionState)
    }

    @Test
    fun confirmsCompletionFromWaypointModeExit() {
        val tracker = MissionProgressTracker()
        val active = tracker.onSnapshot(
            snapshot(
                progress(routeId = 10L, wpIndex = 2, wpProgress = 100, wpSum = 3),
                flightState = flightState(waypointMode = true),
                lastUpdatedAtMs = 1000L,
            )
        )
        assertNotNull(active)
        assertEquals(MissionState.ACTIVE, active!!.missionState)

        val complete = tracker.onSnapshot(
            snapshot(
                progress(routeId = 10L, wpIndex = 2, wpProgress = 100, wpSum = 3),
                flightState = flightState(waypointMode = false),
                lastUpdatedAtMs = 1500L,
                flightStateUpdatedAtMs = 1500L,
            )
        )
        assertNotNull(complete)
        assertEquals(MissionState.COMPLETE, complete!!.missionState)
        assertNull(complete.itemReachedSeq)
    }

    @Test
    fun confirmsCompletionFromStopAck() {
        val tracker = MissionProgressTracker()
        tracker.onSnapshot(
            snapshot(
                progress(routeId = 10L, wpIndex = 2, wpProgress = 100, wpSum = 3),
                lastUpdatedAtMs = 1000L,
            )
        )

        val complete = tracker.onSnapshot(
            snapshot(
                progress(routeId = 10L, wpIndex = 2, wpProgress = 100, wpSum = 3),
                taskAck = WaypointTaskAckLite(
                    isStart = false,
                    taskId = 0x1234L,
                    startIndex = 0,
                    ackStatus = 0,
                    seqId = 5,
                ),
                lastUpdatedAtMs = 1500L,
                waypointTaskAckUpdatedAtMs = 1500L,
            )
        )
        assertNotNull(complete)
        assertEquals(MissionState.COMPLETE, complete!!.missionState)
    }

    @Test
    fun completesOnTimeoutAfterFinalWaypointCandidate() {
        val tracker = MissionProgressTracker()
        tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 2, wpProgress = 100, wpSum = 3), lastUpdatedAtMs = 1000L))

        val tooEarly = tracker.onTick(1000L + MissionProgressTracker.COMPLETION_TIMEOUT_MS - 1)
        assertNull(tooEarly)

        val timedOut = tracker.onTick(1000L + MissionProgressTracker.COMPLETION_TIMEOUT_MS)
        assertNotNull(timedOut)
        assertEquals(MissionState.COMPLETE, timedOut!!.missionState)
    }

    @Test
    fun staleWaypointModeExitDoesNotFinishPenultimateWaypoint() {
        val tracker = MissionProgressTracker()

        val candidate = tracker.onSnapshot(
            snapshot(
                progress(routeId = 10L, wpIndex = 4, wpProgress = 100, wpSum = 5),
                flightState = flightState(waypointMode = false),
                lastUpdatedAtMs = 1000L,
            )
        )
        assertNotNull(candidate)
        assertEquals(MissionState.ACTIVE, candidate!!.missionState)

        val next = tracker.onSnapshot(
            snapshot(
                progress(routeId = 10L, wpIndex = 5, wpProgress = 35, wpSum = 5),
                flightState = flightState(waypointMode = false),
                lastUpdatedAtMs = 1500L,
                flightStateUpdatedAtMs = 1000L,
            )
        )
        assertNotNull(next)
        assertEquals(MissionState.ACTIVE, next!!.missionState)
        assertEquals(5, next.itemReachedSeq)
    }

    @Test
    fun completionDoesNotDemoteToActiveForNoisySameRouteFinalProgress() {
        val tracker = MissionProgressTracker()

        tracker.onSnapshot(
            snapshot(
                progress(routeId = 10L, wpIndex = 3, wpProgress = 71, wpSum = 4),
                lastUpdatedAtMs = 1000L,
            )
        )
        val candidateAtThree = tracker.onSnapshot(
            snapshot(
                progress(routeId = 10L, wpIndex = 3, wpProgress = 100, wpSum = 4),
                flightState = flightState(waypointMode = true),
                lastUpdatedAtMs = 1500L,
            )
        )
        assertNotNull(candidateAtThree)
        assertEquals(MissionState.ACTIVE, candidateAtThree!!.missionState)

        val completeAtThree = tracker.onSnapshot(
            snapshot(
                progress(routeId = 10L, wpIndex = 3, wpProgress = 100, wpSum = 4),
                flightState = flightState(waypointMode = false),
                lastUpdatedAtMs = 1600L,
                flightStateUpdatedAtMs = 1600L,
            )
        )
        assertNotNull(completeAtThree)
        assertEquals(MissionState.COMPLETE, completeAtThree!!.missionState)

        val finalAtFour = tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 4, wpProgress = 100, wpSum = 4), lastUpdatedAtMs = 2000L))
        assertNotNull(finalAtFour)
        assertEquals(MissionState.COMPLETE, finalAtFour!!.missionState)
        assertEquals(4, finalAtFour.itemReachedSeq)

        val noisyReset = tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 4, wpProgress = 0, wpSum = 4), lastUpdatedAtMs = 2500L))
        assertNull(noisyReset)

        val finalRepeat = tracker.onSnapshot(snapshot(progress(routeId = 10L, wpIndex = 4, wpProgress = 100, wpSum = 4), lastUpdatedAtMs = 3000L))
        assertNull(finalRepeat)
    }

    private fun snapshot(
        progress: WaypointProgressLite? = null,
        flightState: FlightStateLite? = null,
        taskAck: WaypointTaskAckLite? = null,
        lastUpdatedAtMs: Long = 1L,
        flightStateUpdatedAtMs: Long = if (flightState != null) lastUpdatedAtMs else 0L,
        waypointTaskAckUpdatedAtMs: Long = if (taskAck != null) lastUpdatedAtMs else 0L,
        waypointProgressUpdatedAtMs: Long = if (progress != null) lastUpdatedAtMs else 0L,
    ): TelemetrySnapshotLite = TelemetrySnapshotLite(
        gps = null,
        flightState = flightState,
        flightSettings = null,
        waypointHeadAck = null,
        waypointDataAck = null,
        waypointTaskAck = taskAck,
        waypointProgress = progress,
        flightStateUpdatedAtMs = flightStateUpdatedAtMs,
        waypointTaskAckUpdatedAtMs = waypointTaskAckUpdatedAtMs,
        waypointProgressUpdatedAtMs = waypointProgressUpdatedAtMs,
        lastUpdatedAtMs = lastUpdatedAtMs,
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

    private fun flightState(waypointMode: Boolean) = FlightStateLite(
        unlocked = true,
        flying = true,
        gpsDataReceived = true,
        rcConnected = true,
        indoor = false,
        attitudeMode = "gps",
        speedMode = "high",
        waypointMode = waypointMode,
        takingOff = false,
        cannotTakeoff = false,
    )
}
