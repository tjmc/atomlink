package com.atomlink.aoabridge.mission

import com.divpundir.mavlink.api.MavFrame
import com.divpundir.mavlink.api.MavMessage
import com.divpundir.mavlink.api.wrap
import com.divpundir.mavlink.definitions.common.CommandLong
import com.divpundir.mavlink.definitions.common.MavCmd
import com.divpundir.mavlink.definitions.common.MavFrame as MissionFrameEnum
import com.divpundir.mavlink.definitions.common.MavMissionResult
import com.divpundir.mavlink.definitions.common.MavMissionType
import com.divpundir.mavlink.definitions.common.MavResult
import com.divpundir.mavlink.definitions.common.MissionClearAll
import com.divpundir.mavlink.definitions.common.MissionCount
import com.divpundir.mavlink.definitions.common.MissionItemInt
import com.divpundir.mavlink.definitions.common.MissionRequestInt
import com.divpundir.mavlink.definitions.common.MissionRequestList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MissionProtocolHandlerTest {

    @Test
    fun uploadFlowRequestsItemsAcknowledgesAndStoresMission() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        assertEquals(listOf(0), responder.requestedSeqs)

        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertEquals(listOf(0, 1), responder.requestedSeqs)

        handler.onFrame(frame(missionItemInt(seq = 1, lat = 39.901, lng = 116.301)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))

        assertEquals(1, responder.missionAcks.size)
        assertEquals(MavMissionResult.MAV_MISSION_ACCEPTED, responder.missionAcks.single().result)
        assertEquals(1, uploader.uploadCalls.size)
        assertEquals(2, uploader.uploadCalls.single().items.size)

        handler.onFrame(frame(missionRequestList(), systemId = 255u, componentId = 190u), responder)
        assertEquals(1, responder.missionCounts.size)
        assertEquals(2, responder.missionCounts.single().count)

        handler.onFrame(frame(missionRequestInt(seq = 1), systemId = 255u, componentId = 190u), responder)
        assertEquals(1, responder.sentMissionItems.size)
        assertEquals(1, responder.sentMissionItems.single().item.seq)
        assertEquals(399010000, responder.sentMissionItems.single().item.x)
        assertEquals(1163010000, responder.sentMissionItems.single().item.y)
    }

    @Test
    fun invalidMissionIsRejectedBeforeUpload() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 0,
                    lat = 39.9,
                    lng = 116.3,
                    command = MissionNormalizer.MAV_CMD_NAV_RETURN_TO_LAUNCH,
                )
            ),
            responder,
        )

        assertEquals(1, responder.missionAcks.size)
        assertEquals(MavMissionResult.MAV_MISSION_ERROR, responder.missionAcks.single().result)
        assertTrue(uploader.uploadCalls.isEmpty())
    }

    @Test
    fun emptyFenceAndRallyUploadsAckImmediately() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 0, missionType = MavMissionType.FENCE)), responder)
        handler.onFrame(frame(missionCount(count = 0, missionType = MavMissionType.RALLY)), responder)

        assertEquals(2, responder.missionAcks.size)
        assertEquals(MavMissionResult.MAV_MISSION_ACCEPTED, responder.missionAcks[0].result)
        assertEquals(MavMissionResult.MAV_MISSION_ACCEPTED, responder.missionAcks[1].result)
        assertTrue(responder.requestedSeqs.isEmpty())
        assertTrue(uploader.uploadCalls.isEmpty())
    }

    @Test
    fun clearAllClearsStoredMissionAndStartUsesStoredMissionId() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        awaitCommandAcks(responder, 2)
        assertEquals(2, responder.commandAcks.size)
        assertEquals(MavResult.IN_PROGRESS, responder.commandAcks[0].result)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[1].result)
        assertEquals(1, uploader.startCalls.size)
        assertEquals(0, uploader.startCalls.single().second)

        handler.onFrame(frame(missionClearAll(), systemId = 255u, componentId = 190u), responder)
        assertEquals(2, responder.missionAcks.size)
        assertEquals(MavMissionResult.MAV_MISSION_ACCEPTED, responder.missionAcks.last().result)
        assertEquals(1, uploader.clearCalls)

        handler.onFrame(frame(missionRequestList(), systemId = 255u, componentId = 190u), responder)
        val finalCount = responder.missionCounts.last().count
        assertEquals(0, finalCount)
    }

    @Test
    fun missionStartFailureReturnsFinalFailedAck() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = false)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        awaitCommandAcks(responder, 2)
        assertEquals(2, responder.commandAcks.size)
        assertEquals(MavResult.IN_PROGRESS, responder.commandAcks[0].result)
        assertEquals(MavResult.FAILED, responder.commandAcks[1].result)
    }

    private fun missionCount(count: Int, missionType: MavMissionType = MavMissionType.MISSION): MissionCount = MissionCount {
        targetSystem = 1u
        targetComponent = 1u
        this.count = count.toUShort()
        this.missionType = missionType.wrap()
        opaqueId = 0u
    }

    private fun missionItemInt(
        seq: Int,
        lat: Double,
        lng: Double,
        alt: Double = 50.0,
        command: Int = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
    ): MissionItemInt = MissionItemInt {
        targetSystem = 1u
        targetComponent = 1u
        this.seq = seq.toUShort()
        frame = MissionFrameEnum.GLOBAL_RELATIVE_ALT_INT.wrap()
        this.command = commandEnum(command)
        current = if (seq == 0) 1u else 0u
        autocontinue = 1u
        param1 = 0f
        param2 = 0f
        param3 = 0f
        param4 = 0f
        x = (lat * 1e7).toInt()
        y = (lng * 1e7).toInt()
        z = alt.toFloat()
        missionType = MavMissionType.MISSION.wrap()
    }

    private fun missionRequestList(): MissionRequestList = MissionRequestList {
        targetSystem = 1u
        targetComponent = 1u
        missionType = MavMissionType.MISSION.wrap()
    }

    private fun missionRequestInt(seq: Int): MissionRequestInt = MissionRequestInt {
        targetSystem = 1u
        targetComponent = 1u
        this.seq = seq.toUShort()
        missionType = MavMissionType.MISSION.wrap()
    }

    private fun missionClearAll(): MissionClearAll = MissionClearAll {
        targetSystem = 1u
        targetComponent = 1u
        missionType = MavMissionType.MISSION.wrap()
    }

    private fun missionStartCommand(startIndex: Int): CommandLong = CommandLong {
        targetSystem = 1u
        targetComponent = 1u
        command = MavCmd.MISSION_START.wrap()
        confirmation = 0u
        param1 = startIndex.toFloat()
        param2 = 0f
        param3 = 0f
        param4 = 0f
        param5 = 0f
        param6 = 0f
        param7 = 0f
    }

    private fun frame(
        message: MavMessage<*>,
        systemId: UByte = 255u,
        componentId: UByte = 190u,
    ): MavFrame<MavMessage<*>> = FakeFrame(
        sequence = 1u,
        systemId = systemId,
        componentId = componentId,
        message = message,
        checksum = 0u,
    )

    private fun commandEnum(value: Int) =
        MavCmd.entries.firstOrNull { it.value == value.toUInt() }?.wrap() ?: error("Missing MavCmd enum for $value")

    private data class FakeFrame<T>(
        override val sequence: UByte,
        override val systemId: UByte,
        override val componentId: UByte,
        override val message: T,
        override val checksum: UShort,
    ) : MavFrame<T>

    private class FakeMissionUploader(
        private val uploadResult: Boolean,
        private val startResult: Boolean = true,
    ) : MissionUploader {
        data class UploadCall(val items: List<MissionItemIntLite>, val missionId: Long?)

        override var lastError: String? = null
        val uploadCalls = mutableListOf<UploadCall>()
        val startCalls = mutableListOf<Pair<Long, Int>>()
        var clearCalls = 0
        val uploadLatch = CountDownLatch(1)
        val startLatch = CountDownLatch(1)

        override fun upload(
            missionItems: List<MissionItemIntLite>,
            missionId: Long?,
            finishAction: Int,
            lostAction: Int,
            cliSpeedMs: Double,
        ): Boolean {
            uploadCalls += UploadCall(missionItems, missionId)
            if (!uploadResult) {
                lastError = "upload failed"
            }
            uploadLatch.countDown()
            return uploadResult
        }

        override fun startMission(taskId: Long, startIndex: Int): Boolean {
            startCalls += taskId to startIndex
            if (!startResult) {
                lastError = "start failed"
            }
            startLatch.countDown()
            return startResult
        }

        override fun stopMission(taskId: Long): Boolean = true

        override fun clearMission(): Boolean {
            clearCalls += 1
            return true
        }

        override fun enableCameraTrigger(intervalMs: Int): Boolean = true

        override fun disableCameraTrigger(): Boolean = true
    }

    private fun awaitCommandAcks(responder: FakeResponder, expected: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (responder.commandAcks.size >= expected) {
                return
            }
            Thread.sleep(10)
        }
        assertTrue("expected at least $expected command ACKs, got ${responder.commandAcks.size}", responder.commandAcks.size >= expected)
    }

    private class FakeResponder : MissionMavlinkResponder {
        data class MissionAckCall(val targetSystem: UByte, val targetComponent: UByte, val result: MavMissionResult)
        data class MissionCountCall(val targetSystem: UByte, val targetComponent: UByte, val count: Int, val opaqueId: Int)
        data class MissionItemCall(val targetSystem: UByte, val targetComponent: UByte, val item: MissionItemIntLite)
        data class CommandAckCall(val targetSystem: UByte, val targetComponent: UByte, val command: MavCmd, val result: MavResult)

        val requestedSeqs = Collections.synchronizedList(mutableListOf<Int>())
        val missionAcks = Collections.synchronizedList(mutableListOf<MissionAckCall>())
        val missionCounts = Collections.synchronizedList(mutableListOf<MissionCountCall>())
        val sentMissionItems = Collections.synchronizedList(mutableListOf<MissionItemCall>())
        val commandAcks = Collections.synchronizedList(mutableListOf<CommandAckCall>())

        override fun requestMissionItem(targetSystem: UByte, targetComponent: UByte, seq: Int) {
            requestedSeqs += seq
        }

        override fun sendMissionAck(targetSystem: UByte, targetComponent: UByte, result: MavMissionResult) {
            missionAcks += MissionAckCall(targetSystem, targetComponent, result)
        }

        override fun sendMissionCount(targetSystem: UByte, targetComponent: UByte, count: Int, opaqueId: Int) {
            missionCounts += MissionCountCall(targetSystem, targetComponent, count, opaqueId)
        }

        override fun sendMissionItemInt(targetSystem: UByte, targetComponent: UByte, item: MissionItemIntLite) {
            sentMissionItems += MissionItemCall(targetSystem, targetComponent, item)
        }

        override fun sendCommandAck(targetSystem: UByte, targetComponent: UByte, command: MavCmd, result: MavResult) {
            commandAcks += CommandAckCall(targetSystem, targetComponent, command, result)
        }
    }
}
