package com.atomlink.aoabridge.telemetry

import android.util.Log
import kotlin.math.abs
import kotlin.math.log10

object InnerFrameParser {

    private const val TAG = "InnerFrameParser"
    private const val FPV_DEBUG_LOG_INTERVAL_MS = 5_000L
    private val fpvFrameCounts = linkedMapOf<String, Long>()
    private val fpvSeenKeys = linkedSetOf<String>()
    private var outer31FrameCount = 0L
    private var outer31Bytes = 0L
    private var outer31Seen = false
    private var lastFpvSummaryLogAtMs = 0L

    fun resetDebugState() {
        fpvFrameCounts.clear()
        fpvSeenKeys.clear()
        outer31FrameCount = 0L
        outer31Bytes = 0L
        outer31Seen = false
        lastFpvSummaryLogAtMs = 0L
    }

    data class PartialTelemetryUpdate(
        val gps: GpsTelemetryLite? = null,
        val geo: GeoTelemetryLite? = null,
        val battery: BatteryDataLite? = null,
        val flightState: FlightStateLite? = null,
        val flightSettings: FlightSettingsLite? = null,
        val waypointHeadAck: WaypointHeadAckLite? = null,
        val waypointDataAck: WaypointDataAckLite? = null,
        val waypointTaskAck: WaypointTaskAckLite? = null,
        val waypointProgress: WaypointProgressLite? = null,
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
    )

    fun parse(outerType: Int, data: ByteArray, onUpdate: (PartialTelemetryUpdate) -> Unit) {
        noteOuterType(outerType, data.size)
        var pos = 0
        while (pos <= data.size - 6) {
            if (data[pos].u8() == 0xFF && data[pos + 1].u8() == 0xFE) {
                val beLen = data.u16be(pos + 2)
                var frameTotal = 4 + beLen
                if (beLen < 3 || pos + frameTotal > data.size) {
                    val leLen = data.u16le(pos + 2)
                    val leTotal = 4 + leLen
                    if (leLen >= 3 && pos + leTotal <= data.size) {
                        frameTotal = leTotal
                    } else {
                        pos += 1
                        continue
                    }
                }

                val msgId = data.u16be(pos + 4)
                val payloadEnd = pos + frameTotal - 1
                if (payloadEnd < pos + 6) {
                    pos += 1
                    continue
                }
                val payload = data.copyOfRange(pos + 6, payloadEnd)
                routeFe(outerType, msgId, payload)?.let(onUpdate)
                pos += frameTotal
                continue
            }

            if (data[pos].u8() == 0xFF && data[pos + 1].u8() == 0xFD) {
                val kLen = data.u16le(pos + 2)
                val total = 4 + kLen
                if (kLen == 0 || pos + total > data.size) {
                    pos += 1
                    continue
                }

                val cmd = data.u16le(pos + 4)
                val payloadEnd = pos + total - 1
                if (payloadEnd < pos + 6) {
                    pos += 1
                    continue
                }
                val payload = data.copyOfRange(pos + 6, payloadEnd)
                routeSlink(outerType, cmd, payload)?.let(onUpdate)
                pos += total
                continue
            }

            pos += 1
        }
    }

