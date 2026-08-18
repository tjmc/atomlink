package com.atomlink.aoabridge.mission

import kotlin.math.abs
import kotlin.math.roundToInt

class MissionNormalizer {
    companion object {
        const val DEFAULT_SURVEY_SPEED_MS = 5.0
        // Keep uploaded waypoint altitudes below the Atom 2 flight-height ceiling.
        // Runtime evidence: QGC survey items clamped to the exact 120m Potensic
        // limit caused the drone to climb to ~118m and stall mid-leg (flight
        // controller aborts, gimbal resets to level). 2m margin below the 120m limit.
        const val MAX_WAYPOINT_ALT_M = 120.0 - 2.0

        const val MAV_CMD_NAV_WAYPOINT = 16
        const val MAV_CMD_NAV_RETURN_TO_LAUNCH = 20
        const val MAV_CMD_NAV_TAKEOFF = 22
        const val MAV_CMD_DO_CHANGE_SPEED = 178
        const val MAV_CMD_DO_DIGICAM_CONTROL = 203
        const val MAV_CMD_DO_MOUNT_CONTROL = 205
        const val MAV_CMD_DO_SET_CAM_TRIGG_DIST = 206
        const val MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL = 214
        const val MAV_CMD_DO_GIMBAL_MANAGER_PITCHYAW = 2055
        const val MAV_CMD_IMAGE_START_CAPTURE = 2000
        const val MAV_CMD_VIDEO_START_CAPTURE = 2500
        const val MAV_CMD_VIDEO_STOP_CAPTURE = 2501
        const val MAV_CMD_CONDITION_GATE = 4501
        const val MAV_FRAME_GLOBAL = 0
    }

    fun parseMissionTriggerConfig(
        items: List<MissionItemIntLite>,
        cliSpeedMs: Double = 0.0,
    ): CameraTriggerConfig {
        var triggerDist = 0.0
        var triggerEnabled = false
        var changeSpeed = 0.0
        var foundTrigger = false

        for (item in items) {
            when (item.command) {
                MAV_CMD_DO_CHANGE_SPEED -> {
                    if (!foundTrigger) {
                        val speedType = item.param1.toInt()
                        val speedMs = item.param2
                        if (speedType in 0..1 && speedMs > 0.0) {
                            changeSpeed = speedMs
                        }
                    }
                }

                MAV_CMD_DO_SET_CAM_TRIGG_DIST -> {
                    triggerDist = item.param1
                    triggerEnabled = triggerDist > 0.0
                    foundTrigger = true
                }
            }
        }

        if (!foundTrigger) {
            return CameraTriggerConfig()
        }

        val speedMs = when {
            changeSpeed > 0.0 -> changeSpeed
            cliSpeedMs > 0.0 -> cliSpeedMs
            else -> DEFAULT_SURVEY_SPEED_MS
        }
        val source = when {
            changeSpeed > 0.0 -> "do_change_speed"
            cliSpeedMs > 0.0 -> "cli"
            else -> "default"
        }
        val rawMs = ((triggerDist / speedMs) * 1000.0).roundToInt()
        val intervalMs = rawMs.coerceIn(
            WaypointProtocol.TRIGGER_INTERVAL_MIN_MS,
            WaypointProtocol.TRIGGER_INTERVAL_MAX_MS,
        )

        return CameraTriggerConfig(
            enabled = triggerEnabled,
            triggerDistM = triggerDist,
            speedMs = speedMs,
            intervalMs = intervalMs,
            rawIntervalMs = rawMs,
            source = source,
        )
    }

