package com.atomlink.aoabridge.mission

data class MissionItemIntLite(
    val targetSystem: Int,
    val targetComponent: Int,
    val seq: Int,
    val frame: Int,
    val command: Int,
    val current: Int,
    val autocontinue: Int,
    val param1: Double,
    val param2: Double,
    val param3: Double,
    val param4: Double,
    val x: Int,
    val y: Int,
    val z: Double,
)

data class CameraTriggerConfig(
    val enabled: Boolean = false,
    val triggerDistM: Double = 0.0,
    val speedMs: Double = 0.0,
    val intervalMs: Int = 0,
    val rawIntervalMs: Int = 0,
    val source: String = "none",
    val disableOnLastWaypoint: Boolean = false,
    val speedAdjusted: Boolean = false,
    val originalSpeedMs: Double = 0.0,
)

data class NormalizedWaypoint(
    val latE7: Int,
    val lngE7: Int,
    val altM: Double,
    val speedMs: Double,
    val yawDeg: Double = 0.0,
    val gimbalPitchDeg: Double = 0.0,
    val gimbalType: Int = 0,
    val hoverTime: Int = 0,
    val action: Int = WaypointProtocol.ACTION_NONE,
)

data class NormalizedMission(
    val waypoints: List<NormalizedWaypoint> = emptyList(),
    val finishAction: Int = WaypointProtocol.FINISH_HOVER,
    val lostAction: Int = WaypointProtocol.LOST_RETURN,
    val triggerConfig: CameraTriggerConfig = CameraTriggerConfig(),
    val requiresTakeoff: Boolean = false,
    val error: String? = null,
) {
    val success: Boolean
        get() = error == null
}

data class StoredMission(
    val rawItems: List<MissionItemIntLite> = emptyList(),
    val missionId: Long = 0,
)
