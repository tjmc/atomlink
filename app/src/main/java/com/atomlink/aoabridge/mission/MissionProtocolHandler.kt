package com.atomlink.aoabridge.mission

import com.atomlink.aoabridge.telemetry.CameraModeStatusLite
import com.divpundir.mavlink.api.MavFrame
import com.divpundir.mavlink.api.MavMessage
import com.divpundir.mavlink.definitions.common.CommandInt
import com.divpundir.mavlink.definitions.common.CommandLong
import com.divpundir.mavlink.definitions.common.MavCmd
import com.divpundir.mavlink.definitions.common.MavMissionResult
import com.divpundir.mavlink.definitions.common.MavMissionType
import com.divpundir.mavlink.definitions.common.MavResult
import com.divpundir.mavlink.definitions.common.MavSeverity
import com.divpundir.mavlink.definitions.common.MissionClearAll
import com.divpundir.mavlink.definitions.common.MissionCount
import com.divpundir.mavlink.definitions.common.MissionItem
import com.divpundir.mavlink.definitions.common.MissionItemInt
import com.divpundir.mavlink.definitions.common.MissionRequest
import com.divpundir.mavlink.definitions.common.MissionRequestInt
import com.divpundir.mavlink.definitions.common.MissionRequestList
import com.divpundir.mavlink.definitions.common.SetMode
import kotlin.math.roundToInt

interface MissionMavlinkResponder {
    fun requestMissionItem(
        targetSystem: UByte,
        targetComponent: UByte,
        seq: Int,
        missionType: MavMissionType = MavMissionType.MISSION,
    )
    fun sendMissionAck(
        targetSystem: UByte,
        targetComponent: UByte,
        result: MavMissionResult,
        missionType: MavMissionType = MavMissionType.MISSION,
    )
    fun sendMissionCount(
        targetSystem: UByte,
        targetComponent: UByte,
        count: Int,
        opaqueId: Int = 0,
        missionType: MavMissionType = MavMissionType.MISSION,
    )
    fun sendMissionItemInt(
        targetSystem: UByte,
        targetComponent: UByte,
        item: MissionItemIntLite,
        missionType: MavMissionType = MavMissionType.MISSION,
    )
    /**
     * @param sourceComponent component the ACK should appear to originate from.
     * `0u` (default) means the autopilot component. Camera/gimbal command ACKs
     * must originate from the camera (100) / gimbal (187) component so QGC matches
     * the ACK to the command it sent to that component.
     */
    fun sendCommandAck(
        targetSystem: UByte,
        targetComponent: UByte,
        command: MavCmd,
        result: MavResult,
        sourceComponent: UByte = 0u,
    )

    /**
     * Send a STATUSTEXT broadcast to the connected peer. Used for warnings
     * accompanying command rejections (e.g. mission resume while disarmed).
     */
    fun sendStatusText(severity: MavSeverity, text: String)
}

interface MissionUploader {
    val lastError: String?

    fun upload(
        missionItems: List<MissionItemIntLite>,
        missionId: Long? = null,
        finishAction: Int = WaypointProtocol.FINISH_HOVER,
        lostAction: Int = WaypointProtocol.LOST_RETURN,
        cliSpeedMs: Double = 0.0,
    ): Boolean

    fun startMission(taskId: Long, startIndex: Int = 0): Boolean

    fun takeoff(): Boolean

    fun land(): Boolean

    fun returnToHome(): Boolean

    fun stopMission(taskId: Long): Boolean

    fun clearMission(): Boolean

    fun enableCameraTrigger(intervalMs: Int): Boolean

    fun disableCameraTrigger(): Boolean

    fun takePhoto(): Boolean

    fun startPhotoIntervalCapture(): Boolean

    fun startRecordVideo(): Boolean

    fun stopRecordVideo(): Boolean

    /**
     * Current monotonic version of the latest camera-mode heartbeat, or 0
     * when no telemetry latch is wired. Used as a baseline before sending a
     * camera interval config so a stale pre-start heartbeat cannot satisfy a
     * hard-gate confirmation.
     */
    fun cameraModeVersion(): Long

    /**
     * Latest camera-mode heartbeat, or null when none has been observed.
     */
    fun latestCameraModeStatus(): CameraModeStatusLite?

    /**
     * Block until a fresh camera-mode heartbeat (version strictly greater
     * than [baselineVersion]) satisfying [predicate] arrives, or until
     * [timeoutMs] elapses. Returns the matching status, or null on timeout.
     *
     * Implementations without a telemetry latch must return null immediately
     * (do not sleep) so trigger missions hard-fail when confirmation is
     * impossible.
     */
    fun waitForCameraModeAfter(
        baselineVersion: Long,
        timeoutMs: Long,
        predicate: (CameraModeStatusLite) -> Boolean,
    ): CameraModeStatusLite?

    /**
     * Return the last observed waypoint index from telemetry, or null if
     * no progress has been seen. Used by pause to save the resume index.
     */
    fun lastWaypointIndex(): Int?
}