    private fun routeFe(outerType: Int, msgId: Int, payload: ByteArray): PartialTelemetryUpdate? {
        val parsed = when {
            msgId == 0x0002 -> parseGps(payload)?.let { PartialTelemetryUpdate(gps = it) }
            msgId == 0x0008 || msgId == 0x0800 -> parseGeo(payload)?.let { PartialTelemetryUpdate(geo = it) }
            msgId == 0x0202 -> parseFlightState(payload)?.let { PartialTelemetryUpdate(flightState = it) }
            msgId == 0x020A || msgId == 0x0A02 -> parseFlightSettingsCv1(payload)
            msgId == 0x0012 || msgId == 0x1200 -> routeMediaAckPayload(payload)
            msgId == 0x0073 || msgId == 0x7300 -> parseRemoteIdConfig(payload)?.let {
                PartialTelemetryUpdate(remoteIdConfig = it)
            }
            msgId == 0x1502 || msgId == 0x0215 -> parseWaypointProgress(payload)?.let {
                PartialTelemetryUpdate(waypointProgress = it)
            }
            msgId == 0x0102 || msgId == 0x0201 -> parseBatteryData(payload)?.let {
                PartialTelemetryUpdate(battery = it)
            }
            msgId == 0x1102 || msgId == 0x0211 -> parseRCStickValues(payload)?.let {
                PartialTelemetryUpdate(rcSticks = it)
            }
            msgId == 0x0602 || msgId == 0x0702 || msgId == 0x0206 || msgId == 0x0207 -> parseFlightRevLog(payload)?.let {
                PartialTelemetryUpdate(flightRevLog = it)
            }
            msgId == 0x0502 || msgId == 0x0205 -> parseHomePoint(payload)?.let {
                PartialTelemetryUpdate(homePoint = it)
            }
            msgId == 0x0D02 || msgId == 0x020D -> parseNoFlyZone(payload)?.let {
                PartialTelemetryUpdate(noFlyZone = it)
            }
            msgId == 0x1402 || msgId == 0x0214 -> parseRcBindResult(payload)?.let {
                PartialTelemetryUpdate(rcBindResult = it)
            }
            msgId == 0x1000 || msgId == 0x0010 -> PartialTelemetryUpdate(emptyMarker = EmptyMarkerLite())
            msgId == 0x1517 || msgId == 0x1715 -> parseFpvStatus(payload)?.let {
                PartialTelemetryUpdate(fpvStatus = it)
            }
            msgId == 0x1717 -> parseFpvLinkDebug(payload)?.let {
                PartialTelemetryUpdate(fpvLinkDebug = it)
            }
            msgId == 0x1719 || msgId == 0x1917 -> parseFpvFreqParams(payload)?.let {
                PartialTelemetryUpdate(fpvFreqParams = it)
            }
            msgId == 0x020E || msgId == 0x0E02 -> parseGimbalState(payload)?.let {
                PartialTelemetryUpdate(gimbal = it)
            }
            else -> null
        }
        if (isFpvDebugId(msgId)) {
            noteFpvFamily(proto = "FE", outerType = outerType, id = msgId, payloadSize = payload.size, parsed = parsed != null)
        }
        return parsed
    }

    private fun routeSlink(outerType: Int, cmd: Int, payload: ByteArray): PartialTelemetryUpdate? {
        val parsed = when (cmd) {
            0x0008 -> parseGeo(payload)?.let { PartialTelemetryUpdate(geo = it) }
            0x0200 -> parseGps(payload)?.let { PartialTelemetryUpdate(gps = it) }
            0x0202 -> parseFlightState(payload)?.let { PartialTelemetryUpdate(flightState = it) }
            0x0205 -> parseHomePoint(payload)?.let { PartialTelemetryUpdate(homePoint = it) }
            0x020A -> parseFlightSettingsCv1(payload)
            0x020D -> parseNoFlyZone(payload)?.let { PartialTelemetryUpdate(noFlyZone = it) }
            0x0214 -> parseRcBindResult(payload)?.let { PartialTelemetryUpdate(rcBindResult = it) }
            0x0215 -> parseWaypointProgress(payload)?.let { PartialTelemetryUpdate(waypointProgress = it) }
            0x1200 -> routeMediaAckPayload(payload)
            0x0301 -> parseWaypointTaskAck(payload)?.let { PartialTelemetryUpdate(waypointTaskAck = it) }
            0x1715 -> parseFpvStatus(payload)?.let { PartialTelemetryUpdate(fpvStatus = it) }
            0x1717 -> parseFpvLinkDebug(payload)?.let { PartialTelemetryUpdate(fpvLinkDebug = it) }
            0x1719, 0x1917 -> parseFpvFreqParams(payload)?.let { PartialTelemetryUpdate(fpvFreqParams = it) }
            0x020E, 0x0E02 -> parseGimbalState(payload)?.let { PartialTelemetryUpdate(gimbal = it) }
            else -> null
        }
        if (isFpvDebugId(cmd)) {
            noteFpvFamily(proto = "K", outerType = outerType, id = cmd, payloadSize = payload.size, parsed = parsed != null)
        }
        return parsed
    }

    private fun noteOuterType(outerType: Int, payloadSize: Int) {
        if (outerType != 0x31) {
            return
        }
        outer31FrameCount++
        outer31Bytes += payloadSize.toLong()
        if (!outer31Seen) {
            outer31Seen = true
            safeLogInfo("Observed AoA outerType=0x31 payload_size=$payloadSize")
        }
        maybeLogFpvSummary()
    }

    private fun isFpvDebugId(id: Int): Boolean = id in 0x1700..0x17FF || id == 0x1917