    fun normalizeMissionItems(
        items: List<MissionItemIntLite>,
        cliSpeedMs: Double = 0.0,
        cliFinishAction: Int? = null,
        cliLostAction: Int? = null,
    ): NormalizedMission {
        var finishAction = cliFinishAction ?: WaypointProtocol.FINISH_HOVER
        val lostAction = cliLostAction ?: WaypointProtocol.LOST_RETURN

        if (items.isEmpty()) {
            return NormalizedMission(finishAction = finishAction, lostAction = lostAction)
        }

        val waypoints = mutableListOf<NormalizedWaypoint>()
        var speedMs = if (cliSpeedMs > 0.0) cliSpeedMs else DEFAULT_SURVEY_SPEED_MS
        var gimbalPitchDeg = 0.0
        var hasNavWaypoint = false
        var triggerDistEnabledVal = 0.0
        var triggerDistEnabled = false
        var triggerIntervalEnabledVal = 0.0
        var triggerIntervalEnabled = false
        var triggerSpeedSource = "none"
        var triggerMomentSpeedMs = speedMs
        var foundTrigger = false
        var triggerKind = ""
        var triggerDisableOnLastWaypoint = false
        var sawTakeoff = false
        var takeoffAfterNavigation = false

        for ((index, item) in items.withIndex()) {
            val cmd = item.command

            if (isLeadingHomeItem(items, index, item)) {
                continue
            }

            when (cmd) {
                MAV_CMD_NAV_TAKEOFF -> {
                    if (hasNavWaypoint) {
                        takeoffAfterNavigation = true
                    }
                    sawTakeoff = true
                }

                MAV_CMD_NAV_WAYPOINT,
                MAV_CMD_CONDITION_GATE,
                -> {
                    waypoints += NormalizedWaypoint(
                        latE7 = item.x,
                        lngE7 = item.y,
                        altM = normalizeWaypointAltitude(item.z),
                        speedMs = speedMs,
                        yawDeg = safeYaw(item.param4),
                        gimbalPitchDeg = gimbalPitchDeg,
                        gimbalType = if (gimbalPitchDeg != 0.0) 2 else 0,
                        hoverTime = item.param1.toInt().coerceIn(0, 255),
                    )
                    hasNavWaypoint = true
                }

                MAV_CMD_NAV_RETURN_TO_LAUNCH -> {
                    if (hasNavWaypoint && index == items.lastIndex) {
                        finishAction = WaypointProtocol.FINISH_RETURN
                    } else {
                        return NormalizedMission(
                            finishAction = finishAction,
                            lostAction = lostAction,
                            error = "Non-final RTL is not supported",
                        )
                    }
                }

                MAV_CMD_DO_CHANGE_SPEED -> {
                    val speedType = item.param1.toInt()
                    val newSpeed = item.param2
                    if (speedType in 0..1 && newSpeed > 0.0) {
                        speedMs = newSpeed
                        if (!triggerDistEnabled) {
                            triggerSpeedSource = "do_change_speed"
                        }
                    }
                }

                MAV_CMD_DO_MOUNT_CONTROL,
                MAV_CMD_DO_GIMBAL_MANAGER_PITCHYAW,
                -> {
                    gimbalPitchDeg = item.param1
                }

                MAV_CMD_DO_SET_CAM_TRIGG_DIST -> {
                    val triggerDist = item.param1
                    if (triggerDist > 0.0) {
                        if (foundTrigger) {
                            if (triggerKind == "dist" && nearlyEqual(triggerDistEnabledVal, triggerDist)) {
                                continue
                            }
                            return NormalizedMission(
                                finishAction = finishAction,
                                lostAction = lostAction,
                                error = "Changing camera trigger commands mid-mission is not supported",
                            )
                        }
                        triggerDistEnabledVal = triggerDist
                        triggerDistEnabled = true
                        triggerMomentSpeedMs = speedMs
                        foundTrigger = true
                        triggerKind = "dist"
                    } else if (foundTrigger) {
                        if (hasRemainingNavWaypoints(items, index + 1)) {
                            if (triggerKind == "dist" && hasFutureMatchingTriggerDistanceEnable(
                                    items,
                                    index + 1,
                                    triggerDistEnabledVal,
                                )
                            ) {
                                // QGC Survey in recent releases commonly gates camera triggering
                                // around each transect with repeated DO_SET_CAM_TRIGG_DIST enable
                                // and disable commands. Potensic missions expose one mission-wide
                                // interval, so tolerate the intermediate disable and preserve the
                                // original trigger distance instead of rejecting normal QGC output.
                                continue
                            }
                            if (isTerminalTriggerDisableBeforeLastWaypoint(items, index + 1)) {
                                // QGC can also disable the camera trigger just before the final
                                // transit waypoint and then append RTL. Potensic cannot gate the
                                // trigger per-leg, but this carries terminal-disable intent, so
                                // accept it and record that intent. Runtime mission-completion
                                // cleanup still performs the actual interval stop today.
                                triggerDisableOnLastWaypoint = true
                                continue
                            }
                            return NormalizedMission(
                                finishAction = finishAction,
                                lostAction = lostAction,
                                error = "Camera trigger disable before remaining navigation waypoints is not supported; split the survey into separate missions or leave trigger disable at the end",
                            )
                        }
                        triggerDisableOnLastWaypoint = true
                    }
                }

                MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL -> {
                    val interval = item.param1
                    if (interval > 0.0) {
                        if (foundTrigger) {
                            if (triggerKind == "interval" && nearlyEqual(triggerIntervalEnabledVal, interval)) {
                                continue
                            }
                            return NormalizedMission(
                                finishAction = finishAction,
                                lostAction = lostAction,
                                error = "Changing camera trigger commands mid-mission is not supported",
                            )
                        }
                        triggerIntervalEnabledVal = interval
                        triggerIntervalEnabled = true
                        foundTrigger = true
                        triggerKind = "interval"
                    } else if (foundTrigger) {
                        if (hasRemainingNavWaypoints(items, index + 1)) {
                            if (triggerKind == "interval" && hasFutureMatchingTriggerIntervalEnable(
                                    items,
                                    index + 1,
                                    triggerIntervalEnabledVal,
                                )
                            ) {
                                continue
                            }
                            if (isTerminalTriggerDisableBeforeLastWaypoint(items, index + 1)) {
                                triggerDisableOnLastWaypoint = true
                                continue
                            }
                            return NormalizedMission(
                                finishAction = finishAction,
                                lostAction = lostAction,
                                error = "Camera trigger disable before remaining navigation waypoints is not supported; split the survey into separate missions or leave trigger disable at the end",
                            )
                        }
                        triggerDisableOnLastWaypoint = true
                    }
                }

                MAV_CMD_DO_DIGICAM_CONTROL -> {
                    if (!hasNavWaypoint) {
                        return NormalizedMission(
                            finishAction = finishAction,
                            lostAction = lostAction,
                            error = "DO_DIGICAM_CONTROL before any navigation waypoint is not supported",
                        )
                    }
                    waypoints[waypoints.lastIndex] = waypoints.last().copy(action = WaypointProtocol.ACTION_PHOTO)
                }

                MAV_CMD_IMAGE_START_CAPTURE -> {
                    val interval = item.param2
                    val count = item.param3
                    if (interval > 0.0 || count != 1.0) {
                        return NormalizedMission(
                            finishAction = finishAction,
                            lostAction = lostAction,
                            error = "Multi-shot or interval image capture in mission is not supported; use single-shot hover-and-capture or trigger-distance/interval commands",
                        )
                    }
                    if (!hasNavWaypoint) {
                        return NormalizedMission(
                            finishAction = finishAction,
                            lostAction = lostAction,
                            error = "IMAGE_START_CAPTURE before any navigation waypoint is not supported",
                        )
                    }
                    waypoints[waypoints.lastIndex] = waypoints.last().copy(action = WaypointProtocol.ACTION_PHOTO)
                }

                MAV_CMD_VIDEO_START_CAPTURE,
                MAV_CMD_VIDEO_STOP_CAPTURE,
                -> {
                    if (!hasNavWaypoint) {
                        return NormalizedMission(
                            finishAction = finishAction,
                            lostAction = lostAction,
                            error = "VIDEO_CAPTURE before any navigation waypoint is not supported",
                        )
                    }
                    val action = if (cmd == MAV_CMD_VIDEO_START_CAPTURE) {
                        WaypointProtocol.ACTION_START_RECORD
                    } else {
                        WaypointProtocol.ACTION_STOP_RECORD
                    }
                    waypoints[waypoints.lastIndex] = waypoints.last().copy(action = action)
                }
            }
        }

        var triggerSource = triggerSpeedSource
        val triggerEnabled = triggerDistEnabled || triggerIntervalEnabled
        var rawIntervalMs = 0
        val triggerIntervalMs = when {
            triggerDistEnabled -> {
                val tSpeed = if (triggerSpeedSource == "do_change_speed") {
                    triggerMomentSpeedMs
                } else {
                    if (cliSpeedMs > 0.0) cliSpeedMs else DEFAULT_SURVEY_SPEED_MS
                }
                if (triggerSpeedSource != "do_change_speed") {
                    triggerSource = if (cliSpeedMs > 0.0) "cli" else "default"
                }
                rawIntervalMs = ((triggerDistEnabledVal / tSpeed) * 1000.0).roundToInt()
                rawIntervalMs.coerceIn(
                    WaypointProtocol.TRIGGER_INTERVAL_MIN_MS,
                    WaypointProtocol.TRIGGER_INTERVAL_MAX_MS,
                )
            }

            triggerIntervalEnabled -> {
                rawIntervalMs = (triggerIntervalEnabledVal * 1000.0).roundToInt()
                triggerSource = "interval"
                rawIntervalMs.coerceIn(
                    WaypointProtocol.TRIGGER_INTERVAL_MIN_MS,
                    WaypointProtocol.TRIGGER_INTERVAL_MAX_MS,
                )
            }

            else -> 0
        }

        var triggerConfig = CameraTriggerConfig(
            enabled = triggerEnabled,
            triggerDistM = if (triggerDistEnabled) triggerDistEnabledVal else 0.0,
            speedMs = if (triggerDistEnabled) triggerMomentSpeedMs else 0.0,
            intervalMs = triggerIntervalMs,
            rawIntervalMs = rawIntervalMs,
            source = triggerSource,
            disableOnLastWaypoint = triggerDisableOnLastWaypoint,
        )

        var finalWaypoints = waypoints.toList()
        if (triggerDistEnabled && rawIntervalMs in 1 until WaypointProtocol.TRIGGER_INTERVAL_MIN_MS) {
            val maxSpeed = triggerDistEnabledVal / (WaypointProtocol.TRIGGER_INTERVAL_MIN_MS / 1000.0)
            finalWaypoints = finalWaypoints.map { wp ->
                if (wp.speedMs > maxSpeed) wp.copy(speedMs = maxSpeed) else wp
            }
            triggerConfig = triggerConfig.copy(
                speedAdjusted = true,
                originalSpeedMs = triggerConfig.speedMs,
                speedMs = maxSpeed,
            )
        }

        // Reject only when a navigation waypoint actually precedes the takeoff.
        // QGC legitimately places non-nav commands (DO_MOUNT_CONTROL gimbal,
        // DO_CHANGE_SPEED, trigger config) between the leading home item and
        // NAV_TAKEOFF; those do not make the takeoff late.
        if (takeoffAfterNavigation) {
            return NormalizedMission(
                finishAction = finishAction,
                lostAction = lostAction,
                error = "NAV_TAKEOFF must be the first navigation item (waypoints before takeoff are not supported)",
            )
        }

        return NormalizedMission(
            waypoints = finalWaypoints,
            finishAction = finishAction,
            lostAction = lostAction,
            triggerConfig = triggerConfig,
            requiresTakeoff = sawTakeoff,
        )
    }