class MissionProtocolHandler(
    private val uploaderProvider: () -> MissionUploader?,
    private val onStatus: (String) -> Unit = {},
    private val normalizer: MissionNormalizer = MissionNormalizer(),
    private val localSystemId: UByte = 1u,
    private val onCustomModeOverride: (customMode: UInt?, durationMs: Long) -> Unit = { _, _ -> },
    private val onArmedOverride: (armed: Boolean?, durationMs: Long) -> Unit = { _, _ -> },
    private val onFlightSettingsSafetyNudge: (reason: String) -> Unit = {},
    private val defaultCruiseSpeedMsProvider: () -> Double = { 0.0 },
    /**
     * Called when a mission is paused (via DO_PAUSE_CONTINUE or
     * DO_SET_MISSION_CURRENT with reset=1). Resets the MissionProgressTracker
     * in MavlinkUdpServer so a paused mission does not emit spurious completion.
     */
    private val onMissionPaused: () -> Unit = {},
    /**
     * Current armed state (telemetry + armed override), or null when no
     * telemetry is available. Used for the mission-resume safety gate:
     * resume is rejected while disarmed or when telemetry is absent
     * (fail-safe). Mirrors Python `_do_mission_resume`.
     *
     * Must not be called while holding this handler's [lock]: the UDP
     * dispatch path already holds the MavlinkUdpServer lock while invoking
     * [onFrame], and the provider acquires that same lock.
     */
    private val armedStateProvider: () -> Boolean? = { null },
    /**
     * Optional mission JSONL logger used to emit camera-interval hard-gate
     * lifecycle records (`camera_interval_mode_confirmed`, etc.). Mirrors the
     * `debugLogger` already passed to `WaypointUploader` / `RemoteIdManager`.
     */
    private val debugLogger: MissionDebugJsonlLogger? = null,
    /**
     * Broadcast a STATUSTEXT to the connected GCS peer. Used by the mission
     * start worker thread to report hard-gate camera-interval failures as
     * CRITICAL, since `MISSION_START` is ACKed `ACCEPTED` immediately and
     * the failure surfaces later from the background thread.
     */
    private val sendStatusText: (MavSeverity, String) -> Unit = { _, _ -> },
    // Camera interval hard-gate tuning. Overridable for tests so failure-path
    // tests do not block for the full production timeout.
    private val cameraIntervalModeConfirmTimeoutMs: Long = CAMERA_INTERVAL_MODE_CONFIRM_TIMEOUT_MS,
    private val cameraIntervalConfirmAttempts: Int = CAMERA_INTERVAL_CONFIRM_ATTEMPTS,
    /**
     * Optional override for the first-photo watchdog timeout. When null,
     * derived per-mission as `intervalMs * CAMERA_INTERVAL_FIRST_PHOTO_MULT +
     * CAMERA_INTERVAL_FIRST_PHOTO_SLACK_MS`. Tests pin this to a small value
     * so failure-path assertions do not block for a full production timeout.
     */
    private val cameraIntervalFirstPhotoTimeoutMs: Long? = null,
) {
    private val lock = Any()

    // Serializes the camera photo-interval start wire operation against
    // its state flag. Prevents a concurrent stop path from reading the
    // flag as false while a mission start thread is mid-way through
    // sending the LAPSE start trigger.
    private val intervalToggleLock = Any()

    private var pendingMissionItems: MutableList<MissionItemIntLite?> = mutableListOf()
    private var pendingMissionCount = 0
    private var pendingMissionId = 0L
    private var pendingRequestToken = 0L
    private var uploadInProgress = false
    private var uploadToken = 0L
    private var startInProgress = false
    private var startToken = 0L

    private var storedMissionItems: List<MissionItemIntLite> = emptyList()
    private var storedMissionId = 0L
    private var storedMissionTriggerConfig: CameraTriggerConfig = CameraTriggerConfig()
    private var missionPhotoIntervalActive = false
    // First-photo watchdog handle. Non-null while a watchdog thread is
    // pending; cancelled (interrupted + cleared) whenever the interval is
    // stopped for any reason (mission complete, pause, clear, superseded).
    private var intervalWatchdogThread: Thread? = null

    // Pause/resume state — guarded by lock
    private var pausedMission = false
    private var resumeStartIndex = 0

    companion object {
        private const val COPTER_MODE_AUTO = 3
        private const val COPTER_MODE_GUIDED = 4
        private const val COPTER_MODE_LOITER = 5
        private const val COPTER_MODE_RTL = 6
        private const val COPTER_MODE_SMART_RTL = 21  // ArduCopter Smart RTL — same Potensic RTH as RTL(6)
        private const val COPTER_MODE_LAND = 9
        private const val MODE_OVERRIDE_GUIDED_MS = 5_000L
        private const val MODE_OVERRIDE_AUTO_MS = 10_000L
        private const val MISSION_UPLOAD_KEEPALIVE_MS = 750L
        private const val MISSION_ITEM_REQUEST_RETRY_MS = 400L
        private const val MISSION_ITEM_REQUEST_MAX_RETRIES = 4
        private const val ARMED_OVERRIDE_ARM_MS = 30_000L
        private const val ARMED_OVERRIDE_DISARM_MS = 10_000L
        // Hard-gate camera interval mode confirmation. Relies on the camera
        // status echo of the 0x1A enable frame (arrival within ~1s in runtime
        // captures), not on periodic 0xC0 heartbeats — those are only ~1 Hz
        // while the camera is actively capturing and far sparser when idle.
        private const val CAMERA_INTERVAL_MODE_CONFIRM_TIMEOUT_MS = 3_000L
        private const val CAMERA_INTERVAL_CONFIRM_ATTEMPTS = 2
        // First-photo watchdog. After the single 0x51 start trigger we
        // passively wait for `operationCounter` (CamHeartbeat 0xC0 bytes
        // [10..11]) to advance from its pre-start baseline. If it does not
        // within `intervalMs * MULT + SLACK`, emit a CRITICAL STATUSTEXT so
        // the pilot sees the failure in QGC. The watchdog NEVER re-sends
        // 0x51 (that is a start/stop toggle — see commit 5b2510c) and does
        // NOT abort the mission (Option A: let the flight continue so a
        // photo-less survey still returns to home). Multiplier is
        // conservative pending first-photo latency data from JSONL.
        private const val CAMERA_INTERVAL_FIRST_PHOTO_MULT = 2
        private const val CAMERA_INTERVAL_FIRST_PHOTO_SLACK_MS = 1_500L
        // MAV_COMP_ID_CAMERA (100). Must match MavlinkUdpServer.CAMERA_COMPONENT_ID
        // so camera command ACKs come from the component QGC actually tracks.
        private val CAMERA_COMPONENT_ID: UByte = 100u
    }

    private enum class IntervalStopResult {
        NOT_ACTIVE,
        STOPPED,
        FAILED,
    }

    fun onMissionComplete() {
        val uploader = uploaderProvider() ?: return
        val stopResult = stopMissionPhotoIntervalCaptureIfNeeded(uploader, "Mission complete")
        if (stopResult != IntervalStopResult.NOT_ACTIVE) {
            uploader.disableCameraTrigger()
        }
    }

    fun onFrame(frame: MavFrame<out MavMessage<*>>, responder: MissionMavlinkResponder) {
        when (val message = frame.message) {
            is MissionCount -> handleMissionCount(frame, message, responder)
            is MissionItemInt -> handleMissionItemInt(frame, message, responder)
            is MissionItem -> handleMissionItem(frame, coerceMissionItemToLite(message), responder)
            is MissionClearAll -> handleMissionClearAll(frame, message, responder)
            is MissionRequestList -> handleMissionRequestList(frame, message, responder)
            is MissionRequestInt -> handleMissionRequest(frame, message.seq.toInt(), responder)
            is MissionRequest -> handleMissionRequest(frame, message.seq.toInt(), responder)
            is CommandLong -> handleCommand(frame, responder, message.targetSystem, message.command.entry, message.param1, message.param2, message.param3)
            is CommandInt -> handleCommand(frame, responder, message.targetSystem, message.command.entry, message.param1, message.param2, message.param3)
            is SetMode -> handleSetModeMsg(frame, responder, message.targetSystem, message.customMode)
        }
    }

    // Legacy SET_MODE (msg_id 11). QGC may send this instead of MAV_CMD_DO_SET_MODE
    // on older protocol paths. custom_mode carries the ArduPilot COPTER_MODE.
    // Mirrors Python _handle_set_mode_msg, which delegates to the DO_SET_MODE path.
    private fun handleSetModeMsg(
        frame: MavFrame<out MavMessage<*>>,
        responder: MissionMavlinkResponder,
        targetSystem: UByte,
        customMode: UInt,
    ) {
        if (!isForLocalTarget(targetSystem)) {
            return
        }
        handleDoSetMode(frame, responder, customMode.toFloat())
    }

    private fun handleMissionCount(
        frame: MavFrame<out MavMessage<*>>,
        message: MissionCount,
        responder: MissionMavlinkResponder,
    ) {
        val missionType = message.missionType.entry
        if (!isForLocalTarget(message.targetSystem) || !isSupportedMissionType(missionType)) {
            return
        }

        val count = message.count.toInt()
        if (count <= 0) {
            synchronized(lock) {
                clearPendingLocked()
                clearStoredForTypeLocked(missionType)
            }
            if (missionType == MavMissionType.MISSION || missionType == MavMissionType.ALL) {
                uploaderProvider()?.let { uploader ->
                    stopMissionPhotoIntervalCaptureIfNeeded(uploader, "Mission clear")
                    uploader.clearMission()
                }
            }
            onStatus("MISSION_COUNT ${missionTypeName(missionType)}: empty upload accepted")
            responder.sendMissionAck(
                frame.systemId,
                frame.componentId,
                MavMissionResult.MAV_MISSION_ACCEPTED,
                missionType ?: MavMissionType.MISSION,
            )
            return
        }

        if (missionType != null && missionType != MavMissionType.MISSION) {
            onStatus("MISSION_COUNT ${missionTypeName(missionType)}: non-mission uploads unsupported")
            responder.sendMissionAck(
                frame.systemId,
                frame.componentId,
                MavMissionResult.MAV_MISSION_UNSUPPORTED,
                missionType,
            )
            return
        }

        synchronized(lock) {
            if (uploadInProgress) {
                onStatus("MISSION_COUNT ignored: upload already in progress")
                return
            }
            if (pendingMissionCount == count && pendingMissionItems.any { it != null }) {
                onStatus("MISSION_COUNT ignored: upload already collecting items")
                return
            }
            pendingMissionCount = count
            pendingMissionItems = MutableList(count) { null }
            pendingMissionId = message.opaqueId.toLong().takeIf { it != 0L }
                ?: (System.currentTimeMillis() and 0xFFFFFFFFL)
            uploadToken += 1L
        }

        onStatus("MISSION_COUNT: $count items — requesting first")
        requestMissionItemWithRetry(frame.systemId, frame.componentId, 0, MavMissionType.MISSION, responder)
    }

    private fun handleMissionItemInt(
        frame: MavFrame<out MavMessage<*>>,
        message: MissionItemInt,
        responder: MissionMavlinkResponder,
    ) {
        if (!isForLocalTarget(message.targetSystem) || !isSupportedMissionType(message.missionType.entry)) {
            return
        }
        handleMissionItem(frame, coerceMissionItemIntToLite(message), responder)
    }

    private fun handleMissionItem(
        frame: MavFrame<out MavMessage<*>>,
        item: MissionItemIntLite,
        responder: MissionMavlinkResponder,
    ) {
        val seq = item.seq
        val requestTargetSystem = frame.systemId
        val requestTargetComponent = frame.componentId

        val nextSeq: Int?
        val completedItems: List<MissionItemIntLite>?
        val missionId: Long
        synchronized(lock) {
            if (pendingMissionCount <= 0 || pendingMissionItems.isEmpty()) {
                onStatus("Ignoring unexpected MISSION_ITEM seq=$seq (no active upload)")
                return
            }
            if (seq < 0 || seq >= pendingMissionCount) {
                onStatus("Ignoring out-of-range MISSION_ITEM seq=$seq/$pendingMissionCount")
                return
            }
            if (pendingMissionItems[seq] != null) {
                onStatus("Ignoring duplicate MISSION_ITEM seq=$seq")
                return
            }
            pendingMissionItems[seq] = item
            nextSeq = pendingMissionItems.indexOfFirst { it == null }.takeIf { it >= 0 }
            completedItems = if (nextSeq == null) pendingMissionItems.mapNotNull { it } else null
            missionId = pendingMissionId
        }

        if (completedItems == null) {
            requestMissionItemWithRetry(requestTargetSystem, requestTargetComponent, nextSeq!!, MavMissionType.MISSION, responder)
            return
        }

        val cruiseSpeedMs = resolveCruiseSpeedMs()
        val normalized = normalizer.normalizeMissionItems(completedItems, cliSpeedMs = cruiseSpeedMs)
        if (!normalized.success || normalized.waypoints.isEmpty()) {
            synchronized(lock) {
                clearPendingLocked()
            }
            onStatus("Mission rejected: ${normalized.error ?: "no navigation waypoints"}")
            responder.sendMissionAck(
                requestTargetSystem,
                requestTargetComponent,
                MavMissionResult.MAV_MISSION_ERROR,
                MavMissionType.MISSION,
            )
            return
        }

        val token: Long
        synchronized(lock) {
            clearPendingLocked()
            uploadInProgress = true
            // A new QGC upload attempt supersedes the previous mission for safety
            // as soon as the bridge starts uploading it to the drone. If the
            // Potensic upload later fails, do not leave an older mission startable
            // by a subsequent MISSION_START/AUTO command.
            storedMissionItems = emptyList()
            storedMissionId = 0L
            storedMissionTriggerConfig = CameraTriggerConfig()
            clearPauseStateLocked()
            token = uploadToken
        }
        uploaderProvider()?.let { uploader ->
            stopMissionPhotoIntervalCaptureIfNeeded(uploader, "Mission upload superseded previous mission")
        }
        onStatus("MISSION upload received (${completedItems.size} items); uploading to drone")
        startUploadThread(
            items = completedItems,
            missionId = missionId,
            token = token,
            cruiseSpeedMs = cruiseSpeedMs,
            triggerConfig = normalized.triggerConfig,
            responder = responder,
            ackTargetSystem = requestTargetSystem,
            ackTargetComponent = requestTargetComponent,
            keepaliveSeq = completedItems.last().seq,
        )
    }

    private fun handleMissionClearAll(
        frame: MavFrame<out MavMessage<*>>,
        message: MissionClearAll,
        responder: MissionMavlinkResponder,
    ) {
        val missionType = message.missionType.entry
        if (!isForLocalTarget(message.targetSystem) || !isSupportedMissionType(missionType)) {
            return
        }
        synchronized(lock) {
            uploadToken += 1L
            startToken += 1L
            clearPendingLocked()
            uploadInProgress = false
            startInProgress = false
            clearStoredForTypeLocked(missionType)
        }
        if (missionType == MavMissionType.MISSION || missionType == MavMissionType.ALL) {
            uploaderProvider()?.let { uploader ->
                stopMissionPhotoIntervalCaptureIfNeeded(uploader, "Mission clear")
                uploader.clearMission()
            }
        }
        onStatus("MISSION_CLEAR_ALL ${missionTypeName(missionType)}: cleared local state")
        responder.sendMissionAck(
            frame.systemId,
            frame.componentId,
            MavMissionResult.MAV_MISSION_ACCEPTED,
            missionType ?: MavMissionType.MISSION,
        )
    }

    private fun handleMissionRequestList(
        frame: MavFrame<out MavMessage<*>>,
        message: MissionRequestList,
        responder: MissionMavlinkResponder,
    ) {
        val missionType = message.missionType.entry
        if (!isForLocalTarget(message.targetSystem) || !isSupportedMissionType(missionType)) {
            return
        }
        if (missionType != null && missionType != MavMissionType.MISSION && missionType != MavMissionType.ALL) {
            responder.sendMissionCount(frame.systemId, frame.componentId, 0, 0, missionType)
            return
        }
        val items = synchronized(lock) { storedMissionItems }
        val missionId = synchronized(lock) { storedMissionId }
        responder.sendMissionCount(frame.systemId, frame.componentId, items.size, missionId.toInt(), MavMissionType.MISSION)
    }

    private fun handleMissionRequest(
        frame: MavFrame<out MavMessage<*>>,
        seq: Int,
        responder: MissionMavlinkResponder,
    ) {
        val item = synchronized(lock) { storedMissionItems.getOrNull(seq) }
        if (item == null) {
            responder.sendMissionAck(
                frame.systemId,
                frame.componentId,
                MavMissionResult.MAV_MISSION_INVALID_SEQUENCE,
                MavMissionType.MISSION,
            )
            return
        }
        responder.sendMissionItemInt(frame.systemId, frame.componentId, item, MavMissionType.MISSION)
    }

    // Shared dispatch for COMMAND_LONG and COMMAND_INT.
    // Mirrors Python oracle: _handle_command_int delegates to _handle_command_long.
    private fun handleCommand(
        frame: MavFrame<out MavMessage<*>>,
        responder: MissionMavlinkResponder,
        targetSystem: UByte,
        command: MavCmd?,
        param1: Float,
        param2: Float,
        param3: Float,
    ) {
        if (!isForLocalTarget(targetSystem)) {
            return
        }
        when (command) {
            MavCmd.MISSION_START -> beginMissionStart(
                frame = frame,
                responder = responder,
                ackCommand = MavCmd.MISSION_START,
                startIndex = param1.toInt().coerceAtLeast(0),
                statusPrefix = "MISSION_START",
            )
            MavCmd.DO_SET_MODE -> handleDoSetMode(frame, responder, param2)
            MavCmd.COMPONENT_ARM_DISARM -> handleArmDisarm(frame, responder, param1)
            MavCmd.NAV_TAKEOFF -> handleSimpleFlightCommand(frame, responder, MavCmd.NAV_TAKEOFF, "TAKEOFF") { it.takeoff() }
            MavCmd.NAV_LAND -> handleSimpleFlightCommand(frame, responder, MavCmd.NAV_LAND, "LAND") { it.land() }
            MavCmd.NAV_RETURN_TO_LAUNCH -> handleSimpleFlightCommand(frame, responder, MavCmd.NAV_RETURN_TO_LAUNCH, "RTL") { it.returnToHome() }
            MavCmd.IMAGE_START_CAPTURE -> handleCameraCaptureCommand(frame, responder, command, param2, param3)
            MavCmd.IMAGE_STOP_CAPTURE -> handleCameraStopCommand(frame, responder, MavCmd.IMAGE_STOP_CAPTURE)
            MavCmd.VIDEO_START_CAPTURE -> handleCameraCaptureCommand(frame, responder, command, param2, param3)
            MavCmd.VIDEO_STOP_CAPTURE -> handleCameraStopCommand(frame, responder, MavCmd.VIDEO_STOP_CAPTURE)
            MavCmd.PREFLIGHT_CALIBRATION -> {
                // Mirrors Python oracle: no-op ACK for QGC compatibility.
                onStatus("PREFLIGHT_CALIBRATION acknowledged (no-op)")
                responder.sendCommandAck(frame.systemId, frame.componentId, MavCmd.PREFLIGHT_CALIBRATION, MavResult.ACCEPTED)
            }
            MavCmd.DO_SET_MISSION_CURRENT -> {
                // param1 = requested wp index, param2 = reset flag
                // Mirrors Python oracle: param1 is ignored; reset=1 → pause, else no-op ACK.
                val reset = param2
                if (reset >= 0.5f) {
                    handleMissionPause(frame, responder, MavCmd.DO_SET_MISSION_CURRENT)
                } else {
                    onStatus("DO_SET_MISSION_CURRENT acknowledged (no-op on this drone)")
                    responder.sendCommandAck(frame.systemId, frame.componentId, MavCmd.DO_SET_MISSION_CURRENT, MavResult.ACCEPTED)
                }
            }
            MavCmd.DO_PAUSE_CONTINUE -> {
                // param1 = 0 → pause, 1 → resume
                // Mirrors Python oracle: pause stops mission and saves resume index;
                // resume restarts mission from saved index.
                val pause = param1
                if (pause < 0.5f) {
                    handleMissionPause(frame, responder, MavCmd.DO_PAUSE_CONTINUE)
                } else {
                    handleMissionResume(frame, responder, MavCmd.DO_PAUSE_CONTINUE)
                }
            }
            else -> Unit
        }
    }

    private fun handleSimpleFlightCommand(
        frame: MavFrame<out MavMessage<*>>,
        responder: MissionMavlinkResponder,
        command: MavCmd,
        label: String,
        action: (MissionUploader) -> Boolean,
    ) {
        val uploader = uploaderProvider()
        if (uploader == null) {
            onStatus("$label rejected: uploader unavailable")
            responder.sendCommandAck(frame.systemId, frame.componentId, command, MavResult.DENIED)
            return
        }
        if (!action(uploader)) {
            onStatus("$label failed: ${uploader.lastError ?: "unknown error"}")
            responder.sendCommandAck(frame.systemId, frame.componentId, command, MavResult.FAILED)
            return
        }
        onStatus("$label accepted")
        responder.sendCommandAck(frame.systemId, frame.componentId, command, MavResult.ACCEPTED)
    }

    private fun handleCameraCaptureCommand(
        frame: MavFrame<out MavMessage<*>>,
        responder: MissionMavlinkResponder,
        command: MavCmd,
        param2: Float,
        param3: Float,
    ) {
        val isImage = command == MavCmd.IMAGE_START_CAPTURE
        val intervalS = if (isImage) param2 else 0f
        val totalImages = if (isImage) param3 else 0f

        // Python oracle: burst capture (total_images > 1) is unsupported
        if (isImage && java.lang.Float.isFinite(totalImages) && totalImages > 1f) {
            onStatus("Burst capture unsupported (count=${totalImages.toInt()})")
            responder.sendCommandAck(frame.systemId, frame.componentId, command, MavResult.UNSUPPORTED, CAMERA_COMPONENT_ID)
            return
        }

        val uploader = uploaderProvider()
        if (uploader == null) {
            onStatus("Camera capture rejected: uploader unavailable")
            responder.sendCommandAck(frame.systemId, frame.componentId, command, MavResult.DENIED, CAMERA_COMPONENT_ID)
            return
        }

        val label = if (isImage) "PHOTO" else "VIDEO"
        // Direct COMMAND_LONG IMAGE_START_CAPTURE / VIDEO_START_CAPTURE is
        // owned by MavlinkUdpServer (see handleBuiltinCommandLocked), which
        // consumes those commands before they reach here.  This handler is a
        // defensive fallback for the (rare) case a camera frame is not
        // consumed by the builtin handler.  Interval capture is not offered
        // from this fallback path; interval capture is only started as part
        // of a mission upload/start via prepareCameraForMissionStart.
        val success: Boolean = if (isImage && java.lang.Float.isFinite(intervalS) && intervalS > 0f) {
            onStatus("Direct interval IMAGE_START_CAPTURE unsupported outside mission trigger")
            responder.sendCommandAck(frame.systemId, frame.componentId, command, MavResult.UNSUPPORTED, CAMERA_COMPONENT_ID)
            return
        } else if (isImage) {
            uploader.takePhoto()
        } else {
            uploader.startRecordVideo()
        }

        if (!success) {
            onStatus("$label capture failed: ${uploader.lastError ?: "unknown error"}")
            responder.sendCommandAck(frame.systemId, frame.componentId, command, MavResult.FAILED, CAMERA_COMPONENT_ID)
        } else {
            onStatus("$label capture accepted")
            responder.sendCommandAck(frame.systemId, frame.componentId, command, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
        }
    }

    private fun handleCameraStopCommand(
        frame: MavFrame<out MavMessage<*>>,
        responder: MissionMavlinkResponder,
        command: MavCmd,
    ) {
        val uploader = uploaderProvider()
        if (uploader == null) {
            onStatus("Camera stop rejected: uploader unavailable")
            responder.sendCommandAck(frame.systemId, frame.componentId, command, MavResult.DENIED, CAMERA_COMPONENT_ID)
            return
        }

        val isVideo = command == MavCmd.VIDEO_STOP_CAPTURE
        val stopVideoOk = if (isVideo) uploader.stopRecordVideo() else true
        // Mission-owned interval (if any) is stopped defensively so a stray
        // direct STOP command doesn't leave the drone in LAPSE mode.
        val stopPhotoIntervalOk = if (isVideo) true else stopMissionPhotoIntervalCaptureIfNeeded(uploader, "Camera stop") != IntervalStopResult.FAILED
        val disableOk = uploader.disableCameraTrigger()

        if (!disableOk || !stopVideoOk || !stopPhotoIntervalOk) {
            onStatus("Camera stop failed: ${uploader.lastError ?: "unknown error"}")
            responder.sendCommandAck(frame.systemId, frame.componentId, command, MavResult.FAILED, CAMERA_COMPONENT_ID)
        } else {
            onStatus("Camera stop accepted")
            responder.sendCommandAck(frame.systemId, frame.componentId, command, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
        }
    }

    // ── Mission pause / resume ──────────────────────────────────────────

    /**
     * Handle mission pause. Mirrors Python _do_mission_pause:
     * - stop mission (send Potensic stop frame)
     * - disable camera trigger
     * - save resume index from telemetry
     * - always ACK accepted (even if no active mission)
     */
    private fun handleMissionPause(
        frame: MavFrame<out MavMessage<*>>,
        responder: MissionMavlinkResponder,
        ackCommand: MavCmd,
    ) {
        val uploader = uploaderProvider()
        if (uploader == null) {
            onStatus("Mission pause rejected: uploader unavailable")
            responder.sendCommandAck(frame.systemId, frame.componentId, ackCommand, MavResult.DENIED)
            return
        }

        val missionId: Long
        val resumeIndex: Int
        val triggerEnabled: Boolean
        synchronized(lock) {
            // Invalidate any in-flight start thread
            startInProgress = false
            startToken += 1L

            missionId = storedMissionId
            triggerEnabled = storedMissionTriggerConfig.enabled
            if (missionId != 0L) {
                resumeIndex = uploader.lastWaypointIndex()?.coerceAtLeast(0) ?: 0
                pausedMission = true
                resumeStartIndex = resumeIndex
            } else {
                resumeIndex = 0
                clearPauseStateLocked()
            }
        }

        if (missionId != 0L) {
            uploader.stopMission(missionId)
        }
        stopMissionPhotoIntervalCaptureIfNeeded(uploader, "Mission paused")
        // Mirrors Python _reset_camera_trigger: only reset the camera to
        // single-shot when the mission actually armed a trigger. An
        // unconditional disable would also kill a manual video recording.
        if (triggerEnabled) {
            uploader.disableCameraTrigger()
        }

        onStatus("Mission paused (resume_index=$resumeIndex)")
        onMissionPaused()
        responder.sendCommandAck(frame.systemId, frame.componentId, ackCommand, MavResult.ACCEPTED)
    }

    /**
     * Handle mission resume. Mirrors Python _do_mission_resume:
     * - restart mission from saved resume index (or 0 if not paused)
     * - reject if upload/start in progress
     * - reject with DENIED when the drone is not armed (or telemetry is
     *   absent — fail-safe), with a STATUSTEXT warning
     */
    private fun handleMissionResume(
        frame: MavFrame<out MavMessage<*>>,
        responder: MissionMavlinkResponder,
        ackCommand: MavCmd,
    ) {
        val startIndex: Int
        synchronized(lock) {
            if (uploadInProgress) {
                onStatus("Mission resume rejected: upload in progress")
                responder.sendCommandAck(frame.systemId, frame.componentId, ackCommand, MavResult.TEMPORARILY_REJECTED)
                return
            }
            if (startInProgress) {
                onStatus("Mission resume rejected: start already in progress")
                responder.sendCommandAck(frame.systemId, frame.componentId, ackCommand, MavResult.TEMPORARILY_REJECTED)
                return
            }
            if (storedMissionId == 0L) {
                onStatus("Mission resume rejected: no stored mission")
                responder.sendCommandAck(frame.systemId, frame.componentId, ackCommand, MavResult.DENIED)
                return
            }
            startIndex = if (pausedMission) resumeStartIndex else 0
        }

        // Armed gating (mirrors Python _do_mission_resume): reject resume
        // while disarmed, and treat absent telemetry as not armed.
        // Checked outside the handler lock: the provider takes the
        // MavlinkUdpServer lock, which the UDP dispatch path already holds
        // while calling onFrame (re-entrant there, but a deadlock hazard if
        // combined with the handler lock).
        if (armedStateProvider() != true) {
            onStatus("Mission resume rejected: drone not armed")
            responder.sendStatusText(MavSeverity.WARNING, "Mission resume rejected: drone not armed")
            responder.sendCommandAck(frame.systemId, frame.componentId, ackCommand, MavResult.DENIED)
            return
        }

        beginMissionStart(
            frame = frame,
            responder = responder,
            ackCommand = ackCommand,
            startIndex = startIndex,
            statusPrefix = "DO_PAUSE_CONTINUE RESUME",
        )
    }

    private fun handleArmDisarm(
        frame: MavFrame<out MavMessage<*>>,
        responder: MissionMavlinkResponder,
        param1: Float,
    ) {
        val arm = param1 >= 0.5f
        if (arm) {
            onFlightSettingsSafetyNudge("arm")
            onArmedOverride(true, ARMED_OVERRIDE_ARM_MS)
            onStatus("ARM acknowledged (RC-controlled, faking armed state)")
        } else {
            onArmedOverride(false, ARMED_OVERRIDE_DISARM_MS)
            onStatus("DISARM acknowledged (RC-controlled, faking disarmed state)")
        }
        responder.sendCommandAck(frame.systemId, frame.componentId, MavCmd.COMPONENT_ARM_DISARM, MavResult.ACCEPTED)
    }

    private fun handleDoSetMode(
        frame: MavFrame<out MavMessage<*>>,
        responder: MissionMavlinkResponder,
        param2: Float,
    ) {
        val customMode = param2.toInt()
        when (customMode) {
            COPTER_MODE_GUIDED -> {
                onFlightSettingsSafetyNudge("guided")
                onCustomModeOverride(COPTER_MODE_GUIDED.toUInt(), MODE_OVERRIDE_GUIDED_MS)
                onStatus("DO_SET_MODE GUIDED accepted")
                responder.sendCommandAck(frame.systemId, frame.componentId, MavCmd.DO_SET_MODE, MavResult.ACCEPTED)
            }
            COPTER_MODE_AUTO -> {
                onCustomModeOverride(COPTER_MODE_AUTO.toUInt(), MODE_OVERRIDE_AUTO_MS)
                beginMissionStart(
                    frame = frame,
                    responder = responder,
                    ackCommand = MavCmd.DO_SET_MODE,
                    startIndex = 0,
                    statusPrefix = "DO_SET_MODE AUTO",
                )
            }
            COPTER_MODE_LOITER -> {
                onStatus("DO_SET_MODE LOITER accepted")
                responder.sendCommandAck(frame.systemId, frame.componentId, MavCmd.DO_SET_MODE, MavResult.ACCEPTED)
            }
            COPTER_MODE_RTL, COPTER_MODE_SMART_RTL -> {
                onCustomModeOverride(null, 0L)
                handleSimpleFlightCommand(
                    frame = frame,
                    responder = responder,
                    command = MavCmd.DO_SET_MODE,
                    label = "DO_SET_MODE RTL",
                    action = { it.returnToHome() },
                )
            }
            COPTER_MODE_LAND -> {
                onCustomModeOverride(null, 0L)
                handleSimpleFlightCommand(
                    frame = frame,
                    responder = responder,
                    command = MavCmd.DO_SET_MODE,
                    label = "DO_SET_MODE LAND",
                    action = { it.land() },
                )
            }
            else -> {
                onStatus("DO_SET_MODE custom_mode=$customMode accepted (no-op)")
                responder.sendCommandAck(frame.systemId, frame.componentId, MavCmd.DO_SET_MODE, MavResult.ACCEPTED)
            }
        }
    }

    private fun beginMissionStart(
        frame: MavFrame<out MavMessage<*>>,
        responder: MissionMavlinkResponder,
        ackCommand: MavCmd,
        startIndex: Int,
        statusPrefix: String,
    ): Boolean {
        val uploader = uploaderProvider()
        val missionId: Long
        val token: Long
        val triggerConfig: CameraTriggerConfig
        synchronized(lock) {
            missionId = storedMissionId
            triggerConfig = storedMissionTriggerConfig
            if (missionId == 0L || uploader == null) {
                responder.sendCommandAck(frame.systemId, frame.componentId, ackCommand, MavResult.DENIED)
                return false
            }
            if (uploadInProgress) {
                onStatus("$statusPrefix rejected: upload in progress")
                responder.sendCommandAck(frame.systemId, frame.componentId, ackCommand, MavResult.TEMPORARILY_REJECTED)
                return false
            }
            if (startInProgress) {
                onStatus("$statusPrefix rejected: start already in progress")
                responder.sendCommandAck(frame.systemId, frame.componentId, ackCommand, MavResult.TEMPORARILY_REJECTED)
                return false
            }
            startInProgress = true
            startToken += 1L
            token = startToken
            clearPauseStateLocked()
        }

        val confirmedUploader = uploader ?: run {
            responder.sendCommandAck(frame.systemId, frame.componentId, ackCommand, MavResult.DENIED)
            return false
        }
        onFlightSettingsSafetyNudge(statusPrefix)
        onStatus("$statusPrefix requested: mission_id=$missionId start_index=$startIndex")
        responder.sendCommandAck(frame.systemId, frame.componentId, ackCommand, MavResult.ACCEPTED)
        startMissionThread(
            missionId = missionId,
            startIndex = startIndex,
            uploader = confirmedUploader,
            token = token,
            statusPrefix = statusPrefix,
            triggerConfig = triggerConfig,
        )
        return true
    }

    private fun startUploadThread(
        items: List<MissionItemIntLite>,
        missionId: Long,
        token: Long,
        cruiseSpeedMs: Double,
        triggerConfig: CameraTriggerConfig,
        responder: MissionMavlinkResponder,
        ackTargetSystem: UByte,
        ackTargetComponent: UByte,
        keepaliveSeq: Int,
    ) {
        Thread({
            val uploader = uploaderProvider()
            if (uploader == null) {
                val shouldReply = synchronized(lock) {
                    if (token == uploadToken) {
                        uploadInProgress = false
                        true
                    } else {
                        false
                    }
                }
                if (shouldReply) {
                    onStatus("Mission upload failed: uploader unavailable")
                    responder.sendMissionAck(
                        ackTargetSystem,
                        ackTargetComponent,
                        MavMissionResult.MAV_MISSION_DENIED,
                        MavMissionType.MISSION,
                    )
                }
                return@Thread
            }

            var ok = false
            var error: String? = null
            val worker = Thread({
                ok = uploader.upload(items, missionId = missionId, cliSpeedMs = cruiseSpeedMs)
                error = uploader.lastError
            }, "MissionUploadPotensic")
            worker.start()

            while (worker.isAlive) {
                worker.join(MISSION_UPLOAD_KEEPALIVE_MS)
                if (worker.isAlive) {
                    val shouldKeepAlive = synchronized(lock) {
                        token == uploadToken && uploadInProgress
                    }
                    if (!shouldKeepAlive) {
                        return@Thread
                    }
                    // QGC gives only ~1500ms for the final MISSION_ACK after the
                    // last item. Requesting the already-sent final item is a
                    // protocol-valid keepalive: QGC resends it and restarts its
                    // AckMissionRequest timeout while the Potensic upload is still
                    // in progress.
                    responder.requestMissionItem(
                        ackTargetSystem,
                        ackTargetComponent,
                        keepaliveSeq,
                        MavMissionType.MISSION,
                    )
                }
            }
            // Ensure the upload worker's ok/error writes are visible even if it
            // completed before the first isAlive check and the loop never joined.
            worker.join()

            val shouldReply = synchronized(lock) {
                if (token != uploadToken) {
                    false
                } else {
                    uploadInProgress = false
                    if (ok) {
                        storedMissionItems = items
                        storedMissionId = missionId
                        storedMissionTriggerConfig = triggerConfig
                        clearPauseStateLocked()
                    }
                    true
                }
            }
            if (!shouldReply) {
                return@Thread
            }

            if (ok) {
                onStatus("Mission upload complete: ${items.size} items (mission_id=$missionId)")
                responder.sendMissionAck(
                    ackTargetSystem,
                    ackTargetComponent,
                    MavMissionResult.MAV_MISSION_ACCEPTED,
                    MavMissionType.MISSION,
                )
            } else {
                onStatus("Mission upload failed: ${error ?: "unknown error"}")
                responder.sendMissionAck(
                    ackTargetSystem,
                    ackTargetComponent,
                    MavMissionResult.MAV_MISSION_ERROR,
                    MavMissionType.MISSION,
                )
            }
        }, "MissionUpload").start()
    }

    private fun startMissionThread(
        missionId: Long,
        startIndex: Int,
        uploader: MissionUploader,
        token: Long,
        statusPrefix: String,
        triggerConfig: CameraTriggerConfig,
    ) {
        Thread({
            val prepError = prepareCameraForMissionStart(uploader, triggerConfig, statusPrefix)
            val ok = if (prepError == null) uploader.startMission(missionId, startIndex) else false
            val error = prepError ?: uploader.lastError
            val shouldReply = synchronized(lock) {
                if (token != startToken) {
                    false
                } else {
                    startInProgress = false
                    true
                }
            }
            if (!shouldReply) {
                // Defensive cleanup: our start was superseded (pause/clear/
                // new upload). Those code paths already call
                // stopMissionPhotoIntervalCaptureIfNeeded, but the interval
                // lock ensures they either saw our start trigger and cleaned
                // it up, or they will observe the flag we set and clean up on
                // the next call. Calling it here is idempotent: it is a no-op
                // when the flag is already false and safe when true.
                if (triggerConfig.enabled && prepError == null) {
                    stopMissionPhotoIntervalCaptureIfNeeded(uploader, "$statusPrefix superseded cleanup")
                    uploader.disableCameraTrigger()
                }
                return@Thread
            }
            if (ok) {
                onStatus("$statusPrefix confirmed: mission_id=$missionId")
            } else {
                if (triggerConfig.enabled && prepError == null) {
                    stopMissionPhotoIntervalCaptureIfNeeded(uploader, "$statusPrefix cleanup")
                    uploader.disableCameraTrigger()
                }
                onStatus("$statusPrefix failed: ${error ?: "unknown error"}")
            }
        }, "MissionStart").start()
    }

    private fun prepareCameraForMissionStart(
        uploader: MissionUploader,
        triggerConfig: CameraTriggerConfig,
        statusPrefix: String,
    ): String? {
        if (!triggerConfig.enabled) {
            stopMissionPhotoIntervalCaptureIfNeeded(uploader, "$statusPrefix pre-start")
            return if (uploader.disableCameraTrigger()) {
                onStatus("$statusPrefix camera trigger disabled before mission start")
                null
            } else {
                "camera trigger disable failed: ${uploader.lastError ?: "unknown error"}"
            }
        }

        val intervalMs = triggerConfig.intervalMs.coerceIn(
            WaypointProtocol.TRIGGER_INTERVAL_MIN_MS,
            WaypointProtocol.TRIGGER_INTERVAL_MAX_MS,
        )

        // Phase 1: confirm interval-photo mode (workMode=1 subMode=1).
        var modeConfirmed: Boolean = false
        for (attempt in 1..cameraIntervalConfirmAttempts) {
            // Capture baseline before sending so a heartbeat that arrives as
            // a synchronous side effect of enableCameraTrigger still counts.
            val modeBaseline = uploader.cameraModeVersion()
            if (!uploader.enableCameraTrigger(intervalMs)) {
                onStatus("$statusPrefix camera trigger enable failed (attempt $attempt): ${uploader.lastError ?: "unknown error"}")
                continue
            }
            onStatus("$statusPrefix camera trigger enabled: interval=${intervalMs}ms source=${triggerConfig.source} (attempt $attempt)")
            val confirmed = uploader.waitForCameraModeAfter(
                modeBaseline,
                cameraIntervalModeConfirmTimeoutMs,
            ) { it.isPhotoIntervalMode() }
            if (confirmed != null) {
                debugLogger?.logInternalEvent(
                    event = "camera_interval_mode_confirmed",
                    source = statusPrefix,
                    fields = linkedMapOf(
                        "attempt" to attempt,
                        "work_mode" to confirmed.workModeCode,
                        "sub_mode" to confirmed.subModeCode,
                    ),
                )
                modeConfirmed = true
                break
            }
            val latest = uploader.latestCameraModeStatus()
            debugLogger?.logInternalEvent(
                event = "camera_interval_confirm_timeout",
                source = statusPrefix,
                fields = linkedMapOf(
                    "phase" to "mode",
                    "attempt" to attempt,
                    "timeout_ms" to cameraIntervalModeConfirmTimeoutMs,
                    "latest_work_mode" to latest?.workModeCode,
                    "latest_work_mode_label" to latest?.workModeLabel(),
                    "latest_sub_mode" to latest?.subModeCode,
                    "latest_capture_state" to latest?.captureStateLabel(),
                    "latest_active" to latest?.active,
                    "latest_operation_counter" to latest?.operationCounter,
                    "latest_sd_card_state" to latest?.sdCardStateCode,
                    "latest_result" to latest?.resultCode,
                    "latest_reserved_hex" to latest?.reservedHex,
                    "latest_raw_payload_hex" to latest?.rawPayloadHex,
                ),
            )
        }
        if (!modeConfirmed) {
            // disableCameraTrigger sends mode=photo/sub=single. Acceptable for
            // trigger missions (always photo-mode entries) even if the drone
            // was in recording mode before the attempt.
            uploader.disableCameraTrigger()
            debugLogger?.logInternalEvent(
                event = "camera_interval_start_failed",
                source = statusPrefix,
                fields = linkedMapOf("phase" to "mode", "error" to "mode not confirmed"),
            )
            val msg = "Camera interval mode not confirmed; mission not started"
            onStatus("$statusPrefix $msg")
            sendStatusText(MavSeverity.CRITICAL, msg)
            return msg
        }

        // Phase 2: send exactly ONE LAPSE start trigger (media 0x51).
        //
        // Evidence (atom_captures/aoa_photo_interval_2s.log, official app):
        // 0x51 is a START/STOP TOGGLE in lapse mode — the official app's
        // second 0x51 froze the photo counter and stopped autonomous capture.
        // A 2026-08-24 bridge session retried 0x51 after a 3s active-confirm
        // timeout (< one interval period) and produced exactly one photo.
        // Therefore: never re-send 0x51. sendFrame only enqueues on the USB TX
        // queue (no drone ACK wait); a successful enqueue plus confirmed lapse
        // mode (0x1A echo) counts as started. `active` pulses and the
        // operation counter are telemetry only, not a start gate.
        if (!startMissionPhotoIntervalCaptureUnderLock(uploader)) {
            uploader.disableCameraTrigger()
            debugLogger?.logInternalEvent(
                event = "camera_interval_start_failed",
                source = statusPrefix,
                fields = linkedMapOf(
                    "phase" to "trigger",
                    "error" to (uploader.lastError ?: "start trigger not sent"),
                ),
            )
            val msg = "Camera interval start trigger send failed; mission not started"
            onStatus("$statusPrefix $msg")
            sendStatusText(MavSeverity.CRITICAL, msg)
            return msg
        }
        debugLogger?.logInternalEvent(
            event = "camera_interval_start_sent",
            source = statusPrefix,
            fields = linkedMapOf("attempts" to 1),
        )

        startFirstPhotoWatchdog(uploader, intervalMs, statusPrefix)

        onStatus("$statusPrefix camera interval started")
        return null
    }

    /**
     * Passive watchdog: after the single 0x51 start trigger, wait for
     * `operationCounter` to advance. On timeout, emit a CRITICAL STATUSTEXT
     * so the pilot sees the failure. Does NOT re-send 0x51 and does NOT
     * abort the mission (Option A). Cancellable via [cancelIntervalWatchdog]
     * from any mission-end path.
     */
    private fun startFirstPhotoWatchdog(
        uploader: MissionUploader,
        intervalMs: Int,
        statusPrefix: String,
    ) {
        val baseline = uploader.latestCameraModeStatus()
        val baselineOpCounter = baseline?.operationCounter ?: 0
        val baselineVersion = uploader.cameraModeVersion()
        val baselineSdCard = baseline?.sdCardStateCode
        // NOTE: sdCardStateCode value mapping ("ready" vs "not ready") is
        // not yet decoded from captures. Logged here for post-flight triage
        // but not used as a precondition. TODO: once mapping is known, add
        // an early failure for the "card missing / full" case in phase 2.
        val timeoutMs = cameraIntervalFirstPhotoTimeoutMs
            ?: (intervalMs.toLong() * CAMERA_INTERVAL_FIRST_PHOTO_MULT + CAMERA_INTERVAL_FIRST_PHOTO_SLACK_MS)

        val worker = Thread({
            val startNs = System.nanoTime()
            val confirmed = try {
                uploader.waitForCameraModeAfter(baselineVersion, timeoutMs) {
                    it.operationCounter != baselineOpCounter
                }
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (Thread.currentThread().isInterrupted) {
                return@Thread
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            // Only act if we are still the current watchdog. Prevents a
            // late-firing timeout from a superseded start from stomping on
            // fresh state.
            val stillCurrent = synchronized(lock) {
                intervalWatchdogThread === Thread.currentThread()
            }
            if (!stillCurrent) {
                return@Thread
            }
            if (confirmed != null) {
                debugLogger?.logInternalEvent(
                    event = "camera_interval_first_photo_confirmed",
                    source = statusPrefix,
                    fields = linkedMapOf(
                        "latency_ms" to elapsedMs,
                        "operation_counter" to confirmed.operationCounter,
                        "baseline_op_counter" to baselineOpCounter,
                    ),
                )
            } else {
                debugLogger?.logInternalEvent(
                    event = "camera_interval_no_photos",
                    source = statusPrefix,
                    fields = linkedMapOf(
                        "timeout_ms" to timeoutMs,
                        "interval_ms" to intervalMs,
                        "baseline_op_counter" to baselineOpCounter,
                        "sd_card_state" to (baselineSdCard ?: -1),
                    ),
                )
                onStatus("$statusPrefix camera interval: no photos detected within ${timeoutMs}ms")
                // CRITICAL — but do not abort the mission. Pilot sees the
                // warning in QGC and can decide to abort/RTL manually.
                sendStatusText(MavSeverity.CRITICAL, "Interval capture not producing photos")
            }
            synchronized(lock) {
                if (intervalWatchdogThread === Thread.currentThread()) {
                    intervalWatchdogThread = null
                }
            }
        }, "CameraIntervalFirstPhotoWatchdog").apply { isDaemon = true }

        synchronized(lock) {
            // Defensive: cancel any prior watchdog before installing ours.
            intervalWatchdogThread?.interrupt()
            intervalWatchdogThread = worker
        }
        worker.start()
    }

    private fun cancelIntervalWatchdog() {
        val t = synchronized(lock) {
            val current = intervalWatchdogThread
            intervalWatchdogThread = null
            current
        }
        t?.interrupt()
    }

    private fun resolveCruiseSpeedMs(): Double {
        val speedMs = defaultCruiseSpeedMsProvider()
        return if (speedMs.isFinite() && speedMs > 0.0) speedMs else 0.0
    }

    private fun stopMissionPhotoIntervalCaptureIfNeeded(
        uploader: MissionUploader,
        statusPrefix: String,
    ): IntervalStopResult {
        // Serialize against startPhotoIntervalCaptureUnderLock so the flag
        // read happens atomically w.r.t. any in-flight start trigger.
        synchronized(intervalToggleLock) {
            val shouldStop = synchronized(lock) {
                if (missionPhotoIntervalActive) {
                    missionPhotoIntervalActive = false
                    true
                } else {
                    false
                }
            }
            if (!shouldStop) {
                // Still cancel any pending watchdog. A watchdog may have
                // been armed even when the flag was already cleared by a
                // racing stop path; interrupting a null-or-dead thread is
                // a no-op.
                cancelIntervalWatchdog()
                return IntervalStopResult.NOT_ACTIVE
            }
            cancelIntervalWatchdog()
            onStatus("$statusPrefix camera interval stopped")
            return IntervalStopResult.STOPPED
        }
    }

    /**
     * Send the LAPSE start trigger and set the mission interval-active flag
     * atomically w.r.t. [stopMissionPhotoIntervalCaptureIfNeeded]. Returns
     * true when the drone ACKs the trigger.
     */
    private fun startMissionPhotoIntervalCaptureUnderLock(uploader: MissionUploader): Boolean {
        synchronized(intervalToggleLock) {
            val ok = uploader.startPhotoIntervalCapture()
            if (ok) {
                synchronized(lock) { missionPhotoIntervalActive = true }
            }
            return ok
        }
    }

    private fun requestMissionItemWithRetry(
        targetSystem: UByte,
        targetComponent: UByte,
        seq: Int,
        missionType: MavMissionType,
        responder: MissionMavlinkResponder,
    ) {
        val token = synchronized(lock) {
            pendingRequestToken += 1L
            pendingRequestToken
        }
        responder.requestMissionItem(targetSystem, targetComponent, seq, missionType)

        Thread({
            var retries = 0
            while (retries < MISSION_ITEM_REQUEST_MAX_RETRIES) {
                try {
                    Thread.sleep(MISSION_ITEM_REQUEST_RETRY_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }

                val shouldRetry = synchronized(lock) {
                    pendingRequestToken == token &&
                        pendingMissionCount > 0 &&
                        seq in pendingMissionItems.indices &&
                        pendingMissionItems[seq] == null
                }
                if (!shouldRetry) {
                    return@Thread
                }

                retries += 1
                onStatus("MISSION_ITEM seq=$seq request retry $retries")
                responder.requestMissionItem(targetSystem, targetComponent, seq, missionType)
            }
        }, "MissionItemRequestRetry-$seq").apply {
            isDaemon = true
            start()
        }
    }

    private fun clearPendingLocked() {
        pendingMissionItems = mutableListOf()
        pendingMissionCount = 0
        pendingMissionId = 0L
        pendingRequestToken += 1L
    }

    private fun clearPauseStateLocked() {
        pausedMission = false
        resumeStartIndex = 0
    }

    private fun clearStoredForTypeLocked(type: MavMissionType?) {
        when (type) {
            null, MavMissionType.MISSION -> {
                storedMissionItems = emptyList()
                storedMissionId = 0L
                storedMissionTriggerConfig = CameraTriggerConfig()
                clearPauseStateLocked()
            }
            MavMissionType.ALL -> {
                storedMissionItems = emptyList()
                storedMissionId = 0L
                storedMissionTriggerConfig = CameraTriggerConfig()
                clearPauseStateLocked()
            }
            MavMissionType.FENCE,
            MavMissionType.RALLY,
                -> Unit
        }
    }

    private fun missionTypeName(type: MavMissionType?): String = type?.name ?: "MISSION"

    private fun isForLocalTarget(targetSystem: UByte): Boolean =
        targetSystem == 0.toUByte() || targetSystem == localSystemId

    private fun isSupportedMissionType(type: MavMissionType?): Boolean =
        type == null || type == MavMissionType.MISSION || type == MavMissionType.FENCE || type == MavMissionType.RALLY || type == MavMissionType.ALL

    private fun coerceMissionItemIntToLite(message: MissionItemInt): MissionItemIntLite = MissionItemIntLite(
        targetSystem = message.targetSystem.toInt(),
        targetComponent = message.targetComponent.toInt(),
        seq = message.seq.toInt(),
        frame = message.frame.value.toInt(),
        command = message.command.value.toInt(),
        current = message.current.toInt(),
        autocontinue = message.autocontinue.toInt(),
        param1 = message.param1.toDouble(),
        param2 = message.param2.toDouble(),
        param3 = message.param3.toDouble(),
        param4 = message.param4.toDouble(),
        x = message.x,
        y = message.y,
        z = message.z.toDouble(),
    )

    private fun coerceMissionItemToLite(message: MissionItem): MissionItemIntLite {
        val rawX = if (message.x.isFinite()) message.x else 0f
        val rawY = if (message.y.isFinite()) message.y else 0f
        val rawZ = if (message.z.isFinite()) message.z else 0f
        return MissionItemIntLite(
            targetSystem = message.targetSystem.toInt(),
            targetComponent = message.targetComponent.toInt(),
            seq = message.seq.toInt(),
            frame = message.frame.value.toInt(),
            command = message.command.value.toInt(),
            current = message.current.toInt(),
            autocontinue = message.autocontinue.toInt(),
            param1 = message.param1.toDouble(),
            param2 = message.param2.toDouble(),
            param3 = message.param3.toDouble(),
            param4 = message.param4.toDouble(),
            x = (rawX * 1e7f).roundToInt(),
            y = (rawY * 1e7f).roundToInt(),
            z = rawZ.toDouble(),
        )
    }
}