    private fun noteFpvFamily(proto: String, outerType: Int, id: Int, payloadSize: Int, parsed: Boolean) {
        val key = "$proto:${hex4(id)}@${hex2(outerType)}${if (parsed) "" else "!"}"
        fpvFrameCounts[key] = (fpvFrameCounts[key] ?: 0L) + 1L
        if (fpvSeenKeys.add(key)) {
            val line = "Observed FPV debug frame proto=$proto outer=${hex2(outerType)} id=${hex4(id)} payload_size=$payloadSize parsed=$parsed"
            if (parsed) {
                safeLogInfo(line)
            } else {
                safeLogWarn(line)
            }
        }
        maybeLogFpvSummary()
    }

    private fun maybeLogFpvSummary() {
        val now = System.currentTimeMillis()
        if (lastFpvSummaryLogAtMs != 0L && now - lastFpvSummaryLogAtMs < FPV_DEBUG_LOG_INTERVAL_MS) {
            return
        }
        if (outer31FrameCount == 0L && fpvFrameCounts.isEmpty()) {
            return
        }
        lastFpvSummaryLogAtMs = now
        val idsSummary = if (fpvFrameCounts.isEmpty()) {
            "none"
        } else {
            fpvFrameCounts.entries.joinToString(", ") { "${it.key}=${it.value}" }
        }
        safeLogInfo("FPV debug traffic: outer31_frames=$outer31FrameCount outer31_bytes=$outer31Bytes ids=[$idsSummary]")
    }

    private fun safeLogInfo(message: String) {
        try {
            Log.i(TAG, message)
        } catch (_: RuntimeException) {
        }
    }

    private fun safeLogWarn(message: String) {
        try {
            Log.w(TAG, message)
        } catch (_: RuntimeException) {
        }
    }

    private fun hex2(value: Int): String = "0x" + value.toString(16).padStart(2, '0')

    private fun hex4(value: Int): String = "0x" + value.toString(16).padStart(4, '0')

    private fun routeMediaAckPayload(payload: ByteArray): PartialTelemetryUpdate? {
        if (payload.isEmpty()) {
            return null
        }
        return when (payload[0].u8()) {
            0x73 -> parseRemoteIdConfig(payload.copyOfRange(1, payload.size))?.let {
                PartialTelemetryUpdate(remoteIdConfig = it)
            }
            0x80 -> parseWaypointHeadAck(payload.copyOfRange(1, payload.size))?.let {
                PartialTelemetryUpdate(waypointHeadAck = it)
            }
            0x82 -> parseWaypointDataAck(payload.copyOfRange(1, payload.size))?.let {
                PartialTelemetryUpdate(waypointDataAck = it)
            }
            0x50 -> parseCameraRecordResult(payload.copyOfRange(1, payload.size))?.let {
                PartialTelemetryUpdate(cameraRecordState = it)
            }
            0xC0 -> parseCameraHeartbeat(payload.copyOfRange(1, payload.size))?.let {
                PartialTelemetryUpdate(cameraModeStatus = it)
            }
            0xCA -> parseCameraThermal(payload)?.let {
                PartialTelemetryUpdate(cameraThermal = it)
            }
            else -> null
        }
    }

    private fun parseFlightSettingsCv1(payload: ByteArray): PartialTelemetryUpdate? {
        if (payload.isEmpty()) {
            return null
        }
        val subType = payload[0].u8()
        // Matches the working Python parser and official app kz1/gz1 parser:
        //   byte 0    subtype (1/2 = current/set settings response)
        //   bytes 1-2 request id
        //   byte 3    result (0 = success)
        //   bytes 4-17 current settings fields
        if (subType !in 1..2 || payload.size < 18 || payload[3].u8() != 0) {
            return null
        }
        return parseFlightSettingsResponse(payload)?.let { PartialTelemetryUpdate(flightSettings = it) }
    }

    private fun parseCameraRecordResult(data: ByteArray): Boolean? {
        // Stock app parser: c00 (CamRevRecord), media sub=0x50.
        // Layout: [0]=result (0=success), [1]=isStart (1=start, 0=stop).
        if (data.size < 2 || data[0].u8() != 0) {
            return null
        }
        return data[1].u8() == 1
    }

