package com.atomlink.aoabridge.mission

import com.divpundir.mavlink.api.MavFrame
import com.divpundir.mavlink.api.MavMessage
import com.divpundir.mavlink.definitions.common.CommandLong
import com.divpundir.mavlink.definitions.common.MavCmd
import com.divpundir.mavlink.definitions.common.MavMissionResult
import com.divpundir.mavlink.definitions.common.MavMissionType
import com.divpundir.mavlink.definitions.common.MavResult
import com.divpundir.mavlink.definitions.common.MissionClearAll
import com.divpundir.mavlink.definitions.common.MissionCount
import com.divpundir.mavlink.definitions.common.MissionItem
import com.divpundir.mavlink.definitions.common.MissionItemInt
import com.divpundir.mavlink.definitions.common.MissionRequest
import com.divpundir.mavlink.definitions.common.MissionRequestInt
import com.divpundir.mavlink.definitions.common.MissionRequestList
import kotlin.math.roundToInt

interface MissionMavlinkResponder {
    fun requestMissionItem(targetSystem: UByte, targetComponent: UByte, seq: Int)
    fun sendMissionAck(targetSystem: UByte, targetComponent: UByte, result: MavMissionResult)
    fun sendMissionCount(targetSystem: UByte, targetComponent: UByte, count: Int, opaqueId: Int = 0)
    fun sendMissionItemInt(targetSystem: UByte, targetComponent: UByte, item: MissionItemIntLite)
    fun sendCommandAck(targetSystem: UByte, targetComponent: UByte, command: MavCmd, result: MavResult)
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

    fun stopMission(taskId: Long): Boolean

    fun clearMission(): Boolean

    fun enableCameraTrigger(intervalMs: Int): Boolean

    fun disableCameraTrigger(): Boolean
}

