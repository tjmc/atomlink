package com.atomlink.aoabridge.video

import android.util.Log

/**
 * H.264 passthrough controller — forwards source H.264 NAL units directly to
 * the RTP layer without decode + re-encode.
 *
 * When the drone's video stream is already H.264, this path eliminates:
 *  - transcode latency (~100-200 ms)
 *  - quality loss from re-encoding
 *  - CPU/GPU overhead of decoder + GL relay + encoder
 *
 * Pipeline (passthrough mode):
 *   USB type=0x06 → h12 parser → H264PassthroughController → RTP → QGC
 *
 * The in-app preview SurfaceView still requires the decoder+GL path, so the
 * transcode pipeline can remain running for preview while RTSP uses passthrough.
 */
class H264PassthroughController(
    /** Callback for access units ready for RTP. */
    private val onAccessUnit: (EncodedAccessUnit) -> Unit,
    /** Callback when SPS/PPS parameter sets are seen in the source stream. */
    private val onParameterSetsSeen: () -> Unit = {},
) {

    companion object {
        private const val TAG = "H264Passthrough"

        // Annex-B start code patterns.
        private val START_CODE_4 = byteArrayOf(0x00, 0x00, 0x00, 0x01)
        private val START_CODE_3 = byteArrayOf(0x00, 0x00, 0x01)
    }

    // Cached SPS/PPS from source stream (for RTSP SDP).
    @Volatile private var sourceSps: ByteArray? = null
    @Volatile private var sourcePps: ByteArray? = null
    @Volatile private var profileLevelId: String? = null

    private val accessUnitAssembler = H264AccessUnitAssembler()

    // Stats.
    @Volatile private var framesForwarded = 0L
    @Volatile private var keyframesForwarded = 0L
    @Volatile private var parameterSetUpdates = 0L

    /**
     * Feed a parsed h12 frame containing H.264 Annex-B data.
     *
     * Scans for SPS/PPS parameter sets and forwards the entire payload as an
     * access unit. Multiple NAL units within one h12 frame are forwarded together.
     */
    fun feedH264Frame(frame: H12Frame) {
        if (frame.nalBytes.isEmpty()) return

        // Scan for parameter sets in this frame.
        val (sps, pps) = extractSpsPps(frame.nalBytes)
        if (sps != null) {
            onParameterSetsSeen()
        }

        if (sps != null && !sps.contentEquals(sourceSps)) {
            sourceSps = sps
            parameterSetUpdates++

            // Derive profile-level-id from SPS.
            if (sps.size >= 3) {
                val profileIdc = sps[0].toInt() and 0xFF
                val constraintSet = sps[1].toInt() and 0xFF
                val levelIdc = sps[2].toInt() and 0xFF
                profileLevelId = String.format("%02X%02X%02X", profileIdc, constraintSet, levelIdc)
                debugLog("Source SPS: profile-level-id=$profileLevelId (${sps.size} bytes)")
            }
        }

        if (pps != null && !pps.contentEquals(sourcePps)) {
            sourcePps = pps
            parameterSetUpdates++
            debugLog("Source PPS updated (${pps.size} bytes)")
        }

        val completeAus = accessUnitAssembler.feed(
            annexB = frame.nalBytes,
            ptsUs = frame.receivedAtNs / 1000,
        )
        for (au in completeAus) {
            onAccessUnit(au)
            framesForwarded++
            if (au.isKeyFrame) keyframesForwarded++
        }
    }

    /**
     * Drop any partially assembled H.264 access unit after source frame loss.
     */
    fun resetAssembler() {
        accessUnitAssembler.reset()
    }

    /**
     * Extract SPS and PPS NAL units from Annex-B data.
     * Returns the raw NAL bytes (without start code prefix).
     */
    private fun extractSpsPps(data: ByteArray): Pair<ByteArray?, ByteArray?> {
        var sps: ByteArray? = null
        var pps: ByteArray? = null

        var offset = 0
        while (offset < data.size - 4) {
            val sc = findStartCode(data, offset) ?: break
            val (scPos, scLen) = sc
            val nalOffset = scPos + scLen
            if (nalOffset >= data.size) break

            val nalType = (data[nalOffset].toInt() and 0xFF) and 0x1F
            val nextSc = findStartCode(data, nalOffset + 1)
            val nalEnd = nextSc?.first ?: data.size

            when (nalType) {
                7 -> { // SPS
                    sps = data.copyOfRange(nalOffset, nalEnd)
                }
                8 -> { // PPS
                    pps = data.copyOfRange(nalOffset, nalEnd)
                }
            }

            offset = nalEnd
        }

        return sps to pps
    }

    /**
     * Check if the data contains an IDR NAL unit (type 5).
     */
    private fun containsIdrNal(data: ByteArray): Boolean {
        var offset = 0
        while (offset < data.size - 4) {
            val sc = findStartCode(data, offset) ?: break
            val nalOffset = sc.first + sc.second
            if (nalOffset >= data.size) break

            val nalType = (data[nalOffset].toInt() and 0xFF) and 0x1F
            if (nalType == 5) return true

            val nextSc = findStartCode(data, nalOffset + 1)
            offset = nextSc?.first ?: break
        }
        return false
    }

    /**
     * Find an Annex-B start code at or after [offset].
     * Returns (position, length) or null.
     */
    private fun findStartCode(data: ByteArray, offset: Int): Pair<Int, Int>? {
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

    private fun debugLog(message: String) {
        runCatching {
            Log.d(TAG, message)
        }
    }

    /** Cached source SPS for SDP generation. */
    fun getSps(): ByteArray? = sourceSps

    /** Cached source PPS for SDP generation. */
    fun getPps(): ByteArray? = sourcePps

    /** Profile-level-id string for SDP. */
    fun getProfileLevelId(): String? = profileLevelId

    /** Whether we have valid SPS/PPS for SDP. */
    val hasParameterSets: Boolean
        get() = sourceSps != null && sourcePps != null

    /**
     * Stats snapshot.
     */
    data class Stats(
        val framesForwarded: Long,
        val keyframesForwarded: Long,
        val parameterSetUpdates: Long,
        val hasParameterSets: Boolean,
    )

    fun stats(): Stats {
        return Stats(
            framesForwarded = framesForwarded,
            keyframesForwarded = keyframesForwarded,
            parameterSetUpdates = parameterSetUpdates,
            hasParameterSets = hasParameterSets,
        )
    }
}
