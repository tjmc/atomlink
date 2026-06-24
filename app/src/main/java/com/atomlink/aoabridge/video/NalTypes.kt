package com.atomlink.aoabridge.video

/**
 * Source codec detected from the drone's video stream.
 */
enum class SourceCodec {
    H264,
    H265,
}

/**
 * NAL unit type classification.
 *
 * Mirrors the official app's `w72` enum and `FrameUtils` behavior.
 * The stock app classifies by the exact first NAL header byte after the
 * Annex-B start code (00 00 00 01).
 */
enum class NalKind {
    H264_SPS,       // 0x67 (103) — Sequence Parameter Set
    H264_PPS,       // 0x68 (104) — Picture Parameter Set
    H264_IDR,       // 0x65 (101) — IDR slice
    H264_P,         // 0x61  (97) — Non-IDR slice (P-frame)
    H264_SEI,       // 0x06   — Supplemental Enhancement Information
    H265_VPS,       // 0x40  (64) — Video Parameter Set
    H265_SPS,       // 0x42  (66) — Sequence Parameter Set
    H265_PPS,       // 0x44  (68) — Picture Parameter Set
    H265_IDR,       // 0x26  (38) — IDR_W_RADL / IDR_N_LP
    H265_P,         // 0x02   — TRAIL_N (P-frame)
    H265_SEI,       // 0x4E   — SEI for H.265
    UNKNOWN,
}

/** H.264 NAL unit types (low 5 bits of first header byte). */
private const val H264_TYPE_NON_IDR = 1
private const val H264_TYPE_IDR = 5
private const val H264_TYPE_SEI = 6
private const val H264_TYPE_SPS = 7
private const val H264_TYPE_PPS = 8

/** H.265 NAL unit types ((first header byte & 0x7E) >> 1). */
private const val H265_TYPE_TRAIL_N = 0
private const val H265_TYPE_TRAIL_R = 1
private const val H265_TYPE_IDR_W_RADL = 19
private const val H265_TYPE_IDR_N_LP = 20
private const val H265_TYPE_VPS = 32
private const val H265_TYPE_SPS = 33
private const val H265_TYPE_PPS = 34
private const val H265_TYPE_PREFIX_SEI = 39
private const val H265_TYPE_SUFFIX_SEI = 40

/**
 * Detect the source codec from the first NAL byte after an Annex-B start code.
 *
 * Scans for `00 00 00 01` or `00 00 01` markers, then reads the next byte.
 * Returns null if no valid start code is found.
 */
fun detectCodecFromNal(data: ByteArray): SourceCodec? {
    var i = 0
    while (i < data.size - 3) {
        val markerLen = when {
            i + 3 < data.size &&
                (data[i].toInt() and 0xFF) == 0x00 &&
                (data[i + 1].toInt() and 0xFF) == 0x00 &&
                (data[i + 2].toInt() and 0xFF) == 0x00 &&
                (data[i + 3].toInt() and 0xFF) == 0x01 -> 4
            i + 2 < data.size &&
                (data[i].toInt() and 0xFF) == 0x00 &&
                (data[i + 1].toInt() and 0xFF) == 0x00 &&
                (data[i + 2].toInt() and 0xFF) == 0x01 -> 3
            else -> 0
        }
        if (markerLen != 0) {
            val nalOffset = i + markerLen
            if (nalOffset < data.size) {
                val nalByte = data[nalOffset].toInt() and 0xFF
                val h264Type = nalByte and 0x1F
                val h265Type = (nalByte and 0x7E) shr 1
                return when {
                    h264Type in setOf(H264_TYPE_SPS, H264_TYPE_PPS, H264_TYPE_SEI, H264_TYPE_IDR, H264_TYPE_NON_IDR) -> SourceCodec.H264
                    h265Type in setOf(H265_TYPE_VPS, H265_TYPE_SPS, H265_TYPE_PPS, H265_TYPE_PREFIX_SEI, H265_TYPE_SUFFIX_SEI, H265_TYPE_IDR_W_RADL, H265_TYPE_IDR_N_LP, H265_TYPE_TRAIL_N, H265_TYPE_TRAIL_R) -> SourceCodec.H265
                    else -> null
                }
            }
            return null
        }
        i++
    }
    return null
}

/**
 * Map the raw first NAL byte to a [NalKind].
 */
fun nalKindFromByte(nalByte: Int): NalKind {
    return when (nalByte and 0x1F) {
        H264_TYPE_SPS -> NalKind.H264_SPS
        H264_TYPE_PPS -> NalKind.H264_PPS
        H264_TYPE_IDR -> NalKind.H264_IDR
        H264_TYPE_NON_IDR -> NalKind.H264_P
        H264_TYPE_SEI -> NalKind.H264_SEI
        else -> when ((nalByte and 0x7E) shr 1) {
            H265_TYPE_VPS -> NalKind.H265_VPS
            H265_TYPE_SPS -> NalKind.H265_SPS
            H265_TYPE_PPS -> NalKind.H265_PPS
            H265_TYPE_IDR_W_RADL, H265_TYPE_IDR_N_LP -> NalKind.H265_IDR
            H265_TYPE_TRAIL_N, H265_TYPE_TRAIL_R -> NalKind.H265_P
            H265_TYPE_PREFIX_SEI, H265_TYPE_SUFFIX_SEI -> NalKind.H265_SEI
            else -> NalKind.UNKNOWN
        }
    }
}
