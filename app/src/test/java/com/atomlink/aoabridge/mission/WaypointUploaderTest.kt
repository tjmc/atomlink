package com.atomlink.aoabridge.mission

import com.atomlink.aoabridge.telemetry.FlightStateLite
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.atomlink.aoabridge.telemetry.WaypointDataAckLite
import com.atomlink.aoabridge.telemetry.WaypointHeadAckLite
import com.atomlink.aoabridge.telemetry.WaypointProgressLite
import com.atomlink.aoabridge.telemetry.WaypointTaskAckLite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WaypointUploaderTest {

    @Test
    fun uploadEncodesMissionItemHeadingIntoWaypointYaw() {
        val latch = MissionTelemetryLatch()
        val sender = ScriptedMissionSender { frame, _ ->
            when {
                isHeadFrame(frame) -> latch.onSnapshot(snapshot(headAck = WaypointHeadAckLite(success = true, errorCode = 0)))
                isDataFrame(frame) -> latch.onSnapshot(snapshot(dataAck = WaypointDataAckLite(success = true, startIndex = 0, errorCode = 0)))
            }
        }
        val uploader = WaypointUploader(sender, latch)

        assertTrue(
            uploader.upload(
                listOf(missionItem(seq = 0, lat = 39.9, lng = 116.3, param4 = 123.0)),
                missionId = 0x1234L,
            )
        )

        val dataFrame = sender.frames.single { isDataFrame(it) }
        assertEquals(123, dataFrame.waypointYawDeg(waypointIndexInBatch = 0))
    }

    @Test
    fun uploadSendsHeadAndBatchedData() {
        val latch = MissionTelemetryLatch()
        val sender = ScriptedMissionSender { frame, sendCount ->
            when {
                isHeadFrame(frame) -> latch.onSnapshot(snapshot(headAck = WaypointHeadAckLite(success = true, errorCode = 0)))
                isDataFrame(frame) && sendCount == 2 -> latch.onSnapshot(snapshot(dataAck = WaypointDataAckLite(success = true, startIndex = 0, errorCode = 0)))
                isDataFrame(frame) && sendCount == 3 -> latch.onSnapshot(snapshot(dataAck = WaypointDataAckLite(success = true, startIndex = 0, errorCode = 0)))
            }
        }
        val uploader = WaypointUploader(sender, latch)

        val items = (0 until 12).map { idx ->
            missionItem(
                seq = idx,
                lat = 39.9 + (idx * 0.001),
                lng = 116.3 + (idx * 0.001),
            )
        }

        assertTrue(uploader.upload(items, missionId = 0x1234L))
        assertEquals(3, sender.frames.size)
        assertTrue(isHeadFrame(sender.frames[0]))
        assertTrue(isDataFrame(sender.frames[1]))
        assertTrue(isDataFrame(sender.frames[2]))
        assertEquals(12, uploader.lastWaypointCount)
        assertFalse(uploader.lastRequiresTakeoff)
    }

    @Test
    fun uploadRetriesTailBatchFromZeroBasedResumeIndex() {
        val latch = MissionTelemetryLatch()
        var dataSendCount = 0
        val sender = ScriptedMissionSender { frame, _ ->
            when {
                isHeadFrame(frame) -> latch.onSnapshot(snapshot(headAck = WaypointHeadAckLite(success = true, errorCode = 0)))
                isDataFrame(frame) -> {
                    dataSendCount += 1
                    when (dataSendCount) {
                        1 -> latch.onSnapshot(snapshot(dataAck = WaypointDataAckLite(success = true, startIndex = 0, errorCode = 0)))
                        2 -> latch.onSnapshot(snapshot(dataAck = WaypointDataAckLite(success = false, startIndex = 10, errorCode = 1)))
                        3 -> latch.onSnapshot(snapshot(dataAck = WaypointDataAckLite(success = true, startIndex = 0, errorCode = 0)))
                    }
                }
            }
        }
        val uploader = WaypointUploader(sender, latch)

        val items = (0 until 12).map { idx ->
            missionItem(
                seq = idx,
                lat = 39.9 + (idx * 0.001),
                lng = 116.3 + (idx * 0.001),
            )
        }

        assertTrue(uploader.upload(items, missionId = 0x1234L))
        assertEquals(4, sender.frames.size)

        val firstTail = sender.frames[2]
        val retriedTail = sender.frames[3]
        assertTrue(firstTail.contentEquals(retriedTail))
        assertEquals(WaypointProtocol.SUB_WAYPOINT_DATA, firstTail[6].toInt() and 0xFF)
        assertEquals(2, firstTail[7].toInt() and 0xFF)
        assertEquals(11, firstTail[8].toInt() and 0xFF)
    }

    @Test
    fun uploadFailsOnRejectedHeadAck() {
        val latch = MissionTelemetryLatch()
        val sender = ScriptedMissionSender { frame, _ ->
            if (isHeadFrame(frame)) {
                latch.onSnapshot(snapshot(headAck = WaypointHeadAckLite(success = false, errorCode = 3)))
            }
        }
        val uploader = WaypointUploader(sender, latch)

        val ok = uploader.upload(listOf(missionItem(seq = 0, lat = 39.9, lng = 116.3)), missionId = 1L)
        assertFalse(ok)
        assertEquals("Head upload rejected (error_code=3)", uploader.lastError)
        assertEquals(1, sender.frames.size)
    }

    @Test
    fun takeoffSendsPythonCompatibleFrame() {
        val sender = ScriptedMissionSender { _, _ -> }
        val uploader = WaypointUploader(sender, null)

        assertTrue(uploader.takeoff())
        assertEquals(1, sender.frames.size)
        assertEquals("fffd08000103048d00010183", sender.frames.single().joinToString("") { "%02x".format(it.toInt() and 0xFF) })
    }

    @Test
    fun landSendsPythonCompatibleFrame() {
        val sender = ScriptedMissionSender { _, _ -> }
        val uploader = WaypointUploader(sender, null)

        assertTrue(uploader.land())
        assertEquals(1, sender.frames.size)
        assertEquals("fffd08000103048f00020182", sender.frames.single().joinToString("") { "%02x".format(it.toInt() and 0xFF) })
    }

    @Test
    fun returnToHomeSendsPythonCompatibleFrame() {
        val sender = ScriptedMissionSender { _, _ -> }
        val uploader = WaypointUploader(sender, null)

        assertTrue(uploader.returnToHome())
        assertEquals(1, sender.frames.size)
        assertEquals("fffd0800010304000003010c", sender.frames.single().joinToString("") { "%02x".format(it.toInt() and 0xFF) })
    }

    @Test
    fun startMissionWaitsForTaskAckConfirmation() {
        val latch = MissionTelemetryLatch()
        val sender = ScriptedMissionSender { frame, _ ->
            if (isTaskFrame(frame)) {
                latch.onSnapshot(
                    snapshot(
                        taskAck = WaypointTaskAckLite(
                            isStart = true,
                            taskId = 0x1234L,
                            startIndex = 0,
                            ackStatus = 0,
                            seqId = 1,
                        )
                    )
                )
            }
        }
        val uploader = WaypointUploader(sender, latch)

        assertTrue(uploader.startMission(0x1234L, 0))
        assertEquals(1, sender.frames.size)
        assertTrue(isTaskFrame(sender.frames.single()))
    }

    @Test
    fun startMissionFailsOnRejectedTaskAck() {
        val latch = MissionTelemetryLatch()
        val sender = ScriptedMissionSender { frame, _ ->
            if (isTaskFrame(frame)) {
                latch.onSnapshot(
                    snapshot(
                        taskAck = WaypointTaskAckLite(
                            isStart = true,
                            taskId = 0x1234L,
                            startIndex = 0,
                            ackStatus = 2,
                            seqId = 1,
                        )
                    )
                )
            }
        }
        val uploader = WaypointUploader(sender, latch)

        assertFalse(uploader.startMission(0x1234L, 0))
        assertEquals("Mission start rejected (ack_status=2)", uploader.lastError)
    }

    @Test
    fun startMissionCanConfirmFromProgressRouteChange() {
        val latch = MissionTelemetryLatch()
        latch.onSnapshot(
            snapshot(
                progress = WaypointProgressLite(
                    routeId = 10L,
                    wpIndex = 0,
                    wpProgress = 0,
                    wpHoverCounter = 0,
                    wpSum = 2,
                    currentTimeS = 0,
                    totalTimeS = 0,
                    currentDistanceM = 0,
                    totalDistanceM = 0,
                )
            )
        )
        val sender = ScriptedMissionSender { frame, _ ->
            if (isTaskFrame(frame)) {
                latch.onSnapshot(
                    snapshot(
                        progress = WaypointProgressLite(
                            routeId = 11L,
                            wpIndex = 0,
                            wpProgress = 5,
                            wpHoverCounter = 0,
                            wpSum = 2,
                            currentTimeS = 1,
                            totalTimeS = 30,
                            currentDistanceM = 1,
                            totalDistanceM = 100,
                        )
                    )
                )
            }
        }
        val uploader = WaypointUploader(sender, latch)

        assertTrue(uploader.startMission(0x1234L, 0))
    }

    @Test
    fun startMissionCanConfirmFromWaypointMode() {
        val latch = MissionTelemetryLatch()
        latch.onSnapshot(snapshot(flightState = flightState(waypointMode = false)))
        val sender = ScriptedMissionSender { frame, _ ->
            if (isTaskFrame(frame)) {
                latch.onSnapshot(snapshot(flightState = flightState(waypointMode = true)))
            }
        }
        val uploader = WaypointUploader(sender, latch)

        assertTrue(uploader.startMission(0x1234L, 0))
    }

    private fun snapshot(
        flightState: FlightStateLite? = null,
        headAck: WaypointHeadAckLite? = null,
        dataAck: WaypointDataAckLite? = null,
        taskAck: WaypointTaskAckLite? = null,
        progress: WaypointProgressLite? = null,
    ): TelemetrySnapshotLite = TelemetrySnapshotLite(
        gps = null,
        flightState = flightState,
        flightSettings = null,
        waypointHeadAck = headAck,
        waypointDataAck = dataAck,
        waypointTaskAck = taskAck,
        waypointProgress = progress,
        lastUpdatedAtMs = System.currentTimeMillis(),
    )

    private fun missionItem(
        seq: Int,
        lat: Double,
        lng: Double,
        alt: Double = 50.0,
        param4: Double = 0.0,
    ): MissionItemIntLite = MissionItemIntLite(
        targetSystem = 1,
        targetComponent = 1,
        seq = seq,
        frame = 3,
        command = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
        current = 0,
        autocontinue = 1,
        param1 = 0.0,
        param2 = 0.0,
        param3 = 0.0,
        param4 = param4,
        x = (lat * 1e7).toInt(),
        y = (lng * 1e7).toInt(),
        z = alt,
    )

    private fun isHeadFrame(frame: ByteArray): Boolean =
        frame.size >= 7 &&
            (frame[4].toInt() and 0xFF) == 0x00 &&
            (frame[5].toInt() and 0xFF) == 0x12 &&
            (frame[6].toInt() and 0xFF) == WaypointProtocol.SUB_WAYPOINT_HEAD

    private fun isDataFrame(frame: ByteArray): Boolean =
        frame.size >= 7 &&
            (frame[4].toInt() and 0xFF) == 0x00 &&
            (frame[5].toInt() and 0xFF) == 0x12 &&
            (frame[6].toInt() and 0xFF) == WaypointProtocol.SUB_WAYPOINT_DATA

    private fun isTaskFrame(frame: ByteArray): Boolean =
        frame.size >= 7 &&
            (frame[4].toInt() and 0xFF) == 0x01 &&
            (frame[5].toInt() and 0xFF) == 0x03 &&
            (frame[6].toInt() and 0xFF) == WaypointProtocol.SUB_WAYPOINT_TASK

    private fun ByteArray.waypointYawDeg(waypointIndexInBatch: Int): Int {
        val payloadOffset = 7
        val waypointOffset = payloadOffset + 2 + waypointIndexInBatch * 32
        val yawOffset = waypointOffset + 13
        return ByteBuffer.wrap(this, yawOffset, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
    }

    private fun flightState(waypointMode: Boolean): FlightStateLite = FlightStateLite(
        unlocked = true,
        flying = true,
        gpsDataReceived = true,
        rcConnected = true,
        indoor = false,
        attitudeMode = "gps",
        speedMode = "high",
        waypointMode = waypointMode,
        takingOff = false,
        cannotTakeoff = false,
    )

    private class ScriptedMissionSender(
        private val onSend: (ByteArray, Int) -> Unit,
    ) : MissionFrameSender {
        val frames = mutableListOf<ByteArray>()

        override fun sendFrame(frame: ByteArray): Boolean {
            val copy = frame.copyOf()
            frames += copy
            onSend(copy, frames.size)
            return true
        }
    }
}
