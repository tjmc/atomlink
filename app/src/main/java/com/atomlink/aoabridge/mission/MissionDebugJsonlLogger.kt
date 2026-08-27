package com.atomlink.aoabridge.mission

import android.util.Log
import com.atomlink.aoabridge.telemetry.CameraModeStatusLite
import com.atomlink.aoabridge.telemetry.EmptyMarkerLite
import com.atomlink.aoabridge.telemetry.FlightSettingsLite
import com.atomlink.aoabridge.telemetry.FpvFreqParamsLite
import com.atomlink.aoabridge.telemetry.FpvLinkDebugLite
import com.atomlink.aoabridge.telemetry.FpvStatusLite
import com.atomlink.aoabridge.telemetry.HomePointLite
import com.atomlink.aoabridge.telemetry.NoFlyZoneLite
import com.atomlink.aoabridge.telemetry.RcBindResultLite
import com.atomlink.aoabridge.telemetry.RemoteIdConfigLite
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.atomlink.aoabridge.telemetry.WaypointDataAckLite
import com.atomlink.aoabridge.telemetry.WaypointHeadAckLite
import com.atomlink.aoabridge.telemetry.WaypointProgressLite
import com.atomlink.aoabridge.telemetry.WaypointTaskAckLite
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MissionDebugJsonlLogger(baseDir: File) {
    companion object {
        private const val TAG = "MissionJsonl"
    }

    private val lock = Any()
    val path: File
    private var writer: BufferedWriter? = null

    private var lastTaskAck: WaypointTaskAckLite? = null
    private var lastProgress: WaypointProgressLite? = null
    private var lastFlightSettings: FlightSettingsLite? = null
    private var lastRemoteIdConfig: RemoteIdConfigLite? = null
    private var lastHomePoint: HomePointLite? = null
    private var lastNoFlyZone: NoFlyZoneLite? = null
    private var lastRcBindResult: RcBindResultLite? = null
    private var lastFpvStatus: FpvStatusLite? = null
    private var lastEmptyMarker: EmptyMarkerLite? = null
    private var lastFpvLinkDebug: FpvLinkDebugLite? = null
    private var lastFpvFreqParams: FpvFreqParamsLite? = null
    private var lastCameraModeStatus: CameraModeStatusLite? = null

    init {
        val logDir = File(baseDir, "logs")
        logDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        path = File(logDir, "mission-$stamp.jsonl")
        writer = path.outputStream().bufferedWriter()
        safeLogInfo("Writing mission JSONL to $path")
    }

    fun logTx(frame: ByteArray, source: String = "mission") {
        val parsed = parseKFrame(frame)
        val record = linkedMapOf<String, Any?>(
            "ts" to (System.currentTimeMillis() / 1000.0),
            "dir" to "out",
            "event" to describeTxEvent(parsed),
            "source" to source,
            "cmd" to parsed?.cmd,
            "sub" to parsed?.sub,
            "length" to parsed?.length,
            "checksum" to parsed?.checksum,
            "payload_hex" to parsed?.payloadHex,
            "frame_hex" to frame.toHex(),
        )
        writeRecord(record)
    }

    fun onSnapshot(snapshot: TelemetrySnapshotLite) {
        snapshot.waypointHeadAck?.let {
            // Always log every ACK — dedup silently drops ACKs across
            // upload sessions where structurally-equal values re-appear.
            writeInboundRecord(
                event = "waypoint_head_ack",
                fields = linkedMapOf(
                    "success" to it.success,
                    "error_code" to it.errorCode,
                ),
            )
        }
        snapshot.waypointDataAck?.let {
            writeInboundRecord(
                event = "waypoint_data_ack",
                fields = linkedMapOf(
                    "success" to it.success,
                    "start_index" to it.startIndex,
                    "error_code" to it.errorCode,
                ),
            )
        }
        snapshot.waypointTaskAck?.let {
            if (it != lastTaskAck) {
                lastTaskAck = it
                writeInboundRecord(
                    event = "waypoint_task_ack",
                    fields = linkedMapOf(
                        "is_start" to it.isStart,
                        "task_id" to it.taskId,
                        "start_index" to it.startIndex,
                        "ack_status" to it.ackStatus,
                        "seq_id" to it.seqId,
                    ),
                )
            }
        }
        snapshot.waypointProgress?.let {
            if (it != lastProgress) {
                lastProgress = it
                writeInboundRecord(
                    event = "waypoint_progress",
                    fields = progressFields(it),
                )
            }
        }
        snapshot.flightSettings?.let {
            if (it != lastFlightSettings) {
                lastFlightSettings = it
                writeInboundRecord(
                    event = "flight_settings_readback",
                    fields = linkedMapOf(
                        "request_id" to it.requestId,
                        "limit_height_m" to it.limitHeightM,
                        "limit_distance_m" to it.limitDistanceM,
                        "return_height_m" to it.returnHeightM,
                        "beginner_mode" to it.beginnerMode,
                        "rocker_mode" to it.rockerMode,
                        "lost_action" to it.lostAction,
                        "speed_mode" to it.speedMode,
                    ),
                )
            }
        }
        snapshot.remoteIdConfig?.let {
            if (it != lastRemoteIdConfig) {
                lastRemoteIdConfig = it
                writeInboundRecord(
                    event = "remote_id_read_rx",
                    fields = remoteIdFields(it),
                )
            }
        }
        snapshot.homePoint?.let {
            if (it != lastHomePoint) {
                lastHomePoint = it
                writeInboundRecord(
                    event = "home_point",
                    fields = linkedMapOf(
                        "longitude_deg" to it.longitudeDeg,
                        "latitude_deg" to it.latitudeDeg,
                        "sync_flag" to it.syncFlag,
                        "init_flag" to it.initFlag,
                        "type_code" to it.typeCode,
                        "takeoff_longitude_deg" to it.takeoffLongitudeDeg,
                        "takeoff_latitude_deg" to it.takeoffLatitudeDeg,
                    ),
                )
            }
        }
        snapshot.noFlyZone?.let {
            if (it != lastNoFlyZone) {
                lastNoFlyZone = it
                writeInboundRecord(
                    event = "no_fly_zone",
                    fields = linkedMapOf(
                        "located" to it.located,
                        "restricted" to it.restricted,
                        "near" to it.near,
                        "status_code" to it.statusCode,
                        "distance_m" to it.distanceM,
                    ),
                )
            }
        }
        snapshot.rcBindResult?.let {
            if (it != lastRcBindResult) {
                lastRcBindResult = it
                writeInboundRecord(
                    event = "rc_bind_result",
                    fields = linkedMapOf(
                        "type_code" to it.typeCode,
                        "success" to it.success,
                        "bound" to it.bound,
                    ),
                )
            }
        }
        snapshot.fpvStatus?.let {
            if (it != lastFpvStatus) {
                lastFpvStatus = it
                writeInboundRecord(
                    event = "fpv_status",
                    fields = linkedMapOf(
                        "payload_len" to it.raw.size,
                        "payload_hex" to it.raw.toHex(),
                    ),
                )
            }
        }
        snapshot.emptyMarker?.let {
            if (it != lastEmptyMarker) {
                lastEmptyMarker = it
                writeInboundRecord(
                    event = "empty_marker",
                    fields = linkedMapOf("present" to it.present),
                )
            }
        }
        snapshot.fpvLinkDebug?.let {
            if (it != lastFpvLinkDebug) {
                lastFpvLinkDebug = it
                writeInboundRecord(
                    event = "fpv_link_debug",
                    fields = linkedMapOf(
                        "is_success" to it.isSuccess,
                        "remoter_snr" to it.remoterSnr,
                        "remoter_ldpc_err" to it.remoterLdpcErr,
                        "remoter_ldpc_num" to it.remoterLdpcNum,
                        "remoter_gain_a" to it.remoterGainA,
                        "remoter_gain_b" to it.remoterGainB,
                        "flight_snr" to it.flightSnr,
                        "flight_ldpc_err" to it.flightLdpcErr,
                        "flight_ldpc_num" to it.flightLdpcNum,
                        "flight_gain_a" to it.flightGainA,
                        "flight_gain_b" to it.flightGainB,
                        "channel_count" to it.channelCount,
                        "mcs" to it.mcs,
                        "mcs_throughput" to it.mcsThroughput,
                        "dev_rf_state" to it.devRfState,
                        "video_rate" to it.videoRate,
                    ),
                )
            }
        }
        snapshot.fpvFreqParams?.let {
            if (it != lastFpvFreqParams) {
                lastFpvFreqParams = it
                writeInboundRecord(
                    event = "fpv_freq_params",
                    fields = linkedMapOf(
                        "result" to it.result,
                        "current_freq" to it.currentFreq,
                        "current_mcs" to it.currentMcs,
                        "current_ap_snr_db" to it.currentApSnrDb,
                        "current_bandwidth" to it.currentBandwidth,
                        "available_band_code" to it.availableBandCode,
                        "available_band_label" to it.availableBandLabel,
                        "tx_2g_chan_snr_db" to it.tx2gChanSnrDb,
                        "tx_2g_gain_a" to it.tx2gGainA,
                        "tx_2g_gain_b" to it.tx2gGainB,
                        "tx_5g_chan_snr_db" to it.tx5gChanSnrDb,
                        "tx_5g_gain_a" to it.tx5gGainA,
                        "tx_5g_gain_b" to it.tx5gGainB,
                        "rx_2g_chan_snr_db" to it.rx2gChanSnrDb,
                        "rx_2g_gain_a" to it.rx2gGainA,
                        "rx_2g_gain_b" to it.rx2gGainB,
                        "rx_5g_chan_snr_db" to it.rx5gChanSnrDb,
                        "rx_5g_gain_a" to it.rx5gGainA,
                        "rx_5g_gain_b" to it.rx5gGainB,
                    ),
                )
            }
        }
        snapshot.cameraModeStatus?.let {
            if (it != lastCameraModeStatus) {
                lastCameraModeStatus = it
                writeInboundRecord(
                    event = "camera_mode_status",
                    fields = linkedMapOf(
                        "result" to it.resultCode,
                        "work_mode" to it.workModeCode,
                        "work_mode_label" to it.workModeLabel(),
                        "sub_mode" to it.subModeCode,
                        "capture_state" to it.captureStateLabel(),
                        "active" to it.active,
                        "operation_counter" to it.operationCounter,
                        "sd_card_state" to it.sdCardStateCode,
                        "reserved_hex" to it.reservedHex,
                        "raw_payload_hex" to it.rawPayloadHex,
                    ),
                )
            }
        }
    }

    fun logMissionStartConfirmed(
        missionId: Long,
        startIndex: Int,
        source: String,
        fields: Map<String, Any?> = emptyMap(),
    ) {
        writeLifecycleRecord(
            event = "mission_start_confirmed",
            missionId = missionId,
            startIndex = startIndex,
            source = source,
            fields = fields,
        )
    }

    fun logMissionStartFailed(
        missionId: Long,
        startIndex: Int,
        source: String,
        error: String,
        fields: Map<String, Any?> = emptyMap(),
    ) {
        val fullFields = linkedMapOf<String, Any?>("error" to error)
        fullFields.putAll(fields)
        writeLifecycleRecord(
            event = "mission_start_failed",
            missionId = missionId,
            startIndex = startIndex,
            source = source,
            fields = fullFields,
        )
    }

    fun logMissionCompletion(
        progress: WaypointProgressLite,
        source: String,
    ) {
        writeLifecycleRecord(
            event = "mission_complete_confirmed",
            missionId = progress.routeId,
            startIndex = progress.wpIndex,
            source = source,
            fields = progressFields(progress),
        )
    }

    fun logInternalEvent(
        event: String,
        source: String,
        fields: Map<String, Any?> = emptyMap(),
    ) {
        writeRecord(
            linkedMapOf(
                "ts" to (System.currentTimeMillis() / 1000.0),
                "dir" to "internal",
                "event" to event,
                "source" to source,
                "fields" to fields,
            )
        )
    }

    fun close() {
        synchronized(lock) {
            writer?.close()
            writer = null
        }
    }

    private fun describeTxEvent(frame: ParsedKFrame?): String = when {
        frame == null -> "raw_frame"
        frame.cmd == WaypointProtocol.CMD_MEDIA && frame.sub == WaypointProtocol.SUB_WAYPOINT_HEAD -> "waypoint_head_tx"
        frame.cmd == WaypointProtocol.CMD_MEDIA && frame.sub == WaypointProtocol.SUB_WAYPOINT_DATA -> "waypoint_data_tx"
        frame.cmd == WaypointProtocol.CMD_MEDIA && frame.sub == WaypointProtocol.SUB_WAYPOINT_CLEAR -> "waypoint_clear_tx"
        frame.cmd == WaypointProtocol.CMD_FLIGHT_CTRL && frame.sub == WaypointProtocol.SUB_WAYPOINT_TASK -> if (frame.payloadBytes.getOrNull(2) == 1.toByte()) "waypoint_task_start_tx" else "waypoint_task_stop_tx"
        frame.cmd == WaypointProtocol.CMD_MEDIA && frame.sub == 0x6E -> "remote_id_write_tx"
        frame.cmd == WaypointProtocol.CMD_MEDIA && frame.sub == 0x73 -> "remote_id_read_tx"
        frame.cmd == WaypointProtocol.CMD_MEDIA && frame.sub == WaypointProtocol.SUB_PRO_PARAMS -> describeCameraProEvent(frame.payloadBytes)
        frame.cmd == WaypointProtocol.CMD_MEDIA && frame.sub == WaypointProtocol.SUB_RECORD_VIDEO -> when (frame.payloadBytes.firstOrNull()) {
            null -> "record_toggle_tx"
            0x01.toByte() -> "record_start_tx"
            else -> "record_stop_tx"
        }
        frame.cmd == WaypointProtocol.CMD_MEDIA && frame.sub == WaypointProtocol.SUB_TAKE_PHOTO -> "take_photo_tx"
        frame.cmd == WaypointProtocol.CMD_MEDIA && frame.sub == WaypointProtocol.SUB_RC_PHOTO_KEY -> "remote_photo_key_tx"
        else -> "kframe_tx"
    }

    private fun describeCameraProEvent(payload: ByteArray): String {
        val mode = payload.getOrNull(0)?.toInt()?.and(0xFF)
        val subMode = payload.getOrNull(1)?.toInt()?.and(0xFF)
        return when {
            mode == WaypointProtocol.CAML_MODE_PHOTO && subMode == WaypointProtocol.CAML_SUB_LAPSE -> "camera_trigger_enable_tx"
            mode == WaypointProtocol.CAML_MODE_PHOTO && subMode == WaypointProtocol.CAML_SUB_SINGLE -> "camera_trigger_disable_tx"
            else -> "camera_pro_params_tx"
        }
    }

    private fun parseKFrame(frame: ByteArray): ParsedKFrame? {
        if (frame.size < 8) return null
        if (frame[0] != 0xFF.toByte() || frame[1] != 0xFD.toByte()) return null
        val length = u16le(frame, 2)
        val cmd = u16le(frame, 4)
        val checksum = frame.last().toInt() and 0xFF
        val sub = frame[6].toInt() and 0xFF
        val payloadBytes = if (frame.size > 8) frame.copyOfRange(7, frame.size - 1) else byteArrayOf()
        return ParsedKFrame(
            length = length,
            cmd = cmd,
            sub = sub,
            checksum = checksum,
            payloadBytes = payloadBytes,
            payloadHex = payloadBytes.toHex(),
        )
    }

    private fun u16le(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    private fun progressFields(progress: WaypointProgressLite): LinkedHashMap<String, Any?> = linkedMapOf(
        "route_id" to progress.routeId,
        "wp_index" to progress.wpIndex,
        "wp_progress" to progress.wpProgress,
        "wp_hover_counter" to progress.wpHoverCounter,
        "wp_sum" to progress.wpSum,
        "current_time_s" to progress.currentTimeS,
        "total_time_s" to progress.totalTimeS,
        "current_distance_m" to progress.currentDistanceM,
        "total_distance_m" to progress.totalDistanceM,
    )

    private fun remoteIdFields(config: RemoteIdConfigLite): LinkedHashMap<String, Any?> = linkedMapOf(
        "entries" to config.entries.map {
            linkedMapOf(
                "region_code" to it.regionCode,
                "registry_id" to it.registryId,
                "operator_id" to it.operatorId,
                "self_id" to it.selfId,
                "rid_type" to it.ridType,
            )
        },
    )

    private fun writeInboundRecord(event: String, fields: Map<String, Any?>) {
        writeRecord(
            linkedMapOf(
                "ts" to (System.currentTimeMillis() / 1000.0),
                "dir" to "in",
                "event" to event,
                "fields" to fields,
            )
        )
    }

    private fun writeLifecycleRecord(
        event: String,
        missionId: Long,
        startIndex: Int,
        source: String,
        fields: Map<String, Any?>,
    ) {
        writeRecord(
            linkedMapOf(
                "ts" to (System.currentTimeMillis() / 1000.0),
                "dir" to "internal",
                "event" to event,
                "mission_id" to missionId,
                "start_index" to startIndex,
                "source" to source,
                "fields" to fields,
            )
        )
    }

    private fun writeRecord(record: Map<String, Any?>) {
        synchronized(lock) {
            val out = writer ?: return
            out.write(toJson(record))
            out.newLine()
            out.flush()
        }
    }

    private fun safeLogInfo(message: String) {
        try {
            Log.i(TAG, message)
        } catch (_: Throwable) {
        }
    }

    private data class ParsedKFrame(
        val length: Int,
        val cmd: Int,
        val sub: Int,
        val checksum: Int,
        val payloadBytes: ByteArray,
        val payloadHex: String,
    )

    private fun ByteArray.toHex(): String = joinToString(separator = "") { "%02x".format(it.toInt() and 0xFF) }

    private fun toJson(value: Any?): String = buildString {
        appendJsonValue(this, value)
    }

    private fun appendJsonValue(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is Boolean, is Byte, is Short, is Int, is Long, is Float, is Double -> out.append(value.toString())
            is String -> appendJsonString(out, value)
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((key, entryValue) in value) {
                    if (key !is String) continue
                    if (!first) out.append(',')
                    first = false
                    appendJsonString(out, key)
                    out.append(':')
                    appendJsonValue(out, entryValue)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (entryValue in value) {
                    if (!first) out.append(',')
                    first = false
                    appendJsonValue(out, entryValue)
                }
                out.append(']')
            }
            else -> appendJsonString(out, value.toString())
        }
    }

    private fun appendJsonString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> out.append("\\\\")
                '"' -> out.append("\\\"")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        out.append("\\u%04x".format(ch.code))
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        out.append('"')
    }
}
