package com.atomlink.aoabridge.mission

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

object WaypointProtocol {
    const val CMD_FLIGHT_HEARTBEAT = 0x0300
    const val CMD_MEDIA = 0x1200
    const val CMD_FLIGHT_CTRL = 0x0301

    const val SUB_FLIGHT_SETTINGS = 0x01
    // Stock app reads current flight config with cmd=0x0301 sub=0x02 ("获取当前配置",
    // GET current configuration) carrying a 2-byte LE request token (mv5 counter).
    const val SUB_FLIGHT_SETTINGS_GET = 0x02
    const val SUB_GET_CAMERA_MODE_STATUS = 0x02
    const val SUB_SET_CAMERA_MODE = 0x03
    const val SUB_WAYPOINT_HEAD = 0x80
    const val SUB_WAYPOINT_DATA = 0x81
    const val SUB_WAYPOINT_CLEAR = 0x84
    const val SUB_WAYPOINT_TASK = 0x1A
    const val SUB_PRO_PARAMS = 0x1A
    const val SUB_GET_RECORD_RES = 0x06
    const val SUB_SET_RECORD_RES = 0x07
    const val SUB_GET_PHOTO_RES = 0x08
    const val SUB_SET_PHOTO_RES = 0x09
    const val SUB_RECORD_VIDEO = 0x50
    const val SUB_TAKE_PHOTO = 0x51
    // Decimal 83 / hex 0x53 is the stock RC photo-key response path; keep
    // distinct from 0x83. Mission interval start uses normal take-photo
    // after LAPSE mode is configured.
    const val SUB_RC_PHOTO_KEY = 0x53
    const val SUB_GET_WB_EXPOSURE = 0x1B
    const val SUB_SET_WB_EXPOSURE = 0x1C

    const val CAML_MODE_RECORD = 0
    const val CAML_MODE_PHOTO = 1
    const val CAML_SUB_SINGLE = 0
    const val CAML_SUB_LAPSE = 1
    const val CAML_SUB_BURST = 2
    const val CAML_SUB_CONTINUOUS = 3

    const val TRIGGER_INTERVAL_MIN_MS = 2000
    const val TRIGGER_INTERVAL_MAX_MS = 65535

    const val FINISH_HOVER = 0
    const val FINISH_LAND = 1
    const val FINISH_RETURN = 2
    const val FINISH_BACK = 3

    const val LOST_RETURN = 0
    const val LOST_KEEP = 3

    const val ACTION_NONE = 0
    const val ACTION_PHOTO = 1
    const val ACTION_START_RECORD = 2
    const val ACTION_STOP_RECORD = 3

    const val WAYPOINT_HEAD_LEN = 32
    const val WAYPOINT_BATCH_SIZE = 10

    // Stock Potensic app uses a 16-bit callback/request id in bytes 0..1 of the
    // waypoint-task payload, not a fixed platform constant.
    private const val WAYPOINT_TASK_REQUEST_ID_INITIAL = 0x007D
    private val waypointTaskRequestId = AtomicInteger(WAYPOINT_TASK_REQUEST_ID_INITIAL)

    // Request token for flight-settings GET (mirrors the stock app's mv5 counter,
    // observed emitting values like 0x81/0x85).  Kept non-zero and rolling in 1..0xFFFF.
    private val flightSettingsRequestId = AtomicInteger(0x80)

    fun nextFlightSettingsRequestId(): Int {
        return flightSettingsRequestId.updateAndGet { prev -> if (prev >= 0xFFFF) 1 else prev + 1 } and 0xFFFF
    }

    fun buildKFrame(cmd: Int, payload: ByteArray): ByteArray {
        val length = payload.size + 3
        val frame = ByteArray(2 + 2 + 2 + payload.size)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xFD.toByte()
        writeLe16(frame, 2, length)
        writeLe16(frame, 4, cmd)
        payload.copyInto(frame, 6)
        return frame + xorChecksum(frame, start = 2)
    }