    private fun parseCameraThermal(data: ByteArray): CameraThermalLite? {
        // Stock app parser: hz (CamRevHighTemperature), camera sub=0xCA (data ID -54).
        // Layout (data includes the sub_type byte at [0]):
        //   [0] sub_type (0xCA, already matched by routing)
        //   [1] flag byte (validity)
        //   [2] state (px enum)
        //   [3] camera temp: (val & 0xFF) - 127
        //   [4] isCameraEnable: 0=enabled, non-zero=disabled
        //   [5] sensor temp: (val & 0xFF) - 127
        //   [6] isLowPowerMode: 1=active
        if (data.size < 7) return null
        return CameraThermalLite(
            stateCode = data[2].u8(),
            camTempC = (data[3].u8()) - 127,
            isCameraEnable = data[4].u8() == 0,
            sensorTempC = (data[5].u8()) - 127,
            isLowPowerMode = data[6].u8() == 1,
        )
    }

    private fun parseCameraHeartbeat(data: ByteArray): CameraModeStatusLite? {
        // Stock app parser: gz (CamHeartbeat), media sub=0xC0.
        // Layout begins with a result byte (0=success), then:
        //   [1] work mode (x20)
        //   [2] sub mode (z70 raw byte)
        //   [9] active/in-progress flag
        //   [10..11] operation counter
        //   [12] SD-card state
        if (data.size < 13 || data[0].u8() != 0) {
            return null
        }
        return CameraModeStatusLite(
            workModeCode = data[1].u8(),
            subModeCode = data[2].u8(),
            active = data[9].u8() == 1,
            operationCounter = data.u16le(10),
            sdCardStateCode = data[12].u8(),
            resultCode = data[0].u8(),
            rawPayloadHex = data.joinToString("") { "%02x".format(it.u8()) },
            reservedHex = data.copyOfRange(3, 9).joinToString("") { "%02x".format(it.u8()) },
        )
    }

    private fun parseGps(data: ByteArray): GpsTelemetryLite? {
        if (data.size < 13) {
            return null
        }
        val voltage = data.u16le(0) / 1000.0
        val remoteVoltage = data.u16le(2) / 100.0
        val longitudeDeg = data.i32le(4) / 1e7
        val latitudeDeg = data.i32le(8) / 1e7
        val satelliteCount = data[12].u8()
        val headingDeg = if (data.size > 14) data.u16le(13) / 100.0 else 0.0
        // horizontal distance from home (offset 15, int32le, /10). Used by NAV_CONTROLLER_OUTPUT.
        val distFromHomeM = if (data.size >= 19) abs(data.i32le(15) / 10.0) else 0.0
        val heightFromHomeM = if (data.size > 20) abs(data.i16le(19) / 10.0) else 0.0
        val horizSpeedMs = if (data.size > 22) data.u16le(21) / 10.0 else 0.0
        val vertSpeedMs = if (data.size > 24) data.i16le(23) / 10.0 else 0.0
        val batteryPct = if (data.size > 25) data[25].u8() else 0
        val altRaw = if (data.size > 51) data.i32le(48) else Int.MIN_VALUE
        val altitudeM = when {
            altRaw == Int.MIN_VALUE -> -1.0  // field not present in frame
            altRaw == 0 -> 0.0
            abs(altRaw / 1000.0) > 2000.0 -> -1.0  // invalid sensor reading
            else -> altRaw / 1000.0
        }
        val pitchDeg = if (data.size > 28) data.i16le(27) / 100.0 else 0.0
        val rollDeg = if (data.size > 30) data.i16le(29) / 100.0 else 0.0
        return GpsTelemetryLite(
            voltage = voltage,
            remoteVoltage = remoteVoltage,
            batteryPct = batteryPct,
            headingDeg = headingDeg,
            altitudeM = altitudeM,
            heightFromHomeM = heightFromHomeM,
            distFromHomeM = distFromHomeM,
            horizSpeedMs = horizSpeedMs,
            vertSpeedMs = vertSpeedMs,
            satelliteCount = satelliteCount,
            latitudeDeg = latitudeDeg,
            longitudeDeg = longitudeDeg,
            pitchDeg = pitchDeg,
            rollDeg = rollDeg,
        )
    }

    // Gimbal state (msg_id 526, 0x020E BE, 23B payload). Mirrors parser.py:GimbalState.
    // 3x int16 angles (deg*100), 3x float32 angular speeds (deg/s), uint16 error/status.
    private fun parseGimbalState(data: ByteArray): GimbalStateLite? {
        if (data.size < 20) {
            return null
        }
        return GimbalStateLite(
            roll = data.i16le(0) / 100.0,
            pitch = data.i16le(2) / 100.0,
            yaw = data.i16le(4) / 100.0,
            rollSpeed = data.f32le(6),
            pitchSpeed = data.f32le(10),
            yawSpeed = data.f32le(14),
            errorStatus = data.u16le(18),
        )
    }

