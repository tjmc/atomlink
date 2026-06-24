package com.atomlink.aoabridge.video

import android.util.Log

/**
 * Inspects Annex-B NAL unit streams to detect codec, identify NAL types,
 * and extract parameter sets (SPS/PPS/VPS).
 *
 * Ports the official app's `w72` (NAL type enum) + `FrameUtils.getNalByType()`
 * behavior to Kotlin.
 */
object NalInspector {

    private const val TAG = "NalInspector"

    // Annex-B start code patterns.
    private val START_CODE_4 = byteArrayOf(0x00, 0x00, 0x00, 0x01)
    private val START_CODE_3 = byteArrayOf(0x00, 0x00, 0x01)

    /**
     * Detect the source codec from the first NAL byte in [data].
     *
     * @return The detected codec, or null if no valid start code found.
     */
    fun detectCodec(data: ByteArray): SourceCodec? {
        return detectCodecFromNal(data)
    }

    /**
     * Identify the NAL kind of the first NAL unit in [data].
     *
     * @param codecHint Optional codec hint to disambiguate overlapping byte values.
     * @return The NAL kind of the first NAL unit.
     */
    fun firstNalKind(data: ByteArray, codecHint: SourceCodec? = null): NalKind {
        val nalByte = findFirstNalByte(data) ?: return NalKind.UNKNOWN
        val kind = nalKindFromByte(nalByte)

        // Disambiguate if needed (e.g., 0x06 is H264_SEI but could be garbage).
        if (kind == NalKind.UNKNOWN && codecHint != null) {
            Log.w(TAG, "Unknown NAL byte 0x${nalByte.toString(16)} with codec hint $codecHint")
        }
        return kind
    }

    /**
     * Extract a NAL unit of the specified [kind] from [data].
     *
     * Scans for Annex-B start codes and returns the byte range of the NAL
     * whose type matches [kind], **including the start code**.
     *
     * Port of `FrameUtils.getNalByType(src, type)` from the official app.
     *
     * @return The NAL unit bytes (including start code), or null if not found.
     */
    fun extractNalByKind(data: ByteArray, kind: NalKind): ByteArray? {
        var searchOffset = 0
        while (true) {
            val sc = findStartCodeAtOrAfter(data, searchOffset) ?: break
            val (scPos, scLen) = sc
            val nalByteOffset = scPos + scLen
            if (nalByteOffset >= data.size) break

            val nalByte = data[nalByteOffset].toInt() and 0xFF
            if (nalKindFromByte(nalByte) == kind) {
                val nextSc = findStartCodeAtOrAfter(data, nalByteOffset + 1)
                val end = nextSc?.first ?: data.size
                return data.copyOfRange(scPos, end)
            }

            searchOffset = nalByteOffset + 1
        }
        return null
    }

    /**
     * Concatenate VPS + SPS + PPS into a single blob for H.265 decoder config.
     *
     * The official app passes `vpsSpsPps` as a single `csd-0` ByteBuffer
     * for HEVC decoder initialization.
     */
    fun concatVpsSpsPps(vps: ByteArray, sps: ByteArray, pps: ByteArray): ByteArray {
        return vps + sps + pps
    }

    // ── Internal helpers ──

    /**
     * Find the first NAL byte in [data] by scanning for Annex-B start codes.
     */
    private fun findFirstNalByte(data: ByteArray): Int? {
        val sc = findStartCodeAtOrAfter(data, 0) ?: return null
        val nalByteOffset = sc.first + sc.second
        if (nalByteOffset >= data.size) return null
        return data[nalByteOffset].toInt() and 0xFF
    }

    /**
     * Find an Annex-B start code at or after [offset] in [data].
     *
     * @return Pair(startCodePosition, startCodeLength), or null if none found.
     */
    private fun findStartCodeAtOrAfter(data: ByteArray, offset: Int): Pair<Int, Int>? {
        var i = offset
        while (i < data.size - 2) {
            if ((data[i].toInt() and 0xFF) == 0x00 &&
                (data[i + 1].toInt() and 0xFF) == 0x00) {
                if (i + 3 < data.size &&
                    (data[i + 2].toInt() and 0xFF) == 0x00 &&
                    (data[i + 3].toInt() and 0xFF) == 0x01) {
                    return i to 4
                }
                if ((data[i + 2].toInt() and 0xFF) == 0x01) {
                    return i to 3
                }
            }
            i++
        }
        return null
    }
}