    fun buildKFrameWithSub(cmd: Int, sub: Int, payload: ByteArray): ByteArray {
        val length = payload.size + 4
        val frame = ByteArray(2 + 2 + 2 + 1 + payload.size)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xFD.toByte()
        writeLe16(frame, 2, length)
        writeLe16(frame, 4, cmd)
        frame[6] = sub.toByte()
        payload.copyInto(frame, 7)
        return frame + xorChecksum(frame, start = 2)
    }

    fun encodeWaypoint(wp: NormalizedWaypoint): ByteArray =
        encodeWaypoint(
            latE7 = wp.latE7,
            lngE7 = wp.lngE7,
            altM = wp.altM,
            speedMs = wp.speedMs,
            yawDeg = wp.yawDeg,
            gimbalType = wp.gimbalType,
            gimbalPitchDeg = wp.gimbalPitchDeg,
            hoverTime = wp.hoverTime,
            action = wp.action,
        )

    fun encodeWaypoint(
        latE7: Int,
        lngE7: Int,
        altM: Double,
        speedMs: Double,
        yawDeg: Double = 0.0,
        cmd: Int = 16,
        gimbalType: Int = 0,
        gimbalPitchDeg: Double = 0.0,
        hoverTime: Int = 0,
        action: Int? = null,
    ): ByteArray {
        val buf = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(latE7)
        buf.putInt(lngE7)
        buf.putShort(clamp(roundToInt(altM * 10.0), 0, 32767).toShort())
        buf.put(clamp(roundToInt(speedMs * 10.0), 0, 255).toByte())
        buf.put(0.toByte())
        buf.put(0.toByte())
        buf.putShort(clamp(roundToInt(yawDeg), -32768, 32767).toShort())
        buf.put(gimbalType.toByte())
        buf.put(clamp(roundToInt(gimbalPitchDeg), -90, 0).toByte())
        buf.put((action ?: mavCmdToAction(cmd)).toByte())
        buf.put(clamp(hoverTime, 0, 255).toByte())
        buf.put(0.toByte())
        buf.putShort(10)
        buf.putInt(0)
        buf.putInt(0)
        buf.putShort(500)
        return buf.array()
    }

