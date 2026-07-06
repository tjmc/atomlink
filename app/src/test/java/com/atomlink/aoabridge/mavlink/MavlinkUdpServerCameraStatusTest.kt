package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.CameraModeStatusLite
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.divpundir.mavlink.connection.MavConnection
import com.divpundir.mavlink.definitions.common.CameraMode
import org.junit.Assert.assertEquals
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

    private fun invokeSyncCameraTelemetry(server: MavlinkUdpServer, status: CameraModeStatusLite) {
        val method = MavlinkUdpServer::class.java.getDeclaredMethod(
            "syncCameraTelemetryLocked",
            CameraModeStatusLite::class.java,
            MavConnection::class.java,
        )
        method.isAccessible = true
        method.invoke(server, status, null)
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

    private fun u8(message: Any, getterName: String): Int {
        val value = message.javaClass.getMethod(getterName).invoke(message) as Byte
        return value.toInt() and 0xFF
    }

    private fun u32(message: Any, getterName: String): Long {
        val value = message.javaClass.getMethod(getterName).invoke(message) as Int
        return value.toLong() and 0xFFFF_FFFFL
    }
}
