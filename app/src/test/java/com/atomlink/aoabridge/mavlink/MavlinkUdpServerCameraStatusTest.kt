package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.CameraModeStatusLite
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.divpundir.mavlink.api.MavFrame
import com.divpundir.mavlink.api.MavMessage
import com.divpundir.mavlink.api.wrap
import com.divpundir.mavlink.connection.MavConnection
import com.divpundir.mavlink.definitions.common.CameraMode
import com.divpundir.mavlink.definitions.common.CommandAck
import com.divpundir.mavlink.definitions.common.CommandLong
import com.divpundir.mavlink.definitions.common.MavCmd
import com.divpundir.mavlink.definitions.common.MavResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MavlinkUdpServerCameraStatusTest {

    @Test
    fun buildCameraCaptureStatusUsesTelemetryForRecordingState() {
        val server = MavlinkUdpServer()
        invokeSyncCameraTelemetry(
            server,
            CameraModeStatusLite(
                workModeCode = 0,
                subModeCode = 0,
                active = true,
                sdCardStateCode = 1,
            ),
        )

        // Pretend recording started 1.5s ago so the local timer is testable.
        MavlinkUdpServer::class.java.getDeclaredField("cameraRecordingStartElapsedMs").apply {
            isAccessible = true
            set(server, System.currentTimeMillis() - 1500L)
        }

        val status = invokeBuildCameraCaptureStatus(server)
        assertEquals(0, u8(status, "getImageStatus-w2LRezQ"))
        assertEquals(1, u8(status, "getVideoStatus-w2LRezQ"))
        assertTrue(u32(status, "getRecordingTimeMs-pVg5ArA") >= 1000L)
    }

    @Test
    fun buildCameraCaptureStatusUsesTelemetryForTimedPhotoIdle() {
        val server = MavlinkUdpServer()
        invokeSyncCameraTelemetry(
            server,
            CameraModeStatusLite(
                workModeCode = 1,
                subModeCode = 1,
                active = false,
                sdCardStateCode = 1,
            ),
        )

        val status = invokeBuildCameraCaptureStatus(server)
        assertEquals(2, u8(status, "getImageStatus-w2LRezQ"))
        assertEquals(0, u8(status, "getVideoStatus-w2LRezQ"))
    }

    @Test
    fun pendingLocalVideoModeIgnoresImmediateStalePhotoTelemetry() {
        val server = MavlinkUdpServer()
        setField(server, "cameraMode", CameraMode.VIDEO)
        setField(server, "pendingCameraMode", CameraMode.VIDEO)
        setField(server, "pendingCameraModeExpiresAtMs", System.currentTimeMillis() + 2000L)

        invokeSyncCameraTelemetry(
            server,
            CameraModeStatusLite(
                workModeCode = 1,
                subModeCode = 0,
                active = false,
                sdCardStateCode = 1,
            ),
        )

        assertEquals(CameraMode.VIDEO, getField(server, "cameraMode"))
    }

    @Test
    fun expiredPendingCameraModeAllowsTelemetryToResync() {
        val server = MavlinkUdpServer()
        setField(server, "cameraMode", CameraMode.VIDEO)
        setField(server, "pendingCameraMode", CameraMode.VIDEO)
        // Grace period already elapsed — telemetry must be allowed to take over.
        setField(server, "pendingCameraModeExpiresAtMs", 0L)

        invokeSyncCameraTelemetry(
            server,
            CameraModeStatusLite(
                workModeCode = 1,
                subModeCode = 0,
                active = false,
                sdCardStateCode = 1,
            ),
        )

        assertEquals(CameraMode.IMAGE, getField(server, "cameraMode"))
        assertNull(getField(server, "pendingCameraMode"))
        assertEquals(0L, getField(server, "pendingCameraModeExpiresAtMs"))
    }

    @Test
    fun directRecordReplyMarksVideoRunning() {
        val server = MavlinkUdpServer()

        server.onSnapshot(
            TelemetrySnapshotLite(
                gps = null,
                flightState = null,
                flightSettings = null,
                waypointHeadAck = null,
                waypointDataAck = null,
                waypointTaskAck = null,
                waypointProgress = null,
                cameraRecordState = true,
                lastUpdatedAtMs = 1L,
            )
        )

        val status = invokeBuildCameraCaptureStatus(server)
        assertEquals(1, u8(status, "getVideoStatus-w2LRezQ"))
        assertEquals(CameraMode.VIDEO, getField(server, "cameraMode"))
    }

    @Test
    fun videoStartCaptureSendsInProgressAckUntilConfirmed() {
        val server = MavlinkUdpServer(sendPotensicFrame = { _, _ -> true })
        val connection = RecordingConnection()
        setField(server, "cameraSdCardStateCode", 1)

        invokeHandleBuiltinFrame(server, connection, commandFrame(MavCmd.VIDEO_START_CAPTURE))

        val ack = connection.sentMessages.filterIsInstance<CommandAck>().lastOrNull()
        assertNotNull(ack)
        assertEquals(MavCmd.VIDEO_START_CAPTURE, ack!!.command.entry)
        assertEquals(MavResult.IN_PROGRESS, ack.result.entry)
        assertNotNull(getField(server, "pendingVideoCommand"))

        invokeSyncCameraRecordState(server, true, connection)

        val finalAck = connection.sentMessages.filterIsInstance<CommandAck>().last()
        assertEquals(MavCmd.VIDEO_START_CAPTURE, finalAck.command.entry)
        assertEquals(MavResult.ACCEPTED, finalAck.result.entry)
        assertNull(getField(server, "pendingVideoCommand"))
    }

    @Test
    fun pendingVideoStartTimeoutFailsCommand() {
        val server = MavlinkUdpServer(sendPotensicFrame = { _, _ -> true })
        val connection = RecordingConnection()
        setField(server, "cameraSdCardStateCode", 1)

        invokeHandleBuiltinFrame(server, connection, commandFrame(MavCmd.VIDEO_START_CAPTURE))

        val pending = getField(server, "pendingVideoCommand")!!
        pending.javaClass.getDeclaredField("deadlineElapsedMs").apply {
            isAccessible = true
            setLong(pending, 0L)
        }

        invokeProcessPendingVideoCommand(server, connection)

        val finalAck = connection.sentMessages.filterIsInstance<CommandAck>().last()
        assertEquals(MavCmd.VIDEO_START_CAPTURE, finalAck.command.entry)
        assertEquals(MavResult.FAILED, finalAck.result.entry)
        assertNull(getField(server, "pendingVideoCommand"))
    }

    @Test
    fun videoStartCaptureIsTemporarilyRejectedDuringStopCooldown() {
        val server = MavlinkUdpServer(sendPotensicFrame = { _, _ -> true })
        val connection = RecordingConnection()
        setField(server, "videoRestartBlockedUntilMs", Long.MAX_VALUE)
        setField(server, "cameraSdCardStateCode", 1)

        invokeHandleBuiltinFrame(server, connection, commandFrame(MavCmd.VIDEO_START_CAPTURE))

        val ack = connection.sentMessages.filterIsInstance<CommandAck>().last()
        assertEquals(MavCmd.VIDEO_START_CAPTURE, ack.command.entry)
        assertEquals(MavResult.TEMPORARILY_REJECTED, ack.result.entry)
    }

    @Test
    fun imageStartCaptureIsDeniedWhenSdCardMissing() {
        val sentPotensic = mutableListOf<String>()
        val server = MavlinkUdpServer(sendPotensicFrame = { _, tag ->
            sentPotensic += tag
            true
        })
        val connection = RecordingConnection()
        // sdCardStateCode = 0 => EMPTY (no card) via storageStatusForSdState.
        setField(server, "cameraSdCardStateCode", 0)

        invokeHandleBuiltinFrame(server, connection, commandFrame(MavCmd.IMAGE_START_CAPTURE))

        val ack = connection.sentMessages.filterIsInstance<CommandAck>().last()
        assertEquals(MavCmd.IMAGE_START_CAPTURE, ack.command.entry)
        assertEquals(MavResult.DENIED, ack.result.entry)
        assertTrue(
            "TAKE_PHOTO must not be forwarded when SD is missing",
            sentPotensic.none { it == "TAKE_PHOTO" },
        )
    }

    @Test
    fun imageStartCaptureAcceptedWhenSdCardReady() {
        val sentPotensic = mutableListOf<String>()
        val server = MavlinkUdpServer(sendPotensicFrame = { _, tag ->
            sentPotensic += tag
            true
        })
        val connection = RecordingConnection()
        setField(server, "cameraSdCardStateCode", 1)

        invokeHandleBuiltinFrame(server, connection, commandFrame(MavCmd.IMAGE_START_CAPTURE))

        val ack = connection.sentMessages.filterIsInstance<CommandAck>().last()
        assertEquals(MavCmd.IMAGE_START_CAPTURE, ack.command.entry)
        assertEquals(MavResult.ACCEPTED, ack.result.entry)
        assertTrue(
            "TAKE_PHOTO must be forwarded when SD is ready",
            sentPotensic.contains("TAKE_PHOTO"),
        )
    }

    @Test
    fun videoStartCaptureIsDeniedWhenSdCardMissing() {
        val sentPotensic = mutableListOf<String>()
        val server = MavlinkUdpServer(sendPotensicFrame = { _, tag ->
            sentPotensic += tag
            true
        })
        val connection = RecordingConnection()
        setField(server, "cameraSdCardStateCode", 0)

        invokeHandleBuiltinFrame(server, connection, commandFrame(MavCmd.VIDEO_START_CAPTURE))

        val ack = connection.sentMessages.filterIsInstance<CommandAck>().last()
        assertEquals(MavCmd.VIDEO_START_CAPTURE, ack.command.entry)
        assertEquals(MavResult.DENIED, ack.result.entry)
        assertTrue(
            "VIDEO_START_CAPTURE must not be forwarded when SD is missing",
            sentPotensic.none { it == "VIDEO_START_CAPTURE" },
        )
    }

    @Test
    fun cameraCaptureStatusAvailableCapacityIsNanWhenSdReadyAndZeroOtherwise() {
        val server = MavlinkUdpServer()
        setField(server, "cameraSdCardStateCode", 1)
        val ready = invokeBuildCameraCaptureStatus(server)
        val readyCapacity = ready.javaClass.getMethod("getAvailableCapacity").invoke(ready) as Float
        assertTrue("expected NaN when SD ready, got $readyCapacity", readyCapacity.isNaN())

        setField(server, "cameraSdCardStateCode", 0)
        val empty = invokeBuildCameraCaptureStatus(server)
        val emptyCapacity = empty.javaClass.getMethod("getAvailableCapacity").invoke(empty) as Float
        assertEquals(0f, emptyCapacity, 0f)
    }

    private fun invokeSyncCameraTelemetry(server: MavlinkUdpServer, status: CameraModeStatusLite) {
        val method = MavlinkUdpServer::class.java.getDeclaredMethod(
            "syncCameraTelemetryLocked",
            CameraModeStatusLite::class.java,
            MavConnection::class.java,
        )
        method.isAccessible = true
        method.invoke(server, status, null)
    }

    private fun invokeSyncCameraRecordState(server: MavlinkUdpServer, running: Boolean, connection: MavConnection) {
        val method = MavlinkUdpServer::class.java.getDeclaredMethod(
            "syncCameraRecordStateLocked",
            Boolean::class.javaObjectType,
            MavConnection::class.java,
        )
        method.isAccessible = true
        method.invoke(server, running, connection)
    }

    private fun invokeProcessPendingVideoCommand(server: MavlinkUdpServer, connection: MavConnection) {
        val method = MavlinkUdpServer::class.java.getDeclaredMethod(
            "processPendingVideoCommandLocked",
            MavConnection::class.java,
        )
        method.isAccessible = true
        method.invoke(server, connection)
    }

    private fun invokeHandleBuiltinFrame(
        server: MavlinkUdpServer,
        connection: MavConnection,
        frame: MavFrame<out MavMessage<*>>,
    ) {
        val method = MavlinkUdpServer::class.java.getDeclaredMethod(
            "handleBuiltinFrameLocked",
            MavConnection::class.java,
            MavFrame::class.java,
        )
        method.isAccessible = true
        method.invoke(server, connection, frame)
    }

    private fun invokeBuildCameraCaptureStatus(server: MavlinkUdpServer): Any {
        val method = MavlinkUdpServer::class.java.getDeclaredMethod("buildCameraCaptureStatus")
        method.isAccessible = true
        return requireNotNull(method.invoke(server))
    }

    private fun setField(server: MavlinkUdpServer, name: String, value: Any?) {
        MavlinkUdpServer::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(server, value)
        }
    }

    private fun getField(server: MavlinkUdpServer, name: String): Any? {
        return MavlinkUdpServer::class.java.getDeclaredField(name).apply {
            isAccessible = true
        }.get(server)
    }

    private fun commandFrame(command: MavCmd): MavFrame<CommandLong> = FakeFrame(
        sequence = 1u,
        systemId = 255u,
        componentId = 190u,
        message = CommandLong {
            targetSystem = 1u
            targetComponent = 100u
            this.command = command.wrap()
            confirmation = 0u
            param1 = 0f
            param2 = 0f
            param3 = 0f
            param4 = 0f
            param5 = 0f
            param6 = 0f
            param7 = 0f
        },
        checksum = 0u,
    )

    private fun u8(message: Any, getterName: String): Int {
        val value = message.javaClass.getMethod(getterName).invoke(message) as Byte
        return value.toInt() and 0xFF
    }

    private fun u32(message: Any, getterName: String): Long {
        val value = message.javaClass.getMethod(getterName).invoke(message) as Int
        return value.toLong() and 0xFFFF_FFFFL
    }

    private data class FakeFrame<T>(
        override val sequence: UByte,
        override val systemId: UByte,
        override val componentId: UByte,
        override val message: T,
        override val checksum: UShort,
    ) : MavFrame<T>

    private class RecordingConnection : MavConnection {
        val sentMessages = mutableListOf<Any>()

        override fun connect() = Unit

        override fun next(): MavFrame<out MavMessage<*>> = error("unused")

        override fun <T : MavMessage<T>> sendV1(systemId: UByte, componentId: UByte, payload: T) {
            sentMessages += payload as Any
        }

        override fun <T : MavMessage<T>> sendUnsignedV2(systemId: UByte, componentId: UByte, payload: T) {
            sentMessages += payload as Any
        }

        override fun <T : MavMessage<T>> sendSignedV2(
            systemId: UByte,
            componentId: UByte,
            payload: T,
            linkId: UByte,
            timestamp: UInt,
            secretKey: ByteArray,
        ) {
            sentMessages += payload as Any
        }

        override fun close() = Unit
    }
}
