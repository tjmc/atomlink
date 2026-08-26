package com.atomlink.aoabridge.video

import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Builds and sends preview bootstrap commands to the drone.
 *
 * Ports the Python `build_liveview_param_frame` and `build_camera_function_frame`
 * from `atomlink/src/atomlink/video/forwarder.py` byte-for-byte.
 *
 * On startup, sends a stream-restart sequence:
 *  1. CameraFunction(isPreviewOpen=false) — stop preview
 *  2. LiveViewParams (0x1200/0xD8) — resolution/bitrate
 *  3. CameraFunction(isPreviewOpen=true, isH265PreviewOpen=…) — restart preview
 *  4. IDR request (0x1200/0xD9) — force fresh source keyframe
 *
 * The stop+restart is required because the drone only sends VPS/SPS/PPS
 * at stream start. An IDR request alone does not cause parameter-set
 * re-emission on this drone firmware.
 */
class PreviewBootstrapper(private val txQueue: UsbTxQueue) {

    companion object {
        private const val TAG = "PreviewBootstrapper"
    }

    /**
     * Bootstrap the preview pipeline.
     *
     * @param preferH265 If true, request H.265 source from the drone.
     */
    fun bootstrap(preferH265: Boolean = false) {
        debugLogInfo("Bootstrapping preview (preferH265=$preferH265)")

        // 1. Stop preview to force a clean stream restart.
        //    The drone only sends VPS/SPS/PPS at stream start.
        val stopFrame = buildCameraFunctionFrame(isPreviewOpen = false)
        txQueue.offer(stopFrame, "video_bootstrap_preview_off")
        debugLogDebug("Enqueued preview-stop (${stopFrame.size}B)")

        // 2. Send LiveViewParams.
        val liveviewFrame = buildLiveviewParamFrame(
            h264Level = 0, h264Rate = 5000,
            h265Level = 0, h265Rate = 5000,
        )
        txQueue.offer(liveviewFrame, "video_bootstrap_liveview")
        debugLogDebug("Enqueued LiveViewParams (${liveviewFrame.size}B)")

        // 3. Restart preview and request the preferred source codec.
        val startFrame = buildCameraFunctionFrame(
            isPreviewOpen = true,
            isH265PreviewOpen = preferH265,
        )
        txQueue.offer(startFrame, "video_bootstrap_preview_on")
        debugLogDebug("Enqueued preview-start (${startFrame.size}B)")

        // 4. IDR request for fresh keyframe.
        requestIdr(source = "video_bootstrap_idr")
    }

    /**
     * Send a LiveViewParams frame at runtime (without the full stop/restart
     * bootstrap). Used to change the drone's live-view encoder bitrate on
     * the fly; the drone applies it live and re-emits parameter sets.
     */
    fun sendLiveViewParams(
        h264Level: Int = 0,
        h264Rate: Int = 5000,
        h265Level: Int = 0,
        h265Rate: Int = 5000,
    ): Boolean {
        val frame = buildLiveviewParamFrame(h264Level, h264Rate, h265Level, h265Rate)
        val offered = txQueue.offer(frame, "video_liveview_params")
        debugLogInfo(
            "Sent LiveViewParams h264=${if (h264Level == 0) "1080P" else "720P"}@$h264Rate " +
                "h265=${if (h265Level == 0) "1080P" else "720P"}@$h265Rate offered=$offered"
        )
        return offered
    }

    /**
     * Request a fresh source IDR frame from the drone.
     */
    fun requestIdr(source: String = "video_idr_request"): Boolean {
        val idrFrame = buildIdrRequestFrame()
        val offered = txQueue.offer(idrFrame, source)
        if (offered) {
            debugLogDebug("Enqueued IDR (${idrFrame.size}B) from $source")
        } else {
            debugLogWarn("Dropped IDR request from $source (USB TX queue full)")
        }
        return offered
    }

    /**
     * Build the official app's 0xD8 LiveViewParams frame.
     *
     * Payload layout (matches stock app):
     *   [h264Level:1][h264Rate:2 LE][h265Level:1][h265Rate:2 LE]
     *
     * Wrapping: Slink frame with cmd=0x1200, sub=0xD8.
     */
    fun buildLiveviewParamFrame(
        h264Level: Int = 0,
        h264Rate: Int = 5000,
        h265Level: Int = 0,
        h265Rate: Int = 5000,
    ): ByteArray {
        // Payload: [h264Level:1][h264Rate:2 LE][h265Level:1][h265Rate:2 LE]
        val payload = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(h264Level.toByte())
            putShort(h264Rate.toShort())
            put(h265Level.toByte())
            putShort(h265Rate.toShort())
        }.array()

        // Slink frame: [FF FD][len:2 LE][cmd:2 LE 0x1200][sub:1 0xD8][payload]
        val frameWithoutChecksum = ByteBuffer.allocate(2 + 2 + 2 + 1 + payload.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                put(0xFF.toByte())
                put(0xFD.toByte())
                putShort((payload.size + 4).toShort())  // len = cmd(2) + sub(1) + payload(N)
                putShort(0x1200.toShort())              // cmd
                put(0xD8.toByte())                      // sub
                put(payload)
            }.array()

