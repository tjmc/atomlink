package com.atomlink.aoabridge.mavlink

import com.divpundir.mavlink.api.MavFrame
import com.divpundir.mavlink.api.MavMessage
import com.divpundir.mavlink.api.wrap
import com.divpundir.mavlink.connection.MavConnection
import com.divpundir.mavlink.definitions.common.CommandLong
import com.divpundir.mavlink.definitions.common.MavCmd
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the dispatch-trace collection primitives at the [MavlinkUdpServer]
 * boundary: ACK source component and Potensic frame tags are captured during
 * a dispatch call and end up on the current [DispatchTrace].
 *
 * See atom_docs/docs/plans/2026-08-11-mavlink-dispatch-trace-and-analyzer.md.
 */
class MavlinkUdpServerDispatchTraceTest {

    @Test
    fun imageStartCaptureCapturesCameraAckAndTakePhotoFrame() {
        val server = MavlinkUdpServer(sendPotensicFrame = { _, _ -> true })
        val connection = RecordingConnection()
        // SD ready — matches storageStatusForSdState(1) = READY.
        setField(server, "cameraSdCardStateCode", 1)

        val trace = newTrace()
        setField(server, "currentDispatchTrace", trace)

        invokeHandleBuiltinFrame(server, connection, commandFrame(MavCmd.IMAGE_START_CAPTURE))

        assertEquals("one ACK captured", 1, trace.commandAcks.size)
        val ack = trace.commandAcks.single()
        assertEquals("IMAGE_START_CAPTURE", ack.cmdName)
        assertEquals("ACCEPTED", ack.result)
        assertEquals("camera component (100)", 100, ack.srcComponent)
        assertTrue(
            "TAKE_PHOTO Potensic frame tag captured",
            trace.potensicFrames.contains("TAKE_PHOTO"),
        )
    }

    @Test
    fun imageStartCaptureWithoutSdCaptursDeniedAckAndNoPotensicFrame() {
        val sent = mutableListOf<String>()
        val server = MavlinkUdpServer(sendPotensicFrame = { _, tag ->
            sent += tag
            true
        })
        val connection = RecordingConnection()
        setField(server, "cameraSdCardStateCode", 0)

        val trace = newTrace()
        setField(server, "currentDispatchTrace", trace)

        invokeHandleBuiltinFrame(server, connection, commandFrame(MavCmd.IMAGE_START_CAPTURE))

        val ack = trace.commandAcks.single()
        assertEquals("DENIED", ack.result)
        assertEquals(100, ack.srcComponent)
        assertFalse(
            "TAKE_PHOTO must not appear in trace when SD missing",
            trace.potensicFrames.contains("TAKE_PHOTO"),
        )
        assertFalse(
            "sendPotensicFrame must not have been called when SD missing",
            sent.contains("TAKE_PHOTO"),
        )
    }

    @Test
    fun requestMessageEmitsAutopilotSourceAck() {
        val server = MavlinkUdpServer()
        val connection = RecordingConnection()

        val trace = newTrace()
        setField(server, "currentDispatchTrace", trace)

        // param1 = 148 (AUTOPILOT_VERSION). Any value works; we only care
        // about the ACK envelope, not the follow-up message.
        invokeHandleBuiltinFrame(server, connection, commandFrame(MavCmd.REQUEST_MESSAGE, param1 = 148f))

        assertNotNull(trace.commandAcks.firstOrNull())
        val ack = trace.commandAcks.first()
        assertEquals("REQUEST_MESSAGE", ack.cmdName)
        assertEquals(
            "REQUEST_MESSAGE ACK originates from autopilot component 1",
            1,
            ack.srcComponent,
        )
    }

    @Test
    fun requestMessageTargetedAtOdidComponentIsHandled() {
        val server = MavlinkUdpServer()
        val connection = RecordingConnection()

        val trace = newTrace()
        setField(server, "currentDispatchTrace", trace)

        invokeHandleBuiltinFrame(
            server,
            connection,
            commandFrame(MavCmd.REQUEST_MESSAGE, targetComponent = 236u, param1 = 280f),
        )

        assertNotNull(trace.commandAcks.firstOrNull())
        val ack = trace.commandAcks.first()
        assertEquals("REQUEST_MESSAGE", ack.cmdName)
        assertEquals("ACCEPTED", ack.result)
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private fun newTrace(): DispatchTrace = DispatchTrace(
        tsSeconds = 1.0,
        messageType = "CommandLong",
        msgId = 76L,
        cmd = null,
        cmdName = null,
        targetSystem = 1,
        targetComponent = 1,
        srcSystem = 255,
        srcComponent = 190,
        sequence = 0,
    )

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

    private fun setField(server: MavlinkUdpServer, name: String, value: Any?) {
        MavlinkUdpServer::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(server, value)
        }
    }

    private fun commandFrame(
        command: MavCmd,
        targetComponent: UByte = 100u,
        param1: Float = 0f,
    ): MavFrame<CommandLong> = FakeFrame(
        sequence = 1u,
        systemId = 255u,
        componentId = 190u,
        message = CommandLong {
            targetSystem = 1u
            this.targetComponent = targetComponent
            this.command = command.wrap()
            confirmation = 0u
            this.param1 = param1
            param2 = 0f
            param3 = 0f
            param4 = 0f
            param5 = 0f
            param6 = 0f
            param7 = 0f
        },
        checksum = 0u,
    )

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
