package com.atomlink.aoabridge.telemetry

import java.util.Locale

data class GpsTelemetryLite(
    val voltage: Double,
    val remoteVoltage: Double,
    val batteryPct: Int,
    val headingDeg: Double,
    val altitudeM: Double,
    val heightFromHomeM: Double,
    val distFromHomeM: Double = 0.0,
    val horizSpeedMs: Double,
    val vertSpeedMs: Double,
    val satelliteCount: Int,
    val latitudeDeg: Double,
    val longitudeDeg: Double,
    val pitchDeg: Double = 0.0,
    val rollDeg: Double = 0.0,
)

data class GeoTelemetryLite(
    val tofHeightM: Double,
    val compassX: Float = 0f,
    val compassY: Float = 0f,
    val compassZ: Float = 0f,
    val gyroX: Int = 0,
    val gyroY: Int = 0,
    val gyroZ: Int = 0,
)

data class BatteryDataLite(
    val batteryType: Int,
    val cell1V: Double,
    val cell2V: Double,
    val cell3V: Double,
    val cell4V: Double,
    val temperatureC: Double,
    val cycleCount: Int,
    val currentMa: Int,
    val remainTimeMin: Int,
    val remainPct: Int,
)

data class FlightRevLogLite(
    val escRpm: List<Int> = emptyList(),
    val escCurrentA: List<Float> = emptyList(),
)

data class HomePointLite(
    val longitudeDeg: Double,
    val latitudeDeg: Double,
    val syncFlag: Int = 0,
    val initFlag: Int = 0,
    val typeCode: Int = 0,
    val takeoffLongitudeDeg: Double? = null,
    val takeoffLatitudeDeg: Double? = null,
)

data class NoFlyZoneLite(
    val located: Boolean,
    val restricted: Boolean,
    val near: Boolean,
    val statusCode: Int,
    val distanceM: Int,
)

data class RcBindResultLite(
    val typeCode: Int,
    val success: Boolean,
    val bound: Boolean,
)

data class FpvStatusLite(
    val raw: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is FpvStatusLite && raw.contentEquals(other.raw)

    override fun hashCode(): Int = raw.contentHashCode()
}

data class EmptyMarkerLite(
    val present: Boolean = true,
)

data class FpvLinkDebugLite(
    val isSuccess: Boolean,
    val remoterSnr: Int? = null,
    val remoterLdpcErr: Int? = null,
    val remoterLdpcNum: Int? = null,
    val remoterGainA: Int? = null,
    val remoterGainB: Int? = null,
    val flightSnr: Int? = null,
    val flightLdpcErr: Int? = null,
    val flightLdpcNum: Int? = null,
    val flightGainA: Int? = null,
    val flightGainB: Int? = null,
    val channelCount: Int? = null,
    val mcs: Int? = null,
    val mcsThroughput: Int? = null,
    val devRfState: Boolean? = null,
    val videoRate: Int? = null,
)

data class FpvFreqParamsLite(
    val result: Int,
    val currentFreq: Int,
    val currentMcs: Int,
    val currentApSnrDb: Double,
    val currentBandwidth: Int,
    val availableBandCode: Int,
    val availableBandLabel: String,
    val tx2gChanSnrDb: Double,
    val tx2gGainA: Int,
    val tx2gGainB: Int,
    val tx5gChanSnrDb: Double,
    val tx5gGainA: Int,
    val tx5gGainB: Int,
    val rx2gChanSnrDb: Double,
    val rx2gGainA: Int,
    val rx2gGainB: Int,
    val rx5gChanSnrDb: Double,
    val rx5gGainA: Int,
    val rx5gGainB: Int,
)

// Gimbal state (msg_id 526, 0x020E BE, 23B payload). Mirrors parser.py:GimbalState.
// Angles in degrees; angular speeds in deg/s.
data class GimbalStateLite(
    val roll: Double = 0.0,
    val pitch: Double = 0.0,
    val yaw: Double = 0.0,
    val rollSpeed: Float = 0f,
    val pitchSpeed: Float = 0f,
    val yawSpeed: Float = 0f,
    val errorStatus: Int = 0,
)