        val checksum = slinkChecksum(frameWithoutChecksum)
        return ByteBuffer.allocate(frameWithoutChecksum.size + 1).apply {
            put(frameWithoutChecksum)
            put(checksum.toByte())
        }.array()
    }

    /**
     * Build an IDR request Slink frame (cmd=0x1200, sub=0xD9).
     *
     * Matches the known working reference: ff fd 04 00 00 12 d9 cf
     * See atom_docs/docs/knowledge/08_video.md and 15_cmd_1200_subcommands.md.
     */
    fun buildIdrRequestFrame(): ByteArray {
        val frameWithoutChecksum = ByteBuffer.allocate(2 + 2 + 2 + 1)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                put(0xFF.toByte())
                put(0xFD.toByte())
                putShort(4)
                putShort(0x1200.toShort())
                put(0xD9.toByte())
            }.array()

        val checksum = slinkChecksum(frameWithoutChecksum)
        return ByteBuffer.allocate(frameWithoutChecksum.size + 1).apply {
            put(frameWithoutChecksum)
            put(checksum.toByte())
        }.array()
    }

    /**
     * Build a CameraFunction Slink frame (cmd=0x1200, sub=0x16).
     *
     * Payload layout (matches stock app y10 serializer):
     *   byte[0] = functionMask — bits 0-7 mark which fields are being changed
     *   byte[1] = flags 0-7   — the desired value of every field 0-7
     *   byte[2] = flags bit 8 — isRemoteSemiButton value
     */
    fun buildCameraFunctionFrame(
        isH265PreviewOpen: Boolean? = null,
        isH265Open: Boolean? = null,
        isWatermarkerOpen: Boolean? = null,
        isPhotoGpsOpen: Boolean? = null,
        isPreviewOpen: Boolean? = null,
        isHighJpegOpen: Boolean? = null,
        isDefog: Boolean? = null,
        isTargetAutoCenter: Boolean? = null,
        isRemoteSemiButton: Boolean? = null,
    ): ByteArray {
        // Defaults from stock app normal operating state.
        val defaults = mapOf(
            "isWatermarkerOpen" to false,
            "isPhotoGpsOpen" to true,
            "isPreviewOpen" to true,
            "isHighJpegOpen" to false,
            "isH265Open" to false,
            "isH265PreviewOpen" to false,
            "isDefog" to false,
            "isTargetAutoCenter" to true,
            "isRemoteSemiButton" to true,
        )

        val args = mapOf(
            "isWatermarkerOpen" to isWatermarkerOpen,
            "isPhotoGpsOpen" to isPhotoGpsOpen,
            "isPreviewOpen" to isPreviewOpen,
            "isHighJpegOpen" to isHighJpegOpen,
            "isH265Open" to isH265Open,
            "isH265PreviewOpen" to isH265PreviewOpen,
            "isDefog" to isDefog,
            "isTargetAutoCenter" to isTargetAutoCenter,
            "isRemoteSemiButton" to isRemoteSemiButton,
        )

        val changed = args.filterValues { it != null }.keys

        if (changed.isEmpty()) {
            throw IllegalArgumentException("At least one CameraFunction field must be set")
        }

        fun bitValue(key: String): Boolean =
            args[key] ?: defaults[key] as Boolean

        // Build flags and mask for byte 1 (bits 0-7).
        val fieldBits = listOf(
            "isWatermarkerOpen" to 0,
            "isPhotoGpsOpen" to 1,
            "isPreviewOpen" to 2,
            "isHighJpegOpen" to 3,
            "isH265Open" to 4,
            "isH265PreviewOpen" to 5,
            "isDefog" to 6,
            "isTargetAutoCenter" to 7,
        )

        var flagsByte1 = 0
        var functionMask = 0

        for ((key, bitpos) in fieldBits) {
            if (bitValue(key)) {
                flagsByte1 = flagsByte1 or (1 shl bitpos)
            }
            if (key in changed) {
                functionMask = functionMask or (1 shl bitpos)
            }
        }

        // flags_byte2 = isRemoteSemiButton (bit 0).
        var flagsByte2 = if (bitValue("isRemoteSemiButton")) 1 else 0
        if ("isRemoteSemiButton" in changed) {
            functionMask = functionMask or 0x80  // bit 7 of mask for byte2 flag
        }

        if (functionMask == 0) {
            throw IllegalArgumentException("At least one CameraFunction field must be set")
        }

        val payload = byteArrayOf(
            functionMask.toByte(),
            flagsByte1.toByte(),
            flagsByte2.toByte(),
        )

        // Slink frame: [FF FD][len:2 LE][cmd:2 LE 0x1200][sub:1 0x16][payload]
        val frameWithoutChecksum = ByteBuffer.allocate(2 + 2 + 2 + 1 + payload.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                put(0xFF.toByte())
                put(0xFD.toByte())
                putShort((payload.size + 4).toShort())  // len
                putShort(0x1200.toShort())              // cmd
                put(0x16.toByte())                      // sub
                put(payload)
            }.array()

        val checksum = slinkChecksum(frameWithoutChecksum)
        return ByteBuffer.allocate(frameWithoutChecksum.size + 1).apply {
            put(frameWithoutChecksum)
            put(checksum.toByte())
        }.array()
    }

    private fun debugLogInfo(message: String) {
        runCatching { Log.i(TAG, message) }
    }

    private fun debugLogDebug(message: String) {
        runCatching { Log.d(TAG, message) }
    }

    private fun debugLogWarn(message: String) {
        runCatching { Log.w(TAG, message) }
    }

    /**
     * Slink checksum: XOR of all bytes from offset 2 onward.
     * Matches Python `_slink_checksum(frame)`.
     */
    private fun slinkChecksum(frame: ByteArray): Int {
        var x = 0
        for (i in 2 until frame.size) {
            x = x xor (frame[i].toInt() and 0xFF)
        }
        return x
    }
}
