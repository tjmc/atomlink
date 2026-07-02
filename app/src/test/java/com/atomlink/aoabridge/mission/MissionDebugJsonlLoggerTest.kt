package com.atomlink.aoabridge.mission

import com.atomlink.aoabridge.telemetry.RemoteIdConfigLite
import com.atomlink.aoabridge.telemetry.RemoteIdEntryLite
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.atomlink.aoabridge.telemetry.WaypointDataAckLite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class MissionDebugJsonlLoggerTest {

    @Test
    fun logTxWritesWaypointDataRecord() {
        val dir = Files.createTempDirectory("mission-jsonl-test").toFile()
        val logger = MissionDebugJsonlLogger(dir)

        val frame = WaypointProtocol.buildKFrameWithSub(
            WaypointProtocol.CMD_MEDIA,
            WaypointProtocol.SUB_WAYPOINT_DATA,
            WaypointProtocol.encodeDataBatch(0, listOf(ByteArray(32))),
        )
        logger.logTx(frame)
        logger.close()

        val line = logger.path.readLines().single()
        assertTrue(line.contains("\"dir\":\"out\""))
        assertTrue(line.contains("\"event\":\"waypoint_data_tx\""))
        assertTrue(line.contains("\"cmd\":4608"))
        assertTrue(line.contains("\"sub\":129"))
        assertTrue(line.contains("\"frame_hex\":"))
    }

    @Test
    fun onSnapshotAlwaysLogsEveryAck() {
        val dir = Files.createTempDirectory("mission-jsonl-test").toFile()
        val logger = MissionDebugJsonlLogger(dir)
        val snapshot = TelemetrySnapshotLite(
            gps = null,
            flightState = null,
            flightSettings = null,
            waypointHeadAck = null,
            waypointDataAck = WaypointDataAckLite(success = true, startIndex = 0, errorCode = 0),
            waypointTaskAck = null,
            waypointProgress = null,
            lastUpdatedAtMs = 1L,
        )

        logger.onSnapshot(snapshot)
        logger.onSnapshot(snapshot)
        logger.close()

        val lines = logger.path.readLines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("\"event\":\"waypoint_data_ack\""))
        assertTrue(lines[0].contains("\"success\":true"))
        assertTrue(lines[1].contains("\"event\":\"waypoint_data_ack\""))
        assertTrue(lines[1].contains("\"success\":true"))
    }

    @Test
    fun onSnapshotLogsRemoteIdReadback() {
        val dir = Files.createTempDirectory("mission-jsonl-test").toFile()
        val logger = MissionDebugJsonlLogger(dir)
        val snapshot = TelemetrySnapshotLite(
            gps = null,
            flightState = null,
            flightSettings = null,
            waypointHeadAck = null,
            waypointDataAck = null,
            waypointTaskAck = null,
            waypointProgress = null,
            remoteIdConfig = RemoteIdConfigLite(
                entries = listOf(
                    RemoteIdEntryLite(
                        regionCode = "US",
                        registryId = "REG123",
                        operatorId = "OP456",
                        selfId = "SN789",
                        ridType = 2,
                    )
                )
            ),
            lastUpdatedAtMs = 1L,
        )

        logger.onSnapshot(snapshot)
        logger.close()

        val line = logger.path.readLines().single()
        assertTrue(line.contains("\"event\":\"remote_id_read_rx\""))
        assertTrue(line.contains("\"registry_id\":\"REG123\""))
        assertTrue(line.contains("\"operator_id\":\"OP456\""))
    }
}
