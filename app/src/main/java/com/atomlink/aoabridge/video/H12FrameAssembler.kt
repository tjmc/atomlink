package com.atomlink.aoabridge.video

import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Parsed h12 video frame from the AoA type=0x06 payload stream.
 *
 * The h12 format is a proprietary container used by the RC firmware to wrap
 * Annex-B NAL unit data.  Each frame has a 24-byte header followed by the
 * raw NAL payload (which may contain multiple NAL units with 00 00 00 01
 * start codes preserved).
 */
data class H12Frame(
    /** Raw Annex-B NAL bytes (includes start codes). */
    val nalBytes: ByteArray,
    /** Frame width from h12 header. */
    val width: Int,
    /** Frame height from h12 header. */
    val height: Int,
    /** Sequence number from h12 header (LE u16, wraps at 65535). */
    val sequence: Int,
    /** Data type from h12 header (codec indicator). */
    val dataType: Int,
    /** Intra-frame flag from h12 header (1 = keyframe/IDR). */
    val intraFlag: Int,
    /** Timestamp when this frame was fully assembled (nanos). */
    val receivedAtNs: Long,
)

/**
 * Assembles complete h12 frames from a stream of raw AoA type=0x06 payload bytes.
 *
 * Port of the Python parser from `android_app/app/src/main/python/android_bridge.py`.
 *
 * Protocol (h12 header, 24 bytes):
 *   offset 0:  frame marker `CC BB AA FF` (little-endian 0xFFAABBCC)
 *   offset 4:  resolution (LE32) — high 16 bits = width, low 16 bits = height
 *   offset 8:  sequence number (LE16)
 *   offset 10: dataType (uint8)
 *   offset 11: intraFlag (uint8)
 *   offset 12: totalLen (LE32) — size of H.264/H.265 payload
 *   offset 16: payloadLen (LE32) — same as totalLen for complete frames
 *   offset 20: checksum/misc (4 bytes)
 *   offset 24: NAL payload (payloadLen bytes, Annex-B format)
 *
 * Rules:
 *  - Buffer capped at ~2 MB; overflow triggers clear + error count.
 *  - Malformed length triggers resync (advance one byte and rescan).
 *  - Never requests IDR on parse loss.
 */