data class RCStickValuesLite(
    val leftUd: Int = 0,
    val leftLr: Int = 0,
    val rightUd: Int = 0,
    val rightLr: Int = 0,
    val leftWheel: Int = 0,
    val rightWheel: Int = 0,
)

data class FlightStateLite(
    val unlocked: Boolean,
    val flying: Boolean,
    val gpsDataReceived: Boolean,
    val rcConnected: Boolean,
    val indoor: Boolean,
    val attitudeMode: String,
    val speedMode: String,
    val waypointMode: Boolean = false,
    val takingOff: Boolean = false,
    val cannotTakeoff: Boolean = false,
    // Autonomous-state bits (byte[0] bit3-7)
    val followMode: Boolean = false,
    val orbitMode: Boolean = false,
    val returningHome: Boolean = false,
    val landing: Boolean = false,
    // Emergency / error bits
    val emergencyStop: Boolean = false,
    val mpuError: Boolean = false,
    val baroError: Boolean = false,
    val gpsWeak: Boolean = false,
    val imuPreparing: Boolean = false,
)

data class FlightSettingsLite(
    val limitHeightM: Int,
    val limitDistanceM: Int,
    val returnHeightM: Int,
    val beginnerMode: Boolean,
    val rockerMode: Int = 0,
    val lostAction: Int = 0,
    val speedMode: Int = 1,
    val requestId: Int = 0,
    val leftRockerVertical: Int = 0,
    val leftRockerHorizontal: Int = 0,
    val rightRockerVertical: Int = 0,
    val rightRockerHorizontal: Int = 0,
)

data class WaypointHeadAckLite(
    val success: Boolean,
    val errorCode: Int,
)

data class WaypointDataAckLite(
    val success: Boolean,
    val startIndex: Int,
    val errorCode: Int,
)

data class WaypointTaskAckLite(
    val isStart: Boolean,
    val taskId: Long,
    val startIndex: Int,
    val ackStatus: Int,
    val seqId: Int,
)

data class WaypointProgressLite(
    val routeId: Long,
    val wpIndex: Int,
    val wpProgress: Int,
    val wpHoverCounter: Int,
    val wpSum: Int,
    val currentTimeS: Int,
    val totalTimeS: Int,
    val currentDistanceM: Int,
    val totalDistanceM: Int,
)

data class RemoteIdEntryLite(
    val regionCode: String,
    val registryId: String,
    val operatorId: String,
    val selfId: String,
    val ridType: Int,
)

data class RemoteIdConfigLite(
    val entries: List<RemoteIdEntryLite>,
)

/**
 * Camera thermal state from the drone camera module (HI3519DV500).
 * Parsed from AoA 0x05 K-frame sub_type 0xCA (data ID -54, CamRevHighTemperature).
 */
data class CameraThermalLite(
    val stateCode: Int,
    val camTempC: Int,
    val isCameraEnable: Boolean,
    val sensorTempC: Int,
    val isLowPowerMode: Boolean,
)