    private fun parseGeo(data: ByteArray): GeoTelemetryLite? {
        if (data.size < 25) {
            return null
        }
        return GeoTelemetryLite(
            tofHeightM = if (data.size > 32) data.f32le(29).toDouble() else 0.0,
            compassX = if (data.size > 11) data.f32le(0) else 0f,
            compassY = if (data.size > 14) data.f32le(4) else 0f,
            compassZ = if (data.size > 17) data.f32le(8) else 0f,
            gyroX = if (data.size > 20) data.i16le(19) else 0,
            gyroY = if (data.size > 22) data.i16le(21) else 0,
            gyroZ = if (data.size > 24) data.i16le(23) else 0,
        )
    }

    // Battery data (msg_id 513, 0x0201 BE → key 0x0102, wire=16-20B).
    // Mirrors parser.py:BatteryData.parse. Cell voltages in centivolts.
    private fun parseBatteryData(data: ByteArray): BatteryDataLite? {
        if (data.size < 8) {
            return null
        }
        return BatteryDataLite(
            batteryType = data[0].u8(),
            cell1V = data.u16le(1) / 100.0,
            cell2V = data.u16le(3) / 100.0,
            cell3V = data.u16le(5) / 100.0,
            cell4V = data.u16le(7) / 100.0,
            temperatureC = if (data.size > 18) data.u16le(17) / 100.0 else 0.0,
            cycleCount = if (data.size > 20) data.u16le(19) else 0,
            currentMa = if (data.size > 22) abs(data.i16le(21)) else 0,
            remainTimeMin = if (data.size > 24) data.u16le(23) else 0,
            remainPct = if (data.size > 26) data.u16le(25) else 0,
        )
    }

    private fun parseHomePoint(data: ByteArray): HomePointLite? {
        if (data.size < 10) {
            return null
        }
        val longitudeDeg = data.i32le(0) / 1e7
        val latitudeDeg = data.i32le(4) / 1e7
        val syncFlag = data[8].u8()
        val initFlag = data[9].u8()
        val typeCode = if (data.size > 10) data[10].u8() else 0
        val takeoffLongitudeDeg = if (data.size >= 19) data.i32le(11) / 1e7 else null
        val takeoffLatitudeDeg = if (data.size >= 19) data.i32le(15) / 1e7 else null
        return HomePointLite(
            longitudeDeg = longitudeDeg,
            latitudeDeg = latitudeDeg,
            syncFlag = syncFlag,
            initFlag = initFlag,
            typeCode = typeCode,
            takeoffLongitudeDeg = takeoffLongitudeDeg,
            takeoffLatitudeDeg = takeoffLatitudeDeg,
        )
    }

    private fun parseNoFlyZone(data: ByteArray): NoFlyZoneLite? {
        if (data.size < 6) {
            return null
        }
        return NoFlyZoneLite(
            located = data.getOrNull(0)?.u8() == 1,
            restricted = data.getOrNull(1)?.u8() == 1,
            near = data.getOrNull(2)?.u8() == 1,
            statusCode = data.getOrNull(3)?.u8() ?: 0,
            distanceM = data.u16le(4),
        )
    }

    private fun parseRcBindResult(data: ByteArray): RcBindResultLite? {
        if (data.size < 3) {
            return null
        }
        return RcBindResultLite(
            typeCode = data[0].u8(),
            success = data[1].u8() != 0,
            bound = data[2].u8() != 0,
        )
    }

    private fun parseFpvStatus(data: ByteArray): FpvStatusLite? {
        if (data.isEmpty()) {
            return null
        }
        return FpvStatusLite(raw = data.copyOf())
    }

