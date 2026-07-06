package com.atomlink.aoabridge

import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Logs every non-video AoA frame with timestamp, direction, type, and hex payload.
 *
 * Placed at the USB read boundary so frames are captured before any parsing or
 * filtering — clean bytes, no strace reassembly artifacts.
 *
 * Video frames (AoA type 0x06) are excluded by the caller to avoid logging
 * megabytes of H.264/H.265 chunks.
 */
class AoARawFrameJsonlLogger(baseDir: File) {
    companion object {
        private const val TAG = "AoARawJsonl"

        // High-frequency types get sampled to keep file size manageable.
        // Log 1 out of every N frames for these types.
        private val SAMPLE_RATES: Map<Int, Int> = mapOf(
            // Flight telemetry — high-rate drone → RC telemetry
            0x21 to 10,
            // Camera debug — media status pings
            0x05 to 10,
            // RC state — periodic RC status
            0x41 to 10,
            // Control — stick/heartbeat traffic
            0x14 to 10,
        )
    }

    private val lock = Any()
    val path: File
    private var writer: BufferedWriter? = null
    private var frameCount = 0L
    private var loggedCount = 0L

    init {
        val logDir = File(baseDir, "logs")
        logDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        path = File(logDir, "aoa-raw-$stamp.jsonl")
        writer = path.outputStream().bufferedWriter()
        safeLogInfo("Writing AoA raw JSONL to $path")
    }

    /**
     * Log an inbound (RX: drone/RC → phone) AoA frame.
     *
     * @param aoaType AoA channel type (e.g. 0x21 for flight_telemetry)
     * @param payload frame payload bytes (excluding AoA header)
     */
    fun logRx(aoaType: Int, payload: ByteArray) {
        if (shouldSample(aoaType)) return
        writeRecord(direction = "rx", aoaType = aoaType, payload = payload)
    }

    /**
     * Log an outbound (TX: phone → drone/RC) AoA frame.
     *
     * @param rawFrame complete AoA-wrapped frame (header + payload)
     */
    fun logTx(rawFrame: ByteArray) {
        // TX frames are already small (commands, heartbeats), log all.
        val aoaType = if (rawFrame.size >= 8) rawFrame[7].toInt() and 0xFF else null
        writeRecord(direction = "tx", aoaType = aoaType, rawFrame = rawFrame)
    }

    fun close() {
        synchronized(lock) {
            writer?.close()
            writer = null
            safeLogInfo("Closed AoA raw logger: $loggedCount/$frameCount frames written to $path")
        }
    }

    private fun shouldSample(aoaType: Int): Boolean {
        frameCount++
        val rate = SAMPLE_RATES[aoaType] ?: return false
        return (frameCount % rate) != 0L
    }

    private fun writeRecord(
        direction: String,
        aoaType: Int?,
        payload: ByteArray? = null,
        rawFrame: ByteArray? = null,
    ) {
        val data = payload ?: rawFrame?.let {
            // Extract payload from AoA header (16 bytes)
            if (it.size > 16) it.copyOfRange(16, it.size) else it
        } ?: byteArrayOf()

        val typeHex = aoaType?.let { "0x%02x".format(it) }
        val record = linkedMapOf<String, Any?>(
            "ts" to (System.currentTimeMillis() / 1000.0),
            "dir" to direction,
            "aoa_type" to typeHex,
            "len" to data.size,
            "payload_hex" to data.toHex(),
        )

        synchronized(lock) {
            val out = writer ?: return
            try {
                out.write(toJson(record))
                out.newLine()
                out.flush()
                loggedCount++
            } catch (_: Throwable) {
                // Don't crash the reader loop on I/O errors
            }
        }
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

    private fun safeLogInfo(message: String) {
        try {
            Log.i(TAG, message)
        } catch (_: Throwable) {
        }
    }
}
