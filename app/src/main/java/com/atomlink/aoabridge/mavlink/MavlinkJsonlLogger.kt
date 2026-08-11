package com.atomlink.aoabridge.mavlink

import android.util.Log
import com.divpundir.mavlink.api.MavEnumValue
import com.divpundir.mavlink.api.MavFrame
import com.divpundir.mavlink.api.MavMessage
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MavlinkJsonlLogger(baseDir: File) {
    companion object {
        private const val TAG = "MavlinkJsonl"
    }

    private val lock = Any()
    val path: File
    private var writer: BufferedWriter? = null

    init {
        val logDir = File(baseDir, "logs")
        logDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        path = File(logDir, "mavlink-$stamp.jsonl")
        writer = path.outputStream().bufferedWriter()
        safeLogInfo("Writing MAVLink JSONL to $path")
    }

    fun logInbound(frame: MavFrame<out MavMessage<*>>) {
        writeRecord(
            direction = "in",
            srcSystem = frame.systemId.toInt(),
            srcComponent = frame.componentId.toInt(),
            message = frame.message,
            sequence = frame.sequence.toInt(),
            checksum = frame.checksum.toInt(),
        )
    }

    fun logOutbound(systemId: UByte, componentId: UByte, message: MavMessage<*>) {
        writeRecord(
            direction = "out",
            srcSystem = systemId.toInt(),
            srcComponent = componentId.toInt(),
            message = message,
        )
    }

    /**
     * Emit a single `mavlink_command_dispatched` record summarizing the
     * inbound frame, whether the builtin layer consumed it, and every
     * COMMAND_ACK / MISSION_ACK / Potensic frame emitted during dispatch.
     *
     * Schema:
     * atom_docs/docs/plans/2026-08-11-mavlink-dispatch-trace-and-analyzer.md.
     */
    internal fun logDispatch(trace: DispatchTrace) {
        val inbound = linkedMapOf<String, Any?>(
            "type" to trace.messageType,
            "msg_id" to trace.msgId,
            "cmd" to trace.cmd,
            "cmd_name" to trace.cmdName,
            "target_sys" to trace.targetSystem,
            "target_comp" to trace.targetComponent,
            "src_sys" to trace.srcSystem,
            "src_comp" to trace.srcComponent,
            "seq" to trace.sequence,
        )
        val record = linkedMapOf<String, Any?>(
            "event" to "mavlink_command_dispatched",
            "ts" to trace.tsSeconds,
            "in" to inbound,
            "consumed_by_builtin" to trace.consumedByBuiltin,
            "acks" to trace.commandAcks.map {
                linkedMapOf<String, Any?>(
                    "cmd" to it.cmd,
                    "cmd_name" to it.cmdName,
                    "result" to it.result,
                    "src_comp" to it.srcComponent,
                )
            },
            "mission_acks" to trace.missionAcks.map {
                linkedMapOf<String, Any?>(
                    "result" to it.result,
                    "mission_type" to it.missionType,
                    "src_comp" to it.srcComponent,
                )
            },
            "potensic_frames" to trace.potensicFrames.toList(),
        )

        synchronized(lock) {
            val out = writer ?: return
            out.write(toJson(record))
            out.newLine()
            out.flush()
        }
    }

    fun close() {
        synchronized(lock) {
            writer?.close()
            writer = null
        }
    }

    private fun writeRecord(
        direction: String,
        srcSystem: Int,
        srcComponent: Int,
        message: MavMessage<*>,
        sequence: Int? = null,
        checksum: Int? = null,
    ) {
        val fields = extractFields(message)
        val record = linkedMapOf<String, Any?>(
            "ts" to (System.currentTimeMillis() / 1000.0),
            "dir" to direction,
            "type" to message.javaClass.simpleName,
            "msg_id" to extractMessageId(message),
            "src" to "$srcSystem:$srcComponent",
            "tgt" to extractTarget(message),
            "fields" to fields,
            "payload_hex" to serializePayloadHex(message),
            "summary" to message.toString(),
        )
        if (sequence != null) {
            record["seq"] = sequence
        }
        if (checksum != null) {
            record["checksum"] = checksum
        }

        synchronized(lock) {
            val out = writer ?: return
            out.write(toJson(record))
            out.newLine()
            out.flush()
        }
    }

    private fun extractMessageId(message: MavMessage<*>): Long? {
        return try {
            val companion = message.instanceCompanion
            val method = companion.javaClass.methods.firstOrNull {
                it.parameterCount == 0 && it.name.startsWith("getId")
            } ?: return null
            val value = method.invoke(companion)
            when (value) {
                is Int -> value.toUInt().toLong()
                is Long -> value.toULong().toLong()
                else -> value?.toString()?.toLongOrNull()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractTarget(message: MavMessage<*>): String {
        val targetSystem = findZeroArgGetter(message, "getTargetSystem")
        val targetComponent = findZeroArgGetter(message, "getTargetComponent")
        val sys = invokeUnsignedInt(message, targetSystem)
        val comp = invokeUnsignedInt(message, targetComponent)
        return if (sys != null && comp != null) "$sys:$comp" else "-"
    }

    private fun findZeroArgGetter(message: MavMessage<*>, prefix: String) =
        message.javaClass.methods.firstOrNull { it.parameterCount == 0 && it.name.startsWith(prefix) }

    private fun invokeUnsignedInt(message: MavMessage<*>, method: java.lang.reflect.Method?): Int? {
        if (method == null) {
            return null
        }
        return try {
            when (val value = method.invoke(message)) {
                is Byte -> if (method.name.contains('-')) value.toUByte().toInt() else value.toInt()
                is Short -> if (method.name.contains('-')) value.toUShort().toInt() else value.toInt()
                is Int -> if (method.name.contains('-')) value.toUInt().toInt() else value
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractFields(message: MavMessage<*>): Map<String, Any?> {
        val fields = linkedMapOf<String, Any?>()
        for (method in message.javaClass.methods.sortedBy { it.name }) {
            if (method.parameterCount != 0) continue
            if (!method.name.startsWith("get") && !method.name.startsWith("is")) continue
            if (method.name == "getClass" || method.name == "getInstanceCompanion") continue

            val key = normalizeGetterName(method.name) ?: continue
            try {
                val raw = method.invoke(message)
                fields[key] = coerceValue(raw, unsigned = method.name.contains('-'))
            } catch (_: Exception) {
                fields[key] = null
            }
        }
        return fields
    }

    private fun normalizeGetterName(name: String): String? {
        val base = when {
            name.startsWith("get") -> name.removePrefix("get")
            name.startsWith("is") -> name.removePrefix("is")
            else -> return null
        }.substringBefore('-').substringBefore('$')

        if (base.isEmpty()) {
            return null
        }
        return base.substring(0, 1).lowercase(Locale.US) + base.substring(1)
    }

    private fun coerceValue(value: Any?, unsigned: Boolean = false): Any? = when (value) {
        null -> null
        is Boolean -> value
        is Byte -> if (unsigned) value.toUByte().toInt() else value.toInt()
        is Short -> if (unsigned) value.toUShort().toInt() else value.toInt()
        is Int -> if (unsigned) value.toUInt().toLong() else value
        is Long -> if (unsigned) value.toULong().toString() else value
        is Float -> if (value.isFinite()) value else null
        is Double -> if (value.isFinite()) value else null
        is String -> value
        is ByteArray -> value.toHex()
        is MavEnumValue<*> -> linkedMapOf(
            "entry" to ((value.entry as? Enum<*>)?.name ?: value.entry?.toString()),
            "raw_value" to value.value.toString(),
        )
        is Enum<*> -> value.name
        is Iterable<*> -> value.map { coerceValue(it) }
        is Array<*> -> value.map { coerceValue(it) }
        else -> value.toString()
    }

    private fun serializePayloadHex(message: MavMessage<*>): String? = try {
        message.serializeV2().toHex()
    } catch (_: Exception) {
        null
    }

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

    private fun safeLogInfo(message: String) {
        try {
            Log.i(TAG, message)
        } catch (_: Throwable) {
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
