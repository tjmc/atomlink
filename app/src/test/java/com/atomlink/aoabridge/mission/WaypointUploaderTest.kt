package com.atomlink.aoabridge.mission

import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.atomlink.aoabridge.telemetry.WaypointDataAckLite
import com.atomlink.aoabridge.telemetry.WaypointHeadAckLite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaypointUploaderTest {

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

    private fun snapshot(
        headAck: WaypointHeadAckLite? = null,
        dataAck: WaypointDataAckLite? = null,
    ): TelemetrySnapshotLite = TelemetrySnapshotLite(
        gps = null,
        flightState = null,
        flightSettings = null,
        waypointHeadAck = headAck,
        waypointDataAck = dataAck,
        waypointTaskAck = null,
        waypointProgress = null,
        lastUpdatedAtMs = System.currentTimeMillis(),
    )

    private fun missionItem(
        seq: Int,
        lat: Double,
        lng: Double,
        alt: Double = 50.0,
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
        param4 = 0.0,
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