    private fun parseRCStickValues(data: ByteArray): RCStickValuesLite? {
        if (data.size < 12) {
            return null
        }
        val axes = intArrayOf(
            data.i16le(0),   // left_ud
            data.i16le(2),   // left_lr
            data.i16le(4),   // right_ud
            data.i16le(6),   // right_lr
            data.i16le(8),   // left_wheel
            data.i16le(10),  // right_wheel
        )
        // Mirror stream.py:95 storage gate. Only surface stick frames that carry
        // real RC input: at least one non-zero axis (has_signal) AND not all axes
        // pinned to the firmware-synthetic values 0/1000/-1000 (is_synthetic).
        // Without this, RC_CHANNELS would over-emit and — once rc_override is wired
        // into deriveVehicleState — Mode 1 (custom firmware) would be misreported as
        // Mode 2 (stock RC). See android/AGENTS.md "RC Stick Modes".
        val hasSignal = axes.any { it != 0 }
        val isSynthetic = axes.all { it == 0 || it == 1000 || it == -1000 }
        if (!hasSignal || isSynthetic) {
            return null
        }
        return RCStickValuesLite(
            leftUd = axes[0],
            leftLr = axes[1],
            rightUd = axes[2],
            rightLr = axes[3],
            leftWheel = axes[4],
            rightWheel = axes[5],
        )
    }

    private fun parseFlightRevLog(data: ByteArray): FlightRevLogLite? {
        // ESC RPM @0x1D5 (4×u16le), ESC current @0x1EB (4×u16le).
        // Need at least 0x1EB + 8 = 503 bytes for both fields.
        val escRpmOffset = 0x1D5
        val escCurrentOffset = 0x1EB
        if (data.size < escCurrentOffset + 8) {
            return null
        }
        val escRpm = listOf(
            data.u16le(escRpmOffset),
            data.u16le(escRpmOffset + 2),
            data.u16le(escRpmOffset + 4),
            data.u16le(escRpmOffset + 6),
        )
        val escCurrentA = listOf(
            data.u16le(escCurrentOffset) / 1000.0f,
            data.u16le(escCurrentOffset + 2) / 1000.0f,
            data.u16le(escCurrentOffset + 4) / 1000.0f,
            data.u16le(escCurrentOffset + 6) / 1000.0f,
        )
        return FlightRevLogLite(escRpm = escRpm, escCurrentA = escCurrentA)
    }

    // FPV debug/status family from the official app's w12 parser group:
    // - 0x1717 (5911): FpvRevDebug (includes videoRate and RC/flight link debug)
    // - 0x1719 (5913): FpvRevFreqParams (includes AP / 2G / 5G SNR metrics)
    private fun parseFpvLinkDebug(data: ByteArray): FpvLinkDebugLite? {
        if (data.isEmpty()) {
            return null
        }
        val status = data[0].u8()
        val isSuccess = status == 0
        val channelCount = data.getOrNull(25)?.u8()
        val tailOffset = channelCount?.let { 29 + (it * 8) }
        val mcs = if (tailOffset != null && data.size > tailOffset) data[tailOffset].u8() - 2 else null
        val mcsThroughput = if (tailOffset != null && data.size >= tailOffset + 5) data.u32be(tailOffset + 1) else null
        val devRfState = if (tailOffset != null && data.size > tailOffset + 5) data[tailOffset + 5].u8() == 1 else null
        val videoRate = if (tailOffset != null && data.size >= tailOffset + 8) data.u16be(tailOffset + 6) else null
        if (!isSuccess) {
            return FpvLinkDebugLite(
                isSuccess = false,
                channelCount = channelCount,
                mcs = mcs,
                mcsThroughput = mcsThroughput,
                devRfState = devRfState,
                videoRate = videoRate,
            )
        }
        if (data.size < 25) {
            return null
        }
        return FpvLinkDebugLite(
            isSuccess = true,
            remoterSnr = data.u16le(1),
            remoterLdpcErr = data.u16le(3),
            remoterLdpcNum = data.u16le(5),
            remoterGainA = data[7].u8(),
            remoterGainB = data[8].u8(),
            flightSnr = data.u16le(13),
            flightLdpcErr = data.u16le(15),
            flightLdpcNum = data.u16le(17),
            flightGainA = data[19].u8(),
            flightGainB = data[20].u8(),
            channelCount = channelCount,
            mcs = mcs,
            mcsThroughput = mcsThroughput,
            devRfState = devRfState,
            videoRate = videoRate,
        )
    }

    private fun parseFpvFreqParams(data: ByteArray): FpvFreqParamsLite? {
        if (data.size < 24) {
            return null
        }
        return FpvFreqParamsLite(
            result = data[0].u8(),
            currentFreq = data.u16le(1),
            currentMcs = data[3].u8() - 2,
            currentApSnrDb = snrDb(data.u16le(4), 36.0),
            currentBandwidth = data[6].u8(),
            availableBandCode = data[7].u8(),
            availableBandLabel = freqBandLabel(data[7].u8()),
            tx2gChanSnrDb = snrDb(data.u16le(8), 512.0),
            tx2gGainA = data[10].u8(),
            tx2gGainB = data[11].u8(),
            tx5gChanSnrDb = snrDb(data.u16le(12), 512.0),
            tx5gGainA = data[14].u8(),
            tx5gGainB = data[15].u8(),
            rx2gChanSnrDb = snrDb(data.u16le(16), 512.0),
            rx2gGainA = data[18].u8(),
            rx2gGainB = data[19].u8(),
            rx5gChanSnrDb = snrDb(data.u16le(20), 512.0),
            rx5gGainA = data[22].u8(),
            rx5gGainB = data[23].u8(),
        )
    }

