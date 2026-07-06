package com.atomlink.aoabridge

class AoAFraming {

    companion object {
        private const val FRAME_HEADER_SIZE = 16
        private const val MAX_PAYLOAD_LEN = 65536
    }

    data class AoAParsedFrame(
        val type: Int,
        val payload: ByteArray,
        val rawFrame: ByteArray
    )

    data class ParseResult(
        val frames: List<AoAParsedFrame>,
        val consumedBytes: Int
    )

    fun parseFrames(data: ByteArray): List<AoAParsedFrame> {
        return parseBuffer(data).frames
    }

    fun parseBuffer(data: ByteArray): ParseResult {
        val frames = mutableListOf<AoAParsedFrame>()
        var idx = 0
        val buf = data

        while (idx + FRAME_HEADER_SIZE <= buf.size) {
            if (buf[idx].toInt() and 0xFF != 0xFE) {
                idx++
                continue
            }

            val frameType = buf[idx + 7].toInt() and 0xFF
            val payloadLen = ((buf[idx + 12].toInt() and 0xFF) shl 24) or
                ((buf[idx + 13].toInt() and 0xFF) shl 16) or
                ((buf[idx + 14].toInt() and 0xFF) shl 8) or
                (buf[idx + 15].toInt() and 0xFF)

            if (payloadLen > MAX_PAYLOAD_LEN) {
                idx++
                continue
            }

            val total = FRAME_HEADER_SIZE + payloadLen
            if (buf.size < idx + total) break

            val frame = buf.sliceArray(idx until idx + total)
            val payload = buf.sliceArray(idx + FRAME_HEADER_SIZE until idx + total)
            frames.add(AoAParsedFrame(frameType, payload, frame))
            idx += total
        }

        return ParseResult(frames, idx)
    }

    fun inferAoAType(inner: ByteArray): Int {
        if (inner.size >= 6 && inner[0].toInt() and 0xFF == 0xFF &&
            inner[1].toInt() and 0xFF == 0xFD) {
            // Little-endian command word at offset 4 (Slink ff fd header).
            val cmd = ((inner[4].toInt() and 0xFF) shl 0) or
                ((inner[5].toInt() and 0xFF) shl 8)

            // All 0x16xx commands use AoA type 0x16.
            if ((cmd and 0xFF00) == 0x1600) {
                return 0x16
            }

            if (inner.size >= 7) {
                val subCmd = inner[6].toInt() and 0xFF
                // Camera/media channel commands (0x1200) go over AoA type 0x15.
                if (cmd == 0x1200) {
                    return when (subCmd) {
                        0x02, 0x03,
                        0x06, 0x07, 0x08, 0x09,
                        0x16, 0x1A, 0x1B, 0x1C,
                        0x50, 0x51, 0x52, 0x53,
                        0x6E, 0x73, 0x80, 0x81, 0x84, 0xD8, 0xD9 -> 0x15
                        else -> 0x14
                    }
                }
            }
        }
        return 0x14
    }

    fun wrapAoA(inner: ByteArray): ByteArray {
        val aoaType = inferAoAType(inner)
        val header = ByteArray(16)
        header[0] = 0xFE.toByte()
        header[1] = 0x00
        header[2] = 0x00
        header[3] = 0x00
        header[4] = 0x00
        header[5] = 0x00
        header[6] = 0x00
        header[7] = aoaType.toByte()
        header[12] = ((inner.size shr 24) and 0xFF).toByte()
        header[13] = ((inner.size shr 16) and 0xFF).toByte()
        header[14] = ((inner.size shr 8) and 0xFF).toByte()
        header[15] = (inner.size and 0xFF).toByte()
        return header + inner
    }
}