    private fun hasRemainingNavWaypoints(items: List<MissionItemIntLite>, startIndex: Int): Boolean {
        for (i in startIndex until items.size) {
            val cmd = items[i].command
            if (cmd == MAV_CMD_NAV_WAYPOINT || cmd == MAV_CMD_CONDITION_GATE) {
                return true
            }
        }
        return false
    }

    private fun isTerminalTriggerDisableBeforeLastWaypoint(items: List<MissionItemIntLite>, startIndex: Int): Boolean {
        var remainingNavWaypoints = 0
        var lastNavigationCommand: Int? = null
        for (i in startIndex until items.size) {
            val cmd = items[i].command
            if (cmd == MAV_CMD_NAV_WAYPOINT || cmd == MAV_CMD_CONDITION_GATE) {
                remainingNavWaypoints += 1
                if (remainingNavWaypoints > 1) {
                    return false
                }
            }
            when (cmd) {
                MAV_CMD_NAV_WAYPOINT,
                MAV_CMD_CONDITION_GATE,
                MAV_CMD_NAV_TAKEOFF,
                MAV_CMD_NAV_RETURN_TO_LAUNCH,
                -> lastNavigationCommand = cmd
            }
        }
        return remainingNavWaypoints == 1 && lastNavigationCommand == MAV_CMD_NAV_RETURN_TO_LAUNCH
    }