    fun encodeHead(
        missionId: Long,
        count: Int,
        start: Int = 0,
        finishAction: Int = FINISH_HOVER,
        lostAction: Int = LOST_RETURN,
    ): ByteArray {
        val buf = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN)
        buf.putLong(missionId)
        buf.put(clamp(count, 0, 255).toByte())
        buf.put(clamp(start + 1, 0, 255).toByte())
        buf.put(finishAction.toByte())
        buf.put(lostAction.toByte())
        buf.putShort(WAYPOINT_HEAD_LEN.toShort())
        return buf.array()
    }

    fun encodeDataBatch(start: Int, waypoints: List<ByteArray>): ByteArray {
        val buf = ByteArray(2 + 32 * waypoints.size)
        buf[0] = clamp(waypoints.size, 0, 255).toByte()
        buf[1] = clamp(start + 1, 0, 255).toByte()
        waypoints.forEachIndexed { index, wp ->
            require(wp.size == 32) { "waypoint must be 32 bytes, got ${wp.size}" }
            wp.copyInto(buf, destinationOffset = 2 + index * 32)
        }
        return buf
    }

    fun encodeWaypointTask(requestId: Int, isStart: Boolean, taskId: Long, startIndex: Int = 0): ByteArray {
        val buf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort((requestId and 0xFFFF).toShort())
        buf.put(if (isStart) 1.toByte() else 0.toByte())
        buf.putLong(taskId)
        buf.put(clamp(startIndex + 1, 0, 255).toByte())
        return buf.array()
    }

    fun buildCameraTriggerEnableFrame(intervalMs: Int): ByteArray =
        buildCameraProFrame(CAML_MODE_PHOTO, CAML_SUB_LAPSE, intervalMs)

    fun buildCameraTriggerDisableFrame(): ByteArray =
        buildCameraSingleShotFrame()

    /**
     * Build a set_camera_mode Slink frame (cmd=0x1200, sub=0x03).
     *
     * Stock app serializer (`pm5`) sends a 2-byte payload:
     * - [0] work mode (`x20`): 0=record, 1=photo
     * - [1] sub mode (`z70` byte): 0=plain record/single photo
     */
    fun buildSetCameraModeFrame(mode: Int, subMode: Int): ByteArray =
        buildKFrameWithSub(CMD_MEDIA, SUB_SET_CAMERA_MODE, byteArrayOf(mode.toByte(), subMode.toByte()))

    fun buildMissionClearFrame(): ByteArray =
        buildKFrameWithSub(CMD_MEDIA, SUB_WAYPOINT_CLEAR, byteArrayOf())

    /**
     * Build the flight-settings GET frame exactly like the stock app: cmd=0x0301,
     * sub=0x02, payload = 2-byte LE request token.
     */
    fun buildFlightSettingsReadFrame(requestId: Int = nextFlightSettingsRequestId()): ByteArray {
        val payload = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
        payload.putShort((requestId and 0xFFFF).toShort())
        return buildKFrameWithSub(CMD_FLIGHT_CTRL, SUB_FLIGHT_SETTINGS_GET, payload.array())
    }

    fun buildFlightSettingsFrame(
        droneSn: Int = 0,
        limitHeight: Int = 120,
        limitDistance: Int = 500,
        returnHeight: Int = 120,
        beginnerMode: Boolean = false,
        rockerMode: Int = 0,
        lostAction: Int = 0,
        speedMode: Int = 1,
    ): ByteArray {
        val payload = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        payload.putShort((droneSn and 0xFFFF).toShort())
        payload.putShort(clamp(limitHeight, 0, 0xFFFF).toShort())
        payload.putShort(clamp(limitDistance, 0, 0xFFFF).toShort())
        payload.putShort(clamp(returnHeight, 0, 0xFFFF).toShort())
        payload.put(if (beginnerMode) 1.toByte() else 0.toByte())
        payload.put((rockerMode and 0xFF).toByte())
        payload.put((lostAction and 0xFF).toByte())
        payload.put((speedMode and 0xFF).toByte())
        payload.put(0.toByte())
        payload.put(0.toByte())
        payload.put(0.toByte())
        payload.put(0.toByte())
        return buildKFrameWithSub(CMD_FLIGHT_CTRL, SUB_FLIGHT_SETTINGS, payload.array())
    }

    /**
     * Stock app / Python bridge flight-controller heartbeat, sent every ~100 ms
     * while connected: fffd0600000300000005.
     */
    fun buildFlightHeartbeatFrame(): ByteArray =
        buildKFrame(CMD_FLIGHT_HEARTBEAT, byteArrayOf(0x00, 0x00, 0x00))

    fun buildTakeoffFrame(): ByteArray =
        buildKFrame(CMD_FLIGHT_CTRL, byteArrayOf(0x04, 0x8D.toByte(), 0x00, 0x01, 0x01))

    fun buildLandFrame(): ByteArray =
        buildKFrame(CMD_FLIGHT_CTRL, byteArrayOf(0x04, 0x8F.toByte(), 0x00, 0x02, 0x01))

    fun buildReturnToHomeFrame(): ByteArray =
        buildKFrame(CMD_FLIGHT_CTRL, byteArrayOf(0x04, 0x00, 0x00, 0x03, 0x01))

    fun buildMissionStartFrame(taskId: Long, startIndex: Int = 0): ByteArray =
        buildKFrameWithSub(CMD_FLIGHT_CTRL, SUB_WAYPOINT_TASK, encodeWaypointTask(nextWaypointTaskRequestId(), true, taskId, startIndex))

    fun buildMissionStopFrame(taskId: Long): ByteArray =
        buildKFrameWithSub(CMD_FLIGHT_CTRL, SUB_WAYPOINT_TASK, encodeWaypointTask(nextWaypointTaskRequestId(), false, taskId, 0))

    // Direct gimbal preset frame (cmd=0x0306), mirrored from
    // transport/potensic_aoa_ffs.py:build_gimbal_settings_frame() with the
    // Python fallback settings used by _queue_direct_gimbal_preset().
    // pitchControl: 1=0°, 2=-90°, 3=-45°
    fun buildGimbalPresetFrame(
        pitchControl: Int,
        pitchSpeed: Int = 25,
        stableMode: Boolean = true,
        fpvSmooth: Int = 0,
        gimbalCalibration: Int = 0,
        tuningRoll: Int = 0,
        tuningYaw: Int = 0,
        gimbalReset: Int = 0,
    ): ByteArray {
        val payload = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN)
        payload.put((pitchControl and 0xFF).toByte())
        payload.putShort((pitchSpeed and 0xFFFF).toShort())
        payload.put(if (stableMode) 0.toByte() else 1.toByte())
        payload.put((fpvSmooth and 0xFF).toByte())
        payload.put((gimbalCalibration and 0xFF).toByte())
        payload.putShort(tuningRoll.toShort())
        payload.putShort(tuningYaw.toShort())
        payload.put((gimbalReset and 0xFF).toByte())
        return buildKFrame(0x0306, payload.array())
    }

    fun buildCameraProFrame(mode: Int, subMode: Int, intervalMs: Int = 0): ByteArray =
        buildKFrameWithSub(CMD_MEDIA, SUB_PRO_PARAMS, buildCameraProParams(mode, subMode, intervalMs))

    fun buildCameraSingleShotFrame(): ByteArray =
        buildCameraProFrame(CAML_MODE_PHOTO, CAML_SUB_SINGLE, 0)

    fun buildTakePhotoFrame(): ByteArray =
        buildKFrameWithSub(CMD_MEDIA, SUB_TAKE_PHOTO, byteArrayOf())

    fun buildPhotoIntervalStartFrame(): ByteArray =
        buildTakePhotoFrame()

    /**
     * Stock app set_photo_res path (cmd=0x1200, sub=0x09) sends a single-byte
     * photo-resolution code. The app maps aspect-ratio picks to representative
     * photo-resolution codes: 16:9->0, 4:3->1, 9:16->7.
     */
    fun buildSetPhotoResolutionFrame(resolutionCode: Int): ByteArray =
        buildKFrameWithSub(CMD_MEDIA, SUB_SET_PHOTO_RES, byteArrayOf((resolutionCode and 0xFF).toByte()))

    /**
     * Stock app set_record_res path (cmd=0x1200, sub=0x07). Uses the same
     * single-byte code serializer (kp2) as sub=0x09. Codes come from the
     * u10 CamVideoSupportSize enum.
     */
    fun buildSetRecordResolutionFrame(resolutionCode: Int): ByteArray =
        buildKFrameWithSub(CMD_MEDIA, SUB_SET_RECORD_RES, byteArrayOf((resolutionCode and 0xFF).toByte()))

    /**
     * Stock app direct camera UI path for record-video (u20.a.Q / sub=0x50)
     * sends an empty payload and relies on camera state/heartbeat to report
     * whether recording started or stopped.
     */
    fun buildToggleRecordVideoFrame(): ByteArray =
        buildKFrameWithSub(CMD_MEDIA, SUB_RECORD_VIDEO, byteArrayOf())

    /**
     * Legacy explicit start/stop payload path retained for waypoint/mission
     * camera actions already used elsewhere in the bridge.
     */
    fun buildRecordVideoFrame(start: Boolean): ByteArray =
        buildKFrameWithSub(CMD_MEDIA, SUB_RECORD_VIDEO, byteArrayOf(if (start) 0x01.toByte() else 0x00.toByte()))

    fun buildCameraProParams(mode: Int, subMode: Int, intervalMs: Int = 0): ByteArray {
        val payload = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        payload.put(mode.toByte())
        payload.put(subMode.toByte())
        val clampedInterval =
            if (subMode == CAML_SUB_LAPSE && intervalMs > 0) {
                clamp(intervalMs, TRIGGER_INTERVAL_MIN_MS, TRIGGER_INTERVAL_MAX_MS)
            } else {
                intervalMs and 0xFFFF
            }
        payload.putShort(clampedInterval.toShort())
        payload.putInt(0)
        return payload.array()
    }

    /**
     * Build a set_wb_exposure Slink frame (cmd=0x1200, sub=0x1C).
     *
     * Mirrors the stock app's CameraWB serializer (b70/d80 smali): 11-byte LE payload.
     *
     * @param iso  ISO value (e.g. 100, 200, 400, …, 6400).
     * @param ssUp  Shutter-speed numerator (typically 1 for fractional speeds).
     * @param ssDown  Shutter-speed denominator (e.g. 1000 for 1/1000s).
     * @param wbKelvin  White-balance Kelvin value (e.g. 5500). Ignored when [autoWb] is true.
     * @param manualExp  When true the drone uses the provided iso/ss values.
     *                   When false (auto) the drone manages exposure itself.
     * @param autoWb  When true white balance stays in auto mode and [wbKelvin] is ignored.
     */
    fun buildSetWbExposureFrame(
        iso: Int,
        ssUp: Int,
        ssDown: Int,
        wbKelvin: Int = 5500,
        manualExp: Boolean = true,
        autoWb: Boolean = true,
    ): ByteArray {
        val payload = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN)
        // [0] isManualMode — set true to permit manual values
        payload.put(0x01.toByte())
        // [1-2] ssUp (int16 LE)
        payload.putShort(ssUp.toShort())
        // [3-4] ssDown (int16 LE)
        payload.putShort(ssDown.toShort())
        // [5-6] isoValue (int16 LE)
        payload.putShort(iso.toShort())
        // [7] isMwbMode — 1 = manual white balance
        payload.put((if (autoWb) 0 else 1).toByte())
        // [8-9] wbValue — Kelvin
        payload.putShort(wbKelvin.toShort())
        // [10] !isManualExp — inverted: 0 = manual exposure ON, 1 = auto
        payload.put((if (manualExp) 0 else 1).toByte())
        return buildKFrameWithSub(CMD_MEDIA, SUB_SET_WB_EXPOSURE, payload.array())
    }

    fun mavCmdToAction(cmd: Int): Int = when (cmd) {
        2000 -> ACTION_PHOTO
        2004, 2500 -> ACTION_START_RECORD
        2005, 2501 -> ACTION_STOP_RECORD
        else -> ACTION_NONE
    }

    internal fun resetWaypointTaskRequestIdForTests(nextRequestId: Int = WAYPOINT_TASK_REQUEST_ID_INITIAL) {
        waypointTaskRequestId.set(nextRequestId and 0xFFFF)
    }

    private fun nextWaypointTaskRequestId(): Int {
        while (true) {
            val current = waypointTaskRequestId.get()
            val next = if (current >= Short.MAX_VALUE.toInt()) 0 else current + 1
            if (waypointTaskRequestId.compareAndSet(current, next)) {
                return current and 0xFFFF
            }
        }
    }

    private fun xorChecksum(data: ByteArray, start: Int): ByteArray {
        var value = 0
        for (i in start until data.size) {
            value = value xor (data[i].toInt() and 0xFF)
        }
        return byteArrayOf(value.toByte())
    }

    private fun writeLe16(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun roundToInt(value: Double): Int = kotlin.math.round(value).toInt()

    private fun clamp(value: Int, min: Int, max: Int): Int = value.coerceIn(min, max)
}