class H12FrameAssembler(
    private val onFrame: (H12Frame) -> Unit,
) {

    companion object {
        private const val TAG = "H12FrameAssembler"
        private const val HEADER_SIZE = 24
        private const val MAX_BUFFER_SIZE = 2 * 1024 * 1024  // 2 MB
        private const val NO_MARKER_RETAIN_BYTES = 3
        private const val NO_MARKER_WARN_INTERVAL_MS = 2_000L

        // Reasonable sanity bounds for parsed fields.
        private const val MAX_REASONABLE_WIDTH = 4096
        private const val MAX_REASONABLE_HEIGHT = 4096
        private const val MAX_REASONABLE_PAYLOAD_LEN = 10 * 1024 * 1024  // 10 MB
    }

    private val buffer = java.io.ByteArrayOutputStream()
    private var totalBytesIn = 0L
    private var framesParsed = 0L
    private var parseErrors = 0L
    private var resyncs = 0L
    private var noMarkerDiscards = 0L
    private var noMarkerBytesDiscarded = 0L
    private var lastNoMarkerWarnAtMs = 0L
    private var suppressedNoMarkerWarnings = 0L

    /** Feed raw payload bytes into the assembler. */
    fun feed(data: ByteArray) {
        totalBytesIn += data.size
        buffer.write(data)

        processBuffer()
    }

    private fun processBuffer() {
        // Scan for marker in current buffer.
        val buf = buffer.toByteArray()
        val markerPos = findMarker(buf)

        if (markerPos < 0) {
            // No marker found. Keep a short tail so a marker split across USB
            // reads can still be recovered on the next feed() call.
            if (buf.size > HEADER_SIZE * 2) {
                val retained = minOf(NO_MARKER_RETAIN_BYTES, buf.size)
                val discarded = buf.size - retained
                if (discarded > 0) {
                    parseErrors++
                    noMarkerDiscards++
                    noMarkerBytesDiscarded += discarded.toLong()
                    retainTail(retained)
                    logNoMarkerDiscard(
                        reason = "No marker found",
                        originalBytes = buf.size,
                        discardedBytes = discarded,
                        retainedBytes = retained,
                    )
                }
            }
            return
        }

        // Discard bytes before marker.
        if (markerPos > 0) {
            resyncs += markerPos
            discardPrefix(markerPos)
        }

        // Try to consume a frame at the marker position (now at offset 0).
        val consumed = tryConsumeFrame()
        if (consumed > 0) {
            discardPrefix(consumed)
            // Recurse to handle multiple frames in buffer.
            processBuffer()
            return
        } else if (consumed < 0) {
            // Malformed header — skip past marker and resync.
            discardPrefix(4)
            processBuffer()
            return
        }

        // Frame incomplete — wait for more data.

        // Check buffer cap.
        if (buffer.size() > MAX_BUFFER_SIZE) {
            val originalSize = buffer.size()
            val retained = minOf(NO_MARKER_RETAIN_BYTES, originalSize)
            val discarded = originalSize - retained
            parseErrors++
            noMarkerDiscards++
            noMarkerBytesDiscarded += discarded.toLong()
            retainTail(retained)
            logNoMarkerDiscard(
                reason = "Buffer overflow",
                originalBytes = originalSize,
                discardedBytes = discarded,
                retainedBytes = retained,
            )
        }
    }

    /** Find the first occurrence of marker bytes CC BB AA FF in [buf]. Returns index or -1. */
    private fun findMarker(buf: ByteArray): Int {
        for (i in 0 until buf.size - 3) {
            if ((buf[i].toInt() and 0xFF) == 0xCC &&
                (buf[i + 1].toInt() and 0xFF) == 0xBB &&
                (buf[i + 2].toInt() and 0xFF) == 0xAA &&
                (buf[i + 3].toInt() and 0xFF) == 0xFF) {
                return i
            }
        }
        return -1
    }

    /**
     * Try to parse and emit a complete h12 frame at buffer offset 0.
     * Returns: bytes consumed (>0) on success, 0 if incomplete, -1 if malformed.
     */
    private fun tryConsumeFrame(): Int {
        val buf = buffer.toByteArray()

        // Need full header.
        if (buf.size < HEADER_SIZE) {
            return 0
        }

        val bb = ByteBuffer.wrap(buf, 0, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(4)
        val width = bb.getShort().toInt() and 0xFFFF
        val height = bb.getShort().toInt() and 0xFFFF

        bb.position(8)
        val sequence = bb.short.toInt() and 0xFFFF

        bb.position(10)
        val dataType = bb.get().toInt() and 0xFF
        val intraFlag = bb.get().toInt() and 0xFF

        bb.position(12)
        val totalLen = bb.int
        val payloadLen = bb.int

        // Sanity checks — malformed headers get -1 to force resync.
        if (width <= 0 || width > MAX_REASONABLE_WIDTH || height <= 0 || height > MAX_REASONABLE_HEIGHT) {
            Log.w(TAG, "Bad dimensions: ${width}x${height}, resyncing")
            parseErrors++
            return -1
        }

        if (payloadLen < 0 || payloadLen > MAX_REASONABLE_PAYLOAD_LEN) {
            Log.w(TAG, "Bad payloadLen: $payloadLen, resyncing")
            parseErrors++
            return -1
        }

        if (totalLen < 0 || totalLen > MAX_REASONABLE_PAYLOAD_LEN + HEADER_SIZE) {
            Log.w(TAG, "Bad totalLen: $totalLen, resyncing")
            parseErrors++
            return -1
        }

        // totalLen == payloadLen is the normal case — both encode NAL payload size.
        // Also accept totalLen that includes the 24-byte header as a fallback.
        val frameLen = when {
            totalLen == payloadLen -> HEADER_SIZE + payloadLen
            totalLen >= HEADER_SIZE && totalLen - HEADER_SIZE == payloadLen -> totalLen
            else -> {
                Log.w(TAG, "Inconsistent lengths: totalLen=$totalLen payloadLen=$payloadLen, resyncing")
                parseErrors++
                return -1
            }
        }

        // Check we have the full frame in the buffer.
        if (frameLen > buf.size) {
            // Incomplete frame — wait for more data.
            return 0
        }

        // Extract NAL payload.
        val nalBytes = buf.copyOfRange(HEADER_SIZE, HEADER_SIZE + payloadLen)

        val frame = H12Frame(
            nalBytes = nalBytes,
            width = width,
            height = height,
            sequence = sequence,
            dataType = dataType,
            intraFlag = intraFlag,
            receivedAtNs = System.nanoTime(),
        )

        framesParsed++
        onFrame(frame)
        return frameLen
    }

    /** Discard the first [n] bytes from the internal buffer. */
    private fun discardPrefix(n: Int) {
        val buf = buffer.toByteArray()
        buffer.reset()
        if (n < buf.size) {
            buffer.write(buf, n, buf.size - n)
        }
    }

    /** Retain only the last [n] bytes from the internal buffer. */
    private fun retainTail(n: Int) {
        val buf = buffer.toByteArray()
        buffer.reset()
        if (n <= 0 || buf.isEmpty()) {
            return
        }
        val keep = minOf(n, buf.size)
        buffer.write(buf, buf.size - keep, keep)
    }

    private fun logNoMarkerDiscard(
        reason: String,
        originalBytes: Int,
        discardedBytes: Int,
        retainedBytes: Int,
    ) {
        val now = System.currentTimeMillis()
        if (lastNoMarkerWarnAtMs == 0L || now - lastNoMarkerWarnAtMs >= NO_MARKER_WARN_INTERVAL_MS) {
            val suppressed = suppressedNoMarkerWarnings
            suppressedNoMarkerWarnings = 0L
            lastNoMarkerWarnAtMs = now
            val suffix = if (suppressed > 0L) " suppressed=$suppressed" else ""
            Log.w(
                TAG,
                "$reason in $originalBytes bytes, discarded=$discardedBytes retained_tail=$retainedBytes$suffix",
            )
        } else {
            suppressedNoMarkerWarnings++
        }
    }

    /** Reset the assembler state (e.g., on disconnect). */
    fun reset() {
        buffer.reset()
        totalBytesIn = 0L
        framesParsed = 0L
        parseErrors = 0L
        resyncs = 0L
        noMarkerDiscards = 0L
        noMarkerBytesDiscarded = 0L
        lastNoMarkerWarnAtMs = 0L
        suppressedNoMarkerWarnings = 0L
    }

    // ── Stats ──

    data class Stats(
        val totalBytesIn: Long,
        val framesParsed: Long,
        val parseErrors: Long,
        val resyncs: Long,
        val noMarkerDiscards: Long,
        val noMarkerBytesDiscarded: Long,
        val bufferBytes: Int,
    )

    fun stats(): Stats {
        return Stats(
            totalBytesIn = totalBytesIn,
            framesParsed = framesParsed,
            parseErrors = parseErrors,
            resyncs = resyncs,
            noMarkerDiscards = noMarkerDiscards,
            noMarkerBytesDiscarded = noMarkerBytesDiscarded,
            bufferBytes = buffer.size(),
        )
    }
}