class MissionProtocolHandler(
    private val uploaderProvider: () -> MissionUploader?,
    private val onStatus: (String) -> Unit = {},
    private val normalizer: MissionNormalizer = MissionNormalizer(),
    private val localSystemId: UByte = 1u,
) {
    private val lock = Any()

    private var pendingMissionItems: MutableList<MissionItemIntLite?> = mutableListOf()
    private var pendingMissionCount = 0
    private var pendingMissionId = 0L
    private var uploadInProgress = false
    private var uploadToken = 0L
    private var startInProgress = false
    private var startToken = 0L

    private var storedMissionItems: List<MissionItemIntLite> = emptyList()
    private var storedMissionId = 0L

    fun onFrame(frame: MavFrame<out MavMessage<*>>, responder: MissionMavlinkResponder) {
        when (val message = frame.message) {
            is MissionCount -> handleMissionCount(message, responder)
            is MissionItemInt -> handleMissionItemInt(message, responder)
            is MissionItem -> handleMissionItem(coerceMissionItemToLite(message), responder)
            is MissionClearAll -> handleMissionClearAll(message, responder)
            is MissionRequestList -> handleMissionRequestList(frame, message, responder)
            is MissionRequestInt -> handleMissionRequest(frame, message.seq.toInt(), responder)
            is MissionRequest -> handleMissionRequest(frame, message.seq.toInt(), responder)
            is CommandLong -> handleCommandLong(frame, message, responder)
        }
    }

    private fun handleMissionCount(message: MissionCount, responder: MissionMavlinkResponder) {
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
                uploaderProvider()?.clearMission()
            }
            onStatus("MISSION_COUNT ${missionTypeName(missionType)}: empty upload accepted")
            responder.sendMissionAck(message.targetSystem, message.targetComponent, MavMissionResult.MAV_MISSION_ACCEPTED)
            return
        }

        if (missionType != MavMissionType.MISSION) {
            onStatus("MISSION_COUNT ${missionTypeName(missionType)}: non-mission uploads unsupported")
            responder.sendMissionAck(message.targetSystem, message.targetComponent, MavMissionResult.MAV_MISSION_UNSUPPORTED)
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
        responder.requestMissionItem(message.targetSystem, message.targetComponent, 0)
    }

    private fun handleMissionItemInt(message: MissionItemInt, responder: MissionMavlinkResponder) {
        if (!isForLocalTarget(message.targetSystem) || !isSupportedMissionType(message.missionType.entry)) {
            return
        }
        handleMissionItem(coerceMissionItemIntToLite(message), responder)
    }

    private fun handleMissionItem(item: MissionItemIntLite, responder: MissionMavlinkResponder) {
        val seq = item.seq
        val requestTargetSystem = item.targetSystem.toUByte()
        val requestTargetComponent = item.targetComponent.toUByte()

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
            responder.requestMissionItem(requestTargetSystem, requestTargetComponent, nextSeq!!)
            return
        }

        val normalized = normalizer.normalizeMissionItems(completedItems)
        if (!normalized.success || normalized.waypoints.isEmpty()) {
            synchronized(lock) {
                clearPendingLocked()
            }
            onStatus("Mission rejected: ${normalized.error ?: "no navigation waypoints"}")
            responder.sendMissionAck(requestTargetSystem, requestTargetComponent, MavMissionResult.MAV_MISSION_ERROR)
            return
        }

        val token: Long
        synchronized(lock) {
            clearPendingLocked()
            uploadInProgress = true
            token = uploadToken
        }
        onStatus("MISSION upload accepted (${completedItems.size} items)")
        responder.sendMissionAck(requestTargetSystem, requestTargetComponent, MavMissionResult.MAV_MISSION_ACCEPTED)
        startUploadThread(completedItems, missionId, token)
    }

    private fun handleMissionClearAll(message: MissionClearAll, responder: MissionMavlinkResponder) {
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
            uploaderProvider()?.clearMission()
        }
        onStatus("MISSION_CLEAR_ALL ${missionTypeName(missionType)}: cleared local state")
        responder.sendMissionAck(message.targetSystem, message.targetComponent, MavMissionResult.MAV_MISSION_ACCEPTED)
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
            responder.sendMissionCount(frame.systemId, frame.componentId, 0, 0)
            return
        }
        val items = synchronized(lock) { storedMissionItems }
        val missionId = synchronized(lock) { storedMissionId }
        responder.sendMissionCount(frame.systemId, frame.componentId, items.size, missionId.toInt())
    }

    private fun handleMissionRequest(
        frame: MavFrame<out MavMessage<*>>,
        seq: Int,
        responder: MissionMavlinkResponder,
    ) {
        val item = synchronized(lock) { storedMissionItems.getOrNull(seq) }
        if (item == null) {
            responder.sendMissionAck(frame.systemId, frame.componentId, MavMissionResult.MAV_MISSION_INVALID_SEQUENCE)
            return
        }
        responder.sendMissionItemInt(frame.systemId, frame.componentId, item)
    }

    private fun handleCommandLong(
        frame: MavFrame<out MavMessage<*>>,
        message: CommandLong,
        responder: MissionMavlinkResponder,
    ) {
        if (!isForLocalTarget(message.targetSystem)) {
            return
        }
        if (message.command.entry != MavCmd.MISSION_START) {
            return
        }

        val uploader = uploaderProvider()
        val missionId: Long
        val token: Long
        synchronized(lock) {
            missionId = storedMissionId
            if (missionId == 0L || uploader == null) {
                responder.sendCommandAck(frame.systemId, frame.componentId, MavCmd.MISSION_START, MavResult.DENIED)
                return
            }
            if (uploadInProgress) {
                onStatus("MISSION_START rejected: upload in progress")
                responder.sendCommandAck(frame.systemId, frame.componentId, MavCmd.MISSION_START, MavResult.TEMPORARILY_REJECTED)
                return
            }
            if (startInProgress) {
                onStatus("MISSION_START rejected: start already in progress")
                responder.sendCommandAck(frame.systemId, frame.componentId, MavCmd.MISSION_START, MavResult.TEMPORARILY_REJECTED)
                return
            }
            startInProgress = true
            startToken += 1L
            token = startToken
        }

        val startIndex = message.param1.toInt().coerceAtLeast(0)
        val confirmedUploader = uploader ?: run {
            responder.sendCommandAck(frame.systemId, frame.componentId, MavCmd.MISSION_START, MavResult.DENIED)
            return
        }
        onStatus("MISSION_START requested: mission_id=$missionId start_index=$startIndex")
        responder.sendCommandAck(frame.systemId, frame.componentId, MavCmd.MISSION_START, MavResult.IN_PROGRESS)
        startMissionThread(
            missionId = missionId,
            startIndex = startIndex,
            uploader = confirmedUploader,
            responder = responder,
            targetSystem = frame.systemId,
            targetComponent = frame.componentId,
            token = token,
        )
    }

    private fun startUploadThread(items: List<MissionItemIntLite>, missionId: Long, token: Long) {
        Thread({
            val uploader = uploaderProvider()
            if (uploader == null) {
                synchronized(lock) {
                    if (token == uploadToken) {
                        uploadInProgress = false
                    }
                }
                onStatus("Mission upload failed: uploader unavailable")
                return@Thread
            }

            val ok = uploader.upload(items, missionId = missionId)
            synchronized(lock) {
                if (token != uploadToken) {
                    return@synchronized
                }
                uploadInProgress = false
                if (ok) {
                    storedMissionItems = items
                    storedMissionId = missionId
                }
            }
            if (ok) {
                onStatus("Mission upload complete: ${items.size} items (mission_id=$missionId)")
            } else {
                onStatus("Mission upload failed: ${uploader.lastError ?: "unknown error"}")
            }
        }, "MissionUpload").start()
    }

    private fun startMissionThread(
        missionId: Long,
        startIndex: Int,
        uploader: MissionUploader,
        responder: MissionMavlinkResponder,
        targetSystem: UByte,
        targetComponent: UByte,
        token: Long,
    ) {
        Thread({
            val ok = uploader.startMission(missionId, startIndex)
            val error = uploader.lastError
            val shouldReply = synchronized(lock) {
                if (token != startToken) {
                    false
                } else {
                    startInProgress = false
                    true
                }
            }
            if (!shouldReply) {
                return@Thread
            }
            if (ok) {
                onStatus("MISSION_START confirmed: mission_id=$missionId")
            } else {
                onStatus("MISSION_START failed: ${error ?: "unknown error"}")
            }
            responder.sendCommandAck(
                targetSystem,
                targetComponent,
                MavCmd.MISSION_START,
                if (ok) MavResult.ACCEPTED else MavResult.FAILED,
            )
        }, "MissionStart").start()
    }

    private fun clearPendingLocked() {
        pendingMissionItems = mutableListOf()
        pendingMissionCount = 0
        pendingMissionId = 0L
    }

    private fun clearStoredForTypeLocked(type: MavMissionType?) {
        when (type) {
            null, MavMissionType.MISSION -> {
                storedMissionItems = emptyList()
                storedMissionId = 0L
            }
            MavMissionType.ALL -> {
                storedMissionItems = emptyList()
                storedMissionId = 0L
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