    private fun freqBandLabel(code: Int): String = when (code) {
        1 -> "single"
        2 -> "dual"
        3 -> "tri"
        else -> "unknown($code)"
    }

    private fun snrDb(raw: Int, divisor: Double): Double {
        if (raw <= 0 || divisor <= 0.0) {
            return 0.0
        }
        return 10.0 * log10(raw / divisor)
    }

    private fun parseFlightState(data: ByteArray): FlightStateLite? {
        if (data.size < 26) {
            return null
        }
        val b2 = data[2].u8()
        val speedIdx = b2 and 0x03
        val attIdx = (b2 shr 3) and 0x03
        val speedMode = when (speedIdx) {
            0 -> "low"
            1 -> "medium"
            2 -> "high"
            else -> "unknown"
        }
        val attitudeMode = when (attIdx) {
            0 -> "attitude"
            1 -> "optical"
            2 -> "gps"
            else -> "unknown"
        }
        return FlightStateLite(
            unlocked = data.bit(0, 0),
            flying = data.bit(0, 1),
            gpsDataReceived = data.bit(0, 2),
            followMode = data.bit(0, 3),
            orbitMode = data.bit(0, 4),
            returningHome = data.bit(0, 6),
            landing = data.bit(0, 7),
            rcConnected = data.bit(1, 3),
            takingOff = data.bit(1, 4),
            emergencyStop = data.bit(1, 7),
            indoor = !data.bit(7, 6),
            attitudeMode = attitudeMode,
            speedMode = speedMode,
            waypointMode = data.bit(25, 6),
            cannotTakeoff = data.bit(11, 7),
            mpuError = data.bit(3, 0),
            baroError = data.bit(3, 1),
            gpsWeak = data.bit(3, 4),
            imuPreparing = data.bit(12, 0),
        )
    }

    private fun parseFlightSettingsResponse(data: ByteArray): FlightSettingsLite? {
        if (data.size < 18) {
            return null
        }
        return FlightSettingsLite(
            requestId = data.u16le(1),
            limitHeightM = data.u16le(4),
            limitDistanceM = data.u16le(6),
            returnHeightM = data.u16le(8),
            beginnerMode = data[10].u8() != 0,
            rockerMode = data[11].u8(),
            lostAction = data[12].u8(),
            speedMode = data[13].u8(),
            leftRockerVertical = data[14].u8(),
            leftRockerHorizontal = data[15].u8(),
            rightRockerVertical = data[16].u8(),
            rightRockerHorizontal = data[17].u8(),
        )
    }

    private fun parseWaypointHeadAck(data: ByteArray): WaypointHeadAckLite? {
        if (data.size < 1) {
            return null
        }
        val code = data[0].u8()
        return WaypointHeadAckLite(
            success = code == 0x00,
            errorCode = code,
        )
    }

    private fun parseWaypointDataAck(data: ByteArray): WaypointDataAckLite? {
        if (data.size < 2) {
            return null
        }
        val code = data[0].u8()
        var startIndex = data[1].u8()
        if (startIndex > 0) {
            startIndex -= 1
        }
        return WaypointDataAckLite(
            success = code == 0x00,
            startIndex = startIndex,
            errorCode = code,
        )
    }

    private fun parseWaypointTaskAck(data: ByteArray): WaypointTaskAckLite? {
        if (data.size < 14 || data[0].u8() != 0x1A) {
            return null
        }
        return WaypointTaskAckLite(
            seqId = data.u16le(1),
            ackStatus = data[3].u8(),
            isStart = data[4].u8() != 0,
            taskId = data.i64le(5),
            startIndex = data[13].u8(),
        )
    }

