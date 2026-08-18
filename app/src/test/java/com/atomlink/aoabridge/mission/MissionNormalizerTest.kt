package com.atomlink.aoabridge.mission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MissionNormalizerTest {
    private val normalizer = MissionNormalizer()

    @Test
    fun normalizeEmptyMission() {
        val mission = normalizer.normalizeMissionItems(emptyList())
        assertTrue(mission.success)
        assertTrue(mission.waypoints.isEmpty())
        assertEquals(WaypointProtocol.FINISH_HOVER, mission.finishAction)
        assertFalse(mission.triggerConfig.enabled)
    }

    @Test
    fun normalizeSkipsTakeoffAndLeadingHome() {
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 39.9,
                    lng = 116.4,
                    alt = 50.0,
                    seq = 0,
                    current = 1,
                ),
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_TAKEOFF,
                    lat = 39.9,
                    lng = 116.4,
                    alt = 50.0,
                    seq = 1,
                ),
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 39.91,
                    lng = 116.41,
                    alt = 60.0,
                    seq = 2,
                ),
            )
        )

        assertTrue(mission.success)
        assertTrue(mission.requiresTakeoff)
        assertEquals(1, mission.waypoints.size)
        assertEquals(e7(39.91), mission.waypoints[0].latE7)
    }

    @Test
    fun normalizeAcceptsGimbalAndSpeedCommandsBetweenHomeAndTakeoff() {
        // QGC mission shape from 2026-08-14 field log: leading home item,
        // DO_MOUNT_CONTROL (gimbal pitch), DO_CHANGE_SPEED, then NAV_TAKEOFF.
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 40.0093695,
                    lng = -82.8332190,
                    alt = 281.0,
                    seq = 0,
                    current = 1,
                    frame = MissionNormalizer.MAV_FRAME_GLOBAL,
                ),
                item(
                    command = MissionNormalizer.MAV_CMD_DO_MOUNT_CONTROL,
                    param1 = -85.0,
                    seq = 1,
                ),
                item(
                    command = MissionNormalizer.MAV_CMD_DO_CHANGE_SPEED,
                    param1 = 1.0,
                    param2 = 5.0,
                    seq = 2,
                ),
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_TAKEOFF,
                    lat = 40.0093695,
                    lng = -82.8332190,
                    alt = 45.72,
                    seq = 3,
                ),
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 40.0093406,
                    lng = -82.8336156,
                    alt = 45.72,
                    seq = 4,
                ),
                item(command = MissionNormalizer.MAV_CMD_NAV_RETURN_TO_LAUNCH, seq = 5),
            )
        )

        assertTrue(mission.error ?: "expected success", mission.success)
        assertTrue(mission.requiresTakeoff)
        assertEquals(1, mission.waypoints.size)
        assertEquals(e7(40.0093406), mission.waypoints[0].latE7)
        assertEquals(-85.0, mission.waypoints[0].gimbalPitchDeg, 0.001)
        assertEquals(5.0, mission.waypoints[0].speedMs, 0.001)
        assertEquals(WaypointProtocol.FINISH_RETURN, mission.finishAction)
    }

    @Test
    fun normalizeRejectsWaypointBeforeTakeoff() {
        val bad = normalizer.normalizeMissionItems(
            listOf(
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 39.9,
                    lng = 116.4,
                    seq = 0,
                    current = 1,
                ),
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 39.91,
                    lng = 116.41,
                    seq = 1,
                ),
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_TAKEOFF,
                    lat = 39.9,
                    lng = 116.4,
                    seq = 2,
                ),
            )
        )

        assertFalse(bad.success)
        assertTrue(bad.error!!.contains("first navigation item"))
    }

    @Test
    fun normalizeAcceptsCurrentHomeWithNonNavCommandsBeforeTakeoff() {
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 40.0,
                    lng = -82.0,
                    seq = 0,
                    current = 1,
                    frame = 3,
                ),
                item(
                    command = MissionNormalizer.MAV_CMD_DO_CHANGE_SPEED,
                    param1 = 1.0,
                    param2 = 4.0,
                    seq = 1,
                ),
                item(command = MissionNormalizer.MAV_CMD_NAV_TAKEOFF, lat = 40.0, lng = -82.0, seq = 2),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 40.001, lng = -82.001, seq = 3),
            )
        )

        assertTrue(mission.error ?: "expected success", mission.success)
        assertTrue(mission.requiresTakeoff)
        assertEquals(1, mission.waypoints.size)
        assertEquals(4.0, mission.waypoints[0].speedMs, 0.001)
    }

    @Test
    fun normalizeRejectsSecondTakeoffAfterWaypoint() {
        val bad = normalizer.normalizeMissionItems(
            listOf(
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 39.9,
                    lng = 116.4,
                    seq = 0,
                    current = 1,
                    frame = MissionNormalizer.MAV_FRAME_GLOBAL,
                ),
                item(command = MissionNormalizer.MAV_CMD_NAV_TAKEOFF, lat = 39.9, lng = 116.4, seq = 1),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.91, lng = 116.41, seq = 2),
                item(command = MissionNormalizer.MAV_CMD_NAV_TAKEOFF, lat = 39.92, lng = 116.42, seq = 3),
            )
        )

        assertFalse(bad.success)
        assertTrue(bad.error!!.contains("first navigation item"))
    }

    @Test
    fun normalizeSkipsMissionPlannerPrependedGlobalHomeWithoutTakeoff() {
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 39.0,
                    lng = 116.0,
                    alt = 20.0,
                    seq = 0,
                    frame = MissionNormalizer.MAV_FRAME_GLOBAL,
                ),
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 39.91,
                    lng = 116.41,
                    alt = 60.0,
                    seq = 1,
                ),
            )
        )

        assertTrue(mission.success)
        assertEquals(1, mission.waypoints.size)
        assertEquals(e7(39.91), mission.waypoints[0].latE7)
        assertEquals(e7(116.41), mission.waypoints[0].lngE7)
    }

    @Test
    fun normalizeTrailingRtlSetsFinishReturnAndRejectsNonFinalRtl() {
        val ok = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
                item(command = MissionNormalizer.MAV_CMD_NAV_RETURN_TO_LAUNCH),
            )
        )
        assertTrue(ok.success)
        assertEquals(WaypointProtocol.FINISH_RETURN, ok.finishAction)

        val bad = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
                item(command = MissionNormalizer.MAV_CMD_NAV_RETURN_TO_LAUNCH),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.91, lng = 116.41),
            )
        )
        assertFalse(bad.success)
        assertTrue(bad.error!!.contains("Non-final RTL"))
    }

    @Test
    fun normalizeDigicamAttachesToPriorWaypointAndRejectsEarlyTrigger() {
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
                item(command = MissionNormalizer.MAV_CMD_DO_DIGICAM_CONTROL),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.91, lng = 116.41),
            )
        )
        assertTrue(mission.success)
        assertEquals(WaypointProtocol.ACTION_PHOTO, mission.waypoints[0].action)
        assertEquals(WaypointProtocol.ACTION_NONE, mission.waypoints[1].action)

        val bad = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_DO_DIGICAM_CONTROL),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
            )
        )
        assertFalse(bad.success)
        assertTrue(bad.error!!.contains("DIGICAM"))
    }

    @Test
    fun normalizePropagatesYawSpeedAndGimbal() {
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_DO_CHANGE_SPEED, param1 = 0.0, param2 = 8.0),
                item(command = MissionNormalizer.MAV_CMD_DO_MOUNT_CONTROL, param1 = -90.0),
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 39.9,
                    lng = 116.4,
                    param1 = 3.0,
                    param4 = 90.0,
                ),
                item(command = MissionNormalizer.MAV_CMD_DO_GIMBAL_MANAGER_PITCHYAW, param1 = -45.0),
                item(command = MissionNormalizer.MAV_CMD_DO_CHANGE_SPEED, param1 = 1.0, param2 = 12.0),
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 39.91,
                    lng = 116.41,
                    param4 = Double.NaN,
                ),
            )
        )

        assertTrue(mission.success)
        assertEquals(2, mission.waypoints.size)
        assertEquals(8.0, mission.waypoints[0].speedMs, 0.0001)
        assertEquals(12.0, mission.waypoints[1].speedMs, 0.0001)
        assertEquals(90.0, mission.waypoints[0].yawDeg, 0.0001)
        assertEquals(0.0, mission.waypoints[1].yawDeg, 0.0001)
        assertEquals(-90.0, mission.waypoints[0].gimbalPitchDeg, 0.0001)
        assertEquals(2, mission.waypoints[0].gimbalType)
        assertEquals(-45.0, mission.waypoints[1].gimbalPitchDeg, 0.0001)
    }

    @Test
    fun normalizeCameraTriggerIntervalAndDisableAtEnd() {
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL, param1 = 2.0),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL, param1 = 0.0),
                item(command = MissionNormalizer.MAV_CMD_NAV_RETURN_TO_LAUNCH),
            )
        )

        assertTrue(mission.success)
        assertTrue(mission.triggerConfig.enabled)
        assertEquals(2000, mission.triggerConfig.intervalMs)
        assertEquals("interval", mission.triggerConfig.source)
        assertTrue(mission.triggerConfig.disableOnLastWaypoint)
    }

    @Test
    fun normalizeCameraTriggerDistanceUsesMomentSpeedAndCanAdjustWaypointSpeed() {
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_DO_CHANGE_SPEED, param1 = 0.0, param2 = 10.0),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 3.0),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
                item(command = MissionNormalizer.MAV_CMD_DO_CHANGE_SPEED, param1 = 0.0, param2 = 12.0),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.91, lng = 116.41),
            )
        )

        assertTrue(mission.success)
        assertTrue(mission.triggerConfig.enabled)
        assertEquals("do_change_speed", mission.triggerConfig.source)
        assertEquals(300, mission.triggerConfig.rawIntervalMs)
        assertEquals(2000, mission.triggerConfig.intervalMs)
        assertTrue(mission.triggerConfig.speedAdjusted)
        assertEquals(10.0, mission.triggerConfig.originalSpeedMs, 0.0001)
        assertEquals(1.5, mission.triggerConfig.speedMs, 0.0001)
        assertEquals(1.5, mission.waypoints[0].speedMs, 0.0001)
        assertEquals(1.5, mission.waypoints[1].speedMs, 0.0001)
    }

    @Test
    fun normalizeRejectsMidMissionTriggerChangeButAllowsRepeatedSameDistance() {
        val repeated = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 5.0),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.91, lng = 116.41),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 5.0),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 0.0),
                item(command = MissionNormalizer.MAV_CMD_NAV_RETURN_TO_LAUNCH),
            )
        )
        assertTrue(repeated.success)
        assertTrue(repeated.triggerConfig.disableOnLastWaypoint)

        val changed = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 5.0),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 7.0),
            )
        )
        assertFalse(changed.success)
        assertTrue(changed.error!!.contains("Changing camera trigger commands"))
    }

    @Test
    fun normalizeAcceptsQgcSurveyTriggerGating() {
        // Latest QGC Survey output can alternate trigger-distance enable/disable
        // commands around transect legs. Potensic only has a mission-wide trigger
        // interval, so the bridge preserves the first positive distance and
        // tolerates intermediate disables when the same trigger is enabled again.
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 40.0094374,
                    lng = -82.8329115,
                    alt = 280.0,
                    seq = 0,
                    current = 1,
                    frame = MissionNormalizer.MAV_FRAME_GLOBAL,
                ),
                item(command = MissionNormalizer.MAV_CMD_NAV_TAKEOFF, alt = 45.72, seq = 1),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 40.0092738, lng = -82.8346000, seq = 2),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 5.0373645, param3 = 1.0, seq = 3, frame = 2),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 40.0096656, lng = -82.8346000, seq = 4),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 0.0, param3 = 1.0, seq = 5, frame = 2),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 40.0098218, lng = -82.8314535, seq = 6),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 5.0373645, param3 = 1.0, seq = 7, frame = 2),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 40.0095000, lng = -82.8314535, seq = 8),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 0.0, param3 = 1.0, seq = 9, frame = 2),
                item(command = MissionNormalizer.MAV_CMD_NAV_RETURN_TO_LAUNCH, seq = 10, frame = 2),
            )
        )

        assertTrue(mission.success)
        assertTrue(mission.requiresTakeoff)
        assertEquals(4, mission.waypoints.size)
        assertEquals(WaypointProtocol.FINISH_RETURN, mission.finishAction)
        assertTrue(mission.triggerConfig.enabled)
        assertEquals(5.0373645, mission.triggerConfig.triggerDistM, 0.0001)
        assertTrue(mission.triggerConfig.disableOnLastWaypoint)
    }

    @Test
    fun normalizeAcceptsTerminalTriggerDisableBeforeFinalTransitWaypointThenRtl() {
        // QGC survey output can place the final DO_SET_CAM_TRIGG_DIST 0 BEFORE the
        // last transit waypoint (with RTL right after) instead of after all waypoints.
        // Accept this as terminal-disable intent so normal mission-completion cleanup
        // can stop the active interval at final waypoint completion.
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(
                    command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
                    lat = 39.9602846,
                    lng = -82.9261887,
                    alt = 243.0,
                    current = 1,
                    frame = MissionNormalizer.MAV_FRAME_GLOBAL,
                ),
                item(command = MissionNormalizer.MAV_CMD_NAV_TAKEOFF, alt = 60.96),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9602777, lng = -82.9262255, alt = 60.96),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 10.9728, param3 = 1.0, frame = 2),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9600462, lng = -82.9262036, alt = 60.96),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 0.0, param3 = 1.0, frame = 2),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9600190, lng = -82.9262079, alt = 60.96),
                item(command = MissionNormalizer.MAV_CMD_NAV_RETURN_TO_LAUNCH, frame = 2),
            )
        )

        assertTrue(mission.success)
        assertTrue(mission.requiresTakeoff)
        assertEquals(3, mission.waypoints.size)
        assertEquals(WaypointProtocol.FINISH_RETURN, mission.finishAction)
        assertTrue(mission.triggerConfig.enabled)
        assertEquals(10.9728, mission.triggerConfig.triggerDistM, 0.0001)
        assertTrue(mission.triggerConfig.disableOnLastWaypoint)
    }

    @Test
    fun normalizeRejectsTriggerDisableBeforeMultipleRemainingWaypoints() {
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 10.9728),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.91, lng = 116.41),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 0.0),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.92, lng = 116.42),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.93, lng = 116.43),
                item(command = MissionNormalizer.MAV_CMD_NAV_RETURN_TO_LAUNCH),
            )
        )

        assertFalse(mission.success)
        assertTrue(mission.error!!.contains("Camera trigger disable before remaining navigation waypoints"))
    }

    @Test
    fun parseMissionTriggerConfigUsesChangeSpeedThenCliThenDefault() {
        val withSpeed = normalizer.parseMissionTriggerConfig(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_DO_CHANGE_SPEED, param1 = 0.0, param2 = 6.0),
                item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 30.0),
            )
        )
        assertTrue(withSpeed.enabled)
        assertEquals(5000, withSpeed.intervalMs)
        assertEquals("do_change_speed", withSpeed.source)

        val withCli = normalizer.parseMissionTriggerConfig(
            listOf(item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 20.0)),
            cliSpeedMs = 4.0,
        )
        assertEquals("cli", withCli.source)
        assertEquals(5000, withCli.intervalMs)

        val defaulted = normalizer.parseMissionTriggerConfig(
            listOf(item(command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST, param1 = 20.0)),
        )
        assertEquals("default", defaulted.source)
        assertEquals(4000, defaulted.intervalMs)
    }

    @Test
    fun normalizeImageStartCaptureSingleShotAttachesAndRejectsMultiShot() {
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
                item(
                    command = MissionNormalizer.MAV_CMD_IMAGE_START_CAPTURE,
                    param2 = 0.0,
                    param3 = 1.0,
                ),
            )
        )
        assertTrue(mission.success)
        assertEquals(WaypointProtocol.ACTION_PHOTO, mission.waypoints.single().action)

        val bad = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
                item(
                    command = MissionNormalizer.MAV_CMD_IMAGE_START_CAPTURE,
                    param2 = 1.0,
                    param3 = 2.0,
                ),
            )
        )
        assertFalse(bad.success)
        assertNotNull(bad.error)
        assertTrue(bad.error!!.contains("Multi-shot or interval image capture"))
    }

    @Test
    fun normalizeQgcConditionGateAsWaypoint() {
        // QGC can emit MAV_CMD_CONDITION_GATE for transect/pattern transitions
        // when Plan View "Use MAV_CMD_CONDITION_GATE" is enabled. It carries a
        // coordinate and should not be silently dropped from the Potensic route.
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
                item(command = MissionNormalizer.MAV_CMD_CONDITION_GATE, lat = 39.91, lng = 116.41, alt = 55.0),
            )
        )

        assertTrue(mission.success)
        assertEquals(2, mission.waypoints.size)
        assertEquals(e7(39.91), mission.waypoints[1].latE7)
        assertEquals(e7(116.41), mission.waypoints[1].lngE7)
        assertEquals(55.0, mission.waypoints[1].altM, 0.0001)
    }

    @Test
    fun normalizeQgcVideoCaptureAttachesRecordActionsToPriorWaypoint() {
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
                item(command = MissionNormalizer.MAV_CMD_VIDEO_START_CAPTURE),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.91, lng = 116.41),
                item(command = MissionNormalizer.MAV_CMD_VIDEO_STOP_CAPTURE),
            )
        )

        assertTrue(mission.success)
        assertEquals(WaypointProtocol.ACTION_START_RECORD, mission.waypoints[0].action)
        assertEquals(WaypointProtocol.ACTION_STOP_RECORD, mission.waypoints[1].action)
    }

    @Test
    fun normalizeQgcVideoCaptureBeforeWaypointIsRejected() {
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_VIDEO_START_CAPTURE),
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4),
            )
        )

        assertFalse(mission.success)
        assertTrue(mission.error!!.contains("VIDEO_CAPTURE"))
    }

    @Test
    fun normalizeClampsWaypointAltitudeBelowPotensicLimit() {
        val mission = normalizer.normalizeMissionItems(
            listOf(
                item(command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT, lat = 39.9, lng = 116.4, alt = 121.92),
            )
        )

        assertTrue(mission.success)
        assertEquals(1, mission.waypoints.size)
        assertEquals(MissionNormalizer.MAX_WAYPOINT_ALT_M, mission.waypoints.single().altM, 0.0001)
    }

    private fun item(
        command: Int,
        lat: Double = 0.0,
        lng: Double = 0.0,
        alt: Double = 50.0,
        seq: Int = 0,
        current: Int = 0,
        param1: Double = 0.0,
        param2: Double = 0.0,
        param3: Double = 0.0,
        param4: Double = 0.0,
        frame: Int = 3,
    ): MissionItemIntLite = MissionItemIntLite(
        targetSystem = 1,
        targetComponent = 1,
        seq = seq,
        frame = frame,
        command = command,
        current = current,
        autocontinue = 1,
        param1 = param1,
        param2 = param2,
        param3 = param3,
        param4 = param4,
        x = e7(lat),
        y = e7(lng),
        z = alt,
    )

    private fun e7(value: Double): Int = (value * 1e7).toInt()
}