    private fun hasFutureMatchingTriggerDistanceEnable(
        items: List<MissionItemIntLite>,
        startIndex: Int,
        triggerDist: Double,
    ): Boolean {
        for (i in startIndex until items.size) {
            val item = items[i]
            if (item.command == MAV_CMD_DO_SET_CAM_TRIGG_DIST && item.param1 > 0.0) {
                return nearlyEqual(item.param1, triggerDist)
            }
        }
        return false
    }

    private fun hasFutureMatchingTriggerIntervalEnable(
        items: List<MissionItemIntLite>,
        startIndex: Int,
        triggerInterval: Double,
    ): Boolean {
        for (i in startIndex until items.size) {
            val item = items[i]
            if (item.command == MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL && item.param1 > 0.0) {
                return nearlyEqual(item.param1, triggerInterval)
            }
        }
        return false
    }

    private fun isLeadingHomeItem(items: List<MissionItemIntLite>, index: Int, item: MissionItemIntLite): Boolean {
        if (index != 0 || item.command != MAV_CMD_NAV_WAYPOINT) {
            return false
        }
        if (item.seq != 0 || items.size < 2) {
            return false
        }
        // MissionPlanner prepends an ArduPilot-style home item as seq=0
        // NAV_WAYPOINT in MAV_FRAME_GLOBAL even for missions without an
        // explicit takeoff item. QGC takeoff plans instead mark the leading
        // home/current item with current=1; non-nav setup commands may appear
        // before the first navigation command, NAV_TAKEOFF.
        return item.frame == MAV_FRAME_GLOBAL ||
            (item.current == 1 && firstNavigationCommandAfter(items, 1) == MAV_CMD_NAV_TAKEOFF)
    }

    private fun firstNavigationCommandAfter(items: List<MissionItemIntLite>, startIndex: Int): Int? {
        for (i in startIndex until items.size) {
            val cmd = items[i].command
            if (cmd == MAV_CMD_NAV_TAKEOFF ||
                cmd == MAV_CMD_NAV_WAYPOINT ||
                cmd == MAV_CMD_CONDITION_GATE ||
                cmd == MAV_CMD_NAV_RETURN_TO_LAUNCH
            ) {
                return cmd
            }
        }
        return null
    }

    private fun safeYaw(value: Double): Double {
        if (value.isNaN() || value.isInfinite()) {
            return 0.0
        }
        return value
    }

    private fun normalizeWaypointAltitude(value: Double): Double = when {
        value.isNaN() || value.isInfinite() -> 0.0
        value < 0.0 -> 0.0
        value > MAX_WAYPOINT_ALT_M -> MAX_WAYPOINT_ALT_M
        else -> value
    }

    private fun nearlyEqual(a: Double, b: Double): Boolean = abs(a - b) <= 1e-3
}