    private fun parseWaypointProgress(data: ByteArray): WaypointProgressLite? {
        if (data.size < 32) {
            return null
        }
        return WaypointProgressLite(
            routeId = data.i64le(0),
            wpIndex = data[8].u8(),
            wpProgress = data[9].u8(),
            wpHoverCounter = data[10].u8(),
            wpSum = data[11].u8(),
            currentTimeS = data.i32le(12),
            totalTimeS = data.i32le(16),
            currentDistanceM = data.i32le(20),
            totalDistanceM = data.i32le(24),
        )
    }

    private fun parseRemoteIdConfig(data: ByteArray): RemoteIdConfigLite? {
        val jsonStart = data.indexOfFirst { it.toInt().toChar() == '{' }
        if (jsonStart < 0) {
            return null
        }
        val json = data.copyOfRange(jsonStart, data.size).toString(Charsets.UTF_8)
        val regionList = Regex("\"region_list\"\\s*:\\s*\\[(.*)]", setOf(RegexOption.DOT_MATCHES_ALL))
            .find(json)
            ?.groupValues
            ?.getOrNull(1)
            ?: return null

        val objectRegex = Regex("\\{[^{}]*\\}")
        val entries = objectRegex.findAll(regionList).mapNotNull { match ->
            val item = match.value
            val regionCode = jsonStringField(item, "region_code")
            val registryId = jsonStringField(item, "registry_id")
            val operatorId = jsonStringField(item, "operator_id")
            val selfId = jsonStringField(item, "self_id")
            val ridType = jsonIntField(item, "rid_type") ?: 0
            if (regionCode == null && registryId == null && operatorId == null && selfId == null && ridType == 0) {
                null
            } else {
                RemoteIdEntryLite(
                    regionCode = regionCode.orEmpty(),
                    registryId = registryId.orEmpty(),
                    operatorId = operatorId.orEmpty(),
                    selfId = selfId.orEmpty(),
                    ridType = ridType,
                )
            }
        }.toList()
        return if (entries.isEmpty()) null else RemoteIdConfigLite(entries = entries)
    }

    private fun jsonStringField(json: String, name: String): String? =
        Regex("\"${Regex.escape(name)}\"\\s*:\\s*\"([^\"]*)\"")
            .find(json)
            ?.groupValues
            ?.getOrNull(1)

    private fun jsonIntField(json: String, name: String): Int? =
        Regex("\"${Regex.escape(name)}\"\\s*:\\s*(-?\\d+)")
            .find(json)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()

    private fun Byte.u8(): Int = toInt() and 0xFF

    private fun ByteArray.u16be(offset: Int): Int {
        if (offset + 1 >= size) return 0
        return (this[offset].u8() shl 8) or this[offset + 1].u8()
    }

    private fun ByteArray.u32be(offset: Int): Int {
        if (offset + 3 >= size) return 0
        return (this[offset].u8() shl 24) or
            (this[offset + 1].u8() shl 16) or
            (this[offset + 2].u8() shl 8) or
            this[offset + 3].u8()
    }

    private fun ByteArray.u16le(offset: Int): Int {
        if (offset + 1 >= size) return 0
        return this[offset].u8() or (this[offset + 1].u8() shl 8)
    }

    private fun ByteArray.i16le(offset: Int): Int {
        if (offset + 1 >= size) return 0
        return (this[offset].u8() or (this[offset + 1].u8() shl 8)).toShort().toInt()
    }

    private fun ByteArray.i32le(offset: Int): Int {
        if (offset + 3 >= size) return 0
        return this[offset].u8() or
            (this[offset + 1].u8() shl 8) or
            (this[offset + 2].u8() shl 16) or
            (this[offset + 3].toInt() shl 24)
    }

    private fun ByteArray.i64le(offset: Int): Long {
        if (offset + 7 >= size) return 0L
        return this[offset].u8().toLong() or
            (this[offset + 1].u8().toLong() shl 8) or
            (this[offset + 2].u8().toLong() shl 16) or
            (this[offset + 3].u8().toLong() shl 24) or
            (this[offset + 4].u8().toLong() shl 32) or
            (this[offset + 5].u8().toLong() shl 40) or
            (this[offset + 6].u8().toLong() shl 48) or
            (this[offset + 7].toLong() shl 56)
    }

    private fun ByteArray.f32le(offset: Int): Float {
        if (offset + 3 >= size) return 0f
        return Float.fromBits(i32le(offset))
    }

    private fun ByteArray.bit(byteIndex: Int, bitIndex: Int): Boolean {
        if (byteIndex >= size) return false
        return ((this[byteIndex].u8() shr bitIndex) and 1) == 1
    }
}