data class CameraModeStatusLite(
    val workModeCode: Int,
    val subModeCode: Int,
    val active: Boolean,
    val operationCounter: Int = 0,
    val sdCardStateCode: Int = 0,
    val resultCode: Int = 0,
    val rawPayloadHex: String = "",
    val reservedHex: String = "",
) {
    fun workModeLabel(): String = when (workModeCode) {
        0 -> "record"
        1 -> "photo"
        2 -> "panorama"
        3 -> "delay"
        else -> "unknown($workModeCode)"
    }

    fun captureStateLabel(): String = when (workModeCode) {
        0 -> when (subModeCode) {
            0 -> if (active) "recording" else "video_idle"
            1 -> if (active) "ai_night_recording" else "ai_night_idle"
            2 -> if (active) "slow_motion_recording" else "slow_motion_idle"
            3 -> if (active) "weightlessness_recording" else "weightlessness_idle"
            16 -> if (active) "delay_video_free" else "delay_video_free_idle"
            17 -> if (active) "delay_video_surround" else "delay_video_surround_idle"
            18 -> if (active) "delay_video_orientation" else "delay_video_orientation_idle"
            19 -> if (active) "delay_video_orbit" else "delay_video_orbit_idle"
            else -> if (active) "video_active" else "video_idle"
        }
        1 -> when (subModeCode) {
            0 -> if (active) "taking_photo" else "photo_idle"
            1 -> if (active) "timed_photo_active" else "timed_photo_idle"
            2 -> if (active) "bkt_active" else "bkt_idle"
            3 -> if (active) "continuous_active" else "continuous_idle"
            4 -> if (active) "take_8k_active" else "take_8k_idle"
            16 -> if (active) "horizontal_180_active" else "horizontal_180_idle"
            17 -> if (active) "vertical_180_active" else "vertical_180_idle"
            18 -> if (active) "super_wide_active" else "super_wide_idle"
            19 -> if (active) "spherical_active" else "spherical_idle"
            else -> if (active) "photo_active" else "photo_idle"
        }
        2 -> if (active) "panorama_active" else "panorama_idle"
        3 -> if (active) "delay_active" else "delay_idle"
        else -> if (active) "active" else "idle"
    }

    fun isVideoMode(): Boolean = workModeCode == 0

    fun isVideoCaptureRunning(): Boolean = isVideoMode() && active

    fun isPhotoIntervalMode(): Boolean = workModeCode == 1 && subModeCode == 1

    fun isPhotoModeLike(): Boolean = !isVideoMode()

    fun isPhotoCaptureActive(): Boolean = isPhotoModeLike() && active
}

