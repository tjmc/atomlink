package com.atomlink.aoabridge.mission

import com.atomlink.aoabridge.telemetry.CameraModeStatusLite

fun interface MissionFrameSender {
    fun sendFrame(frame: ByteArray): Boolean
}

class WaypointUploader(
    private val frameSender: MissionFrameSender,
    private val telemetryLatch: MissionTelemetryLatch? = null,
    private val debugLogger: MissionDebugJsonlLogger? = null,
    private val normalizer: MissionNormalizer = MissionNormalizer(),
    private val ackTimeoutMs: Long = 5000,
    private val missionStartTimeoutMs: Long = 8000,
    private val maxRetries: Int = 3,
) : MissionUploader {
    override var lastError: String? = null
        private set

    var lastTriggerConfig: CameraTriggerConfig = CameraTriggerConfig()
        private set

    var lastWaypointCount: Int = 0
        private set

    var lastRequiresTakeoff: Boolean = false
        private set

    override fun upload(
        missionItems: List<MissionItemIntLite>,
        missionId: Long?,
        finishAction: Int,
        lostAction: Int,
        cliSpeedMs: Double,
    ): Boolean {
        lastError = null
        lastWaypointCount = 0
        lastRequiresTakeoff = false
        lastTriggerConfig = CameraTriggerConfig()
        telemetryLatch?.reset()

        if (missionItems.isEmpty()) {
            lastError = "Empty mission"
            return false
        }

        val normalized = normalizer.normalizeMissionItems(
            items = missionItems,
            cliSpeedMs = cliSpeedMs,
            cliFinishAction = finishAction,
            cliLostAction = lostAction,
        )
        if (!normalized.success) {
            lastError = normalized.error
            return false
        }

        val count = normalized.waypoints.size
        if (count == 0) {
            lastError = "No navigation waypoints to upload"
            return false
        }

        val effectiveMissionId = missionId ?: (System.currentTimeMillis() and 0xFFFFFFFFL)
        val wpBinaries = normalized.waypoints.map { WaypointProtocol.encodeWaypoint(it) }

        lastTriggerConfig = normalized.triggerConfig
        lastWaypointCount = count
        lastRequiresTakeoff = normalized.requiresTakeoff

        val headPayload = WaypointProtocol.encodeHead(
            missionId = effectiveMissionId,
            count = count,
            start = 0,
            finishAction = normalized.finishAction,
            lostAction = normalized.lostAction,
        )
        val headFrame = WaypointProtocol.buildKFrameWithSub(
            WaypointProtocol.CMD_MEDIA,
            WaypointProtocol.SUB_WAYPOINT_HEAD,
            headPayload,
        )

        val headVersion = telemetryLatch?.headAckVersion() ?: 0L
        if (!frameSender.sendFrame(headFrame)) {
            lastError = "Failed to send waypoint head frame"
            return false
        }

        val headAck = telemetryLatch?.waitForHeadAck(headVersion, ackTimeoutMs)
        if (headAck != null && !headAck.success) {
            lastError = "Head upload rejected (error_code=${headAck.errorCode})"
            return false
        }

        var offset = 0
        var retries = 0
        while (offset < count) {
            val batch = wpBinaries.subList(offset, minOf(count, offset + WaypointProtocol.WAYPOINT_BATCH_SIZE))
            val dataPayload = WaypointProtocol.encodeDataBatch(offset, batch)
            val dataFrame = WaypointProtocol.buildKFrameWithSub(
                WaypointProtocol.CMD_MEDIA,
                WaypointProtocol.SUB_WAYPOINT_DATA,
                dataPayload,
            )

            val dataVersion = telemetryLatch?.dataAckVersion() ?: 0L
            if (!frameSender.sendFrame(dataFrame)) {
                lastError = "Failed to send waypoint data frame"
                return false
            }

            val ack = telemetryLatch?.waitForDataAck(dataVersion, ackTimeoutMs)
            if (ack == null) {
                retries += 1
                if (retries >= maxRetries) {
                    lastError = "No data ACK after $maxRetries retries"
                    return false
                }
                continue
            }

            if (!ack.success) {
                if (ack.startIndex > offset) {
                    // Drone NACK'd but advanced us — waypoints accepted through startIndex
                    retries = 0
                    offset = ack.startIndex.coerceIn(0, count - 1)
                    continue
                }
                // Same-offset or backwards NACK — genuine retry
                retries += 1
                if (retries >= maxRetries) {
                    lastError = "Data upload failed at offset $offset after $maxRetries retries (error_code=${ack.errorCode})"
                    return false
                }
                offset = ack.startIndex.coerceIn(0, count - 1)
                continue
            }

            retries = 0
            offset += batch.size
        }

        return true
    }

    override fun startMission(taskId: Long, startIndex: Int): Boolean {
        lastError = null
        val startFrame = WaypointProtocol.buildMissionStartFrame(taskId, startIndex)
        val latch = telemetryLatch
        val baseline = latch?.missionStartBaseline()

        if (!frameSender.sendFrame(startFrame)) {
            lastError = "Failed to send mission start frame"
            debugLogger?.logMissionStartFailed(
                missionId = taskId,
                startIndex = startIndex,
                source = "send_failure",
                error = lastError!!,
            )
            return false
        }

        if (latch == null || baseline == null) {
            debugLogger?.logMissionStartConfirmed(
                missionId = taskId,
                startIndex = startIndex,
                source = "frame_sent_no_latch",
            )
            return true
        }

        return when (val confirmation = latch.waitForMissionStartConfirmation(taskId, baseline, missionStartTimeoutMs)) {
            null -> {
                lastError = "Mission start confirmation timeout"
                debugLogger?.logMissionStartFailed(
                    missionId = taskId,
                    startIndex = startIndex,
                    source = "timeout",
                    error = lastError!!,
                )
                false
            }
            else -> when (confirmation.source) {
                MissionTelemetryLatch.MissionStartConfirmation.Source.TASK_ACK,
                MissionTelemetryLatch.MissionStartConfirmation.Source.PROGRESS,
                MissionTelemetryLatch.MissionStartConfirmation.Source.FLIGHT_STATE,
                    -> {
                        debugLogger?.logMissionStartConfirmed(
                            missionId = taskId,
                            startIndex = startIndex,
                            source = confirmation.source.toLogSource(),
                            fields = confirmation.toLogFields(),
                        )
                        true
                    }
                MissionTelemetryLatch.MissionStartConfirmation.Source.TASK_ACK_REJECTED -> {
                    lastError = "Mission start rejected (ack_status=${confirmation.taskAck?.ackStatus ?: -1})"
                    debugLogger?.logMissionStartFailed(
                        missionId = taskId,
                        startIndex = startIndex,
                        source = confirmation.source.toLogSource(),
                        error = lastError!!,
                        fields = confirmation.toLogFields(),
                    )
                    false
                }
            }
        }
    }

    override fun takeoff(): Boolean {
        lastError = null
        if (!frameSender.sendFrame(WaypointProtocol.buildTakeoffFrame())) {
            lastError = "Failed to send takeoff frame"
            return false
        }
        return true
    }

    override fun land(): Boolean {
        lastError = null
        if (!frameSender.sendFrame(WaypointProtocol.buildLandFrame())) {
            lastError = "Failed to send land frame"
            return false
        }
        return true
    }

    override fun returnToHome(): Boolean {
        lastError = null
        if (!frameSender.sendFrame(WaypointProtocol.buildReturnToHomeFrame())) {
            lastError = "Failed to send return-to-home frame"
            return false
        }
        return true
    }

    override fun stopMission(taskId: Long): Boolean =
        frameSender.sendFrame(WaypointProtocol.buildMissionStopFrame(taskId))

    override fun clearMission(): Boolean =
        frameSender.sendFrame(WaypointProtocol.buildMissionClearFrame())

    override fun enableCameraTrigger(intervalMs: Int): Boolean =
        frameSender.sendFrame(WaypointProtocol.buildCameraTriggerEnableFrame(intervalMs))

    override fun disableCameraTrigger(): Boolean =
        frameSender.sendFrame(WaypointProtocol.buildCameraTriggerDisableFrame())

    override fun takePhoto(): Boolean =
        frameSender.sendFrame(WaypointProtocol.buildTakePhotoFrame())

    override fun startPhotoIntervalCapture(): Boolean =
        frameSender.sendFrame(WaypointProtocol.buildPhotoIntervalStartFrame())

    override fun startRecordVideo(): Boolean =
        frameSender.sendFrame(WaypointProtocol.buildRecordVideoFrame(start = true))

    override fun stopRecordVideo(): Boolean =
        frameSender.sendFrame(WaypointProtocol.buildRecordVideoFrame(start = false))

    override fun cameraModeVersion(): Long =
        telemetryLatch?.cameraModeVersion() ?: 0L

    override fun latestCameraModeStatus(): CameraModeStatusLite? =
        telemetryLatch?.latestCameraModeStatus()

    override fun waitForCameraModeAfter(
        baselineVersion: Long,
        timeoutMs: Long,
        predicate: (CameraModeStatusLite) -> Boolean,
    ): CameraModeStatusLite? =
        telemetryLatch?.waitForCameraModeAfter(baselineVersion, timeoutMs, predicate)

    override fun lastWaypointIndex(): Int? =
        telemetryLatch?.latestProgress()?.wpIndex

    private fun MissionTelemetryLatch.MissionStartConfirmation.Source.toLogSource(): String = when (this) {
        MissionTelemetryLatch.MissionStartConfirmation.Source.TASK_ACK -> "task_ack"
        MissionTelemetryLatch.MissionStartConfirmation.Source.TASK_ACK_REJECTED -> "task_ack_rejected"
        MissionTelemetryLatch.MissionStartConfirmation.Source.PROGRESS -> "progress"
        MissionTelemetryLatch.MissionStartConfirmation.Source.FLIGHT_STATE -> "flight_state"
    }

    private fun MissionTelemetryLatch.MissionStartConfirmation.toLogFields(): Map<String, Any?> = buildMap {
        taskAck?.let {
            put("task_id", it.taskId)
            put("ack_status", it.ackStatus)
            put("seq_id", it.seqId)
            put("ack_start_index", it.startIndex)
        }
        progress?.let {
            put("route_id", it.routeId)
            put("wp_index", it.wpIndex)
            put("wp_progress", it.wpProgress)
            put("wp_sum", it.wpSum)
        }
        flightState?.let {
            put("waypoint_mode", it.waypointMode)
            put("flying", it.flying)
            put("unlocked", it.unlocked)
        }
    }
}
