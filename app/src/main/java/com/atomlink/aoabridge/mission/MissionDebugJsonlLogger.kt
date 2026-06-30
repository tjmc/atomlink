package com.atomlink.aoabridge.mission

import android.util.Log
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

    private var lastHeadAck: WaypointHeadAckLite? = null
    private var lastDataAck: WaypointDataAckLite? = null
    private var lastTaskAck: WaypointTaskAckLite? = null
    private var lastProgress: WaypointProgressLite? = null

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
            if (it != lastHeadAck) {
                lastHeadAck = it
                writeRecord(
                    linkedMapOf(
                        "ts" to (System.currentTimeMillis() / 1000.0),
                        "dir" to "in",
                        "event" to "waypoint_head_ack",
                        "fields" to linkedMapOf(
                            "success" to it.success,
                            "error_code" to it.errorCode,
                        ),
                    )
                )
            }
        }
        snapshot.waypointDataAck?.let {
            if (it != lastDataAck) {
                lastDataAck = it
                writeRecord(
                    linkedMapOf(
                        "ts" to (System.currentTimeMillis() / 1000.0),
                        "dir" to "in",
                        "event" to "waypoint_data_ack",
                        "fields" to linkedMapOf(
                            "success" to it.success,
                            "start_index" to it.startIndex,
                            "error_code" to it.errorCode,
                        ),
                    )
                )
            }
        }
        snapshot.waypointTaskAck?.let {
            if (it != lastTaskAck) {
                lastTaskAck = it
                writeRecord(
                    linkedMapOf(
                        "ts" to (System.currentTimeMillis() / 1000.0),
                        "dir" to "in",
                        "event" to "waypoint_task_ack",
                        "fields" to linkedMapOf(
                            "is_start" to it.isStart,
                            "task_id" to it.taskId,
                            "start_index" to it.startIndex,
                            "ack_status" to it.ackStatus,
                            "seq_id" to it.seqId,
                        ),
                    )
                )
            }
        }
        snapshot.waypointProgress?.let {
            if (it != lastProgress) {
                lastProgress = it
                writeRecord(
                    linkedMapOf(
                        "ts" to (System.currentTimeMillis() / 1000.0),
                        "dir" to "in",
                        "event" to "waypoint_progress",
                        "fields" to linkedMapOf(
                            "route_id" to it.routeId,
                            "wp_index" to it.wpIndex,
                            "wp_progress" to it.wpProgress,
                            "wp_hover_counter" to it.wpHoverCounter,
                            "wp_sum" to it.wpSum,
                            "current_time_s" to it.currentTimeS,
                            "total_time_s" to it.totalTimeS,
                            "current_distance_m" to it.currentDistanceM,
                            "total_distance_m" to it.totalDistanceM,
                        ),
                    )
                )
            }
        }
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
        frame.cmd == WaypointProtocol.CMD_MEDIA && frame.sub == WaypointProtocol.SUB_PRO_PARAMS -> describeCameraProEvent(frame.payloadBytes)
        frame.cmd == WaypointProtocol.CMD_MEDIA && frame.sub == WaypointProtocol.SUB_RECORD_VIDEO -> if (frame.payloadBytes.firstOrNull() == 0x01.toByte()) "record_start_tx" else "record_stop_tx"
        frame.cmd == WaypointProtocol.CMD_MEDIA && frame.sub == WaypointProtocol.SUB_TAKE_PHOTO -> "take_photo_tx"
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