data class TelemetrySnapshotLite(
    val gps: GpsTelemetryLite?,
    val geo: GeoTelemetryLite? = null,
    val battery: BatteryDataLite? = null,
    val flightState: FlightStateLite?,
    val flightSettings: FlightSettingsLite?,
    val waypointHeadAck: WaypointHeadAckLite?,
    val waypointDataAck: WaypointDataAckLite?,
    val waypointTaskAck: WaypointTaskAckLite?,
    val waypointProgress: WaypointProgressLite?,
    val remoteIdConfig: RemoteIdConfigLite? = null,
    val cameraModeStatus: CameraModeStatusLite? = null,
    val cameraRecordState: Boolean? = null,
    val rcSticks: RCStickValuesLite? = null,
    val flightRevLog: FlightRevLogLite? = null,
    val homePoint: HomePointLite? = null,
    val noFlyZone: NoFlyZoneLite? = null,
    val rcBindResult: RcBindResultLite? = null,
    val fpvStatus: FpvStatusLite? = null,
    val emptyMarker: EmptyMarkerLite? = null,
    val fpvLinkDebug: FpvLinkDebugLite? = null,
    val fpvFreqParams: FpvFreqParamsLite? = null,
    val gimbal: GimbalStateLite? = null,
    val cameraThermal: CameraThermalLite? = null,
    val flightStateUpdatedAtMs: Long = 0L,
    val flightSettingsUpdatedAtMs: Long = 0L,
    val waypointTaskAckUpdatedAtMs: Long = 0L,
    val waypointProgressUpdatedAtMs: Long = 0L,
    val lastUpdatedAtMs: Long,
) {
    fun toDisplayText(): String {
        if (
            gps == null &&
            geo == null &&
            flightState == null &&
            flightSettings == null &&
            waypointHeadAck == null &&
            waypointDataAck == null &&
            waypointTaskAck == null &&
            waypointProgress == null &&
            remoteIdConfig == null &&
            cameraModeStatus == null &&
            cameraRecordState == null &&
            homePoint == null &&
            noFlyZone == null &&
            rcBindResult == null &&
            fpvStatus == null &&
            fpvLinkDebug == null &&
            fpvFreqParams == null
        ) {
            return "Waiting for local telemetry..."
        }

        val lines = mutableListOf<String>()
        gps?.let {
            lines += String.format(Locale.US, "Battery: %.3f V / %d%%", it.voltage, it.batteryPct)
            lines += String.format(Locale.US, "RC Batt: %.2f V", it.remoteVoltage)
            lines += String.format(Locale.US, "Heading: %.2f°", it.headingDeg)
            lines += if (it.altitudeM >= 0) String.format(Locale.US, "Altitude MSL: %.1f m", it.altitudeM) else "Altitude MSL: n/a"
            lines += String.format(Locale.US, "Altitude AGL: %.1f m", it.heightFromHomeM)
            lines += String.format(Locale.US, "GPS: sats=%d lat=%.5f lon=%.5f", it.satelliteCount, it.latitudeDeg, it.longitudeDeg)
        }
        geo?.let {
            lines += String.format(Locale.US, "TOF: %.2f m", it.tofHeightM)
        }
        flightState?.let {
            lines += "RC: ${if (it.rcConnected) "connected" else "disconnected"}"
            lines += "Flight: ${if (it.flying) "flying" else "grounded"} / ${it.attitudeMode} / ${it.speedMode}"
            lines += "Env: ${if (it.indoor) "indoor" else "outdoor"} / gps=${if (it.gpsDataReceived) "yes" else "no"}"
            if (it.waypointMode) {
                lines += "Mission mode: active"
            }
            if (it.takingOff) {
                lines += "Takeoff: in progress"
            } else if (it.cannotTakeoff) {
                lines += "Takeoff: blocked"
            }
        }
        flightSettings?.let {
            lines += "Beginner: ${if (it.beginnerMode) "on" else "off"}"
            lines += "Limits: ${it.limitHeightM}m alt / ${it.limitDistanceM}m dist / ${it.returnHeightM}m RTH"
        }
        cameraModeStatus?.let {
            lines += "Camera: ${it.workModeLabel()} sub=${it.subModeCode} state=${it.captureStateLabel()}"
        }
        waypointProgress?.let {
            lines += "Mission progress: wp ${it.wpIndex + 1}/${it.wpSum} ${it.wpProgress}%"
        } ?: waypointTaskAck?.let {
            val verb = if (it.isStart) "start" else "stop"
            lines += "Mission ACK: $verb status=${it.ackStatus} task=${it.taskId} idx=${it.startIndex}"
        } ?: waypointDataAck?.let {
            lines += "Upload ACK: ${if (it.success) "ok" else "error ${it.errorCode}"} resume=${it.startIndex}"
        } ?: waypointHeadAck?.let {
            lines += "Upload head ACK: ${if (it.success) "ok" else "error ${it.errorCode}"}"
        }
        remoteIdConfig?.entries?.firstOrNull()?.let {
            lines += "Remote ID: ${it.regionCode.ifBlank { "--" }} reg=${it.registryId.ifBlank { "--" }}"
            lines += "RID IDs: operator=${it.operatorId.ifBlank { "--" }} self=${it.selfId.ifBlank { "--" }}"
        }
        homePoint?.let {
            lines += String.format(Locale.US, "Home: lat=%.5f lon=%.5f", it.latitudeDeg, it.longitudeDeg)
        }
        noFlyZone?.let {
            lines += "No-fly: located=${it.located} restricted=${it.restricted} near=${it.near} dist=${it.distanceM}m status=${it.statusCode}"
        }
        rcBindResult?.let {
            lines += "RC bind: type=${it.typeCode} success=${it.success} bound=${it.bound}"
        }
        fpvStatus?.let {
            lines += "FPV status: ${it.raw.size}B"
        }
        fpvFreqParams?.let {
            lines += String.format(
                Locale.US,
                "FPV RF: ap=%.1fdB tx2g=%.1f tx5g=%.1f rx2g=%.1f rx5g=%.1f",
                it.currentApSnrDb,
                it.tx2gChanSnrDb,
                it.tx5gChanSnrDb,
                it.rx2gChanSnrDb,
                it.rx5gChanSnrDb,
            )
            lines += "FPV band: ${it.availableBandLabel} freq=${it.currentFreq} bw=${it.currentBandwidth} mcs=${it.currentMcs}"
        }
        fpvLinkDebug?.let {
            lines += "FPV video: rate=${it.videoRate ?: 0} mcs=${it.mcs ?: -1} rf=${when (it.devRfState) { true -> "on"; false -> "off"; null -> "?" }}"
            lines += "FPV link dbg: rc_snr=${it.remoterSnr ?: -1} flight_snr=${it.flightSnr ?: -1}"
        }
        return lines.joinToString("\n")
    }
}
