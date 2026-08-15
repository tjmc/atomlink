package com.atomlink.aoabridge.mission

import com.atomlink.aoabridge.telemetry.EmptyMarkerLite
import com.atomlink.aoabridge.telemetry.FpvStatusLite
import com.atomlink.aoabridge.telemetry.HomePointLite
import com.atomlink.aoabridge.telemetry.NoFlyZoneLite
import com.atomlink.aoabridge.telemetry.RcBindResultLite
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
    fun logTxLabelsPhotoIntervalStartAsTakePhoto() {
        val dir = Files.createTempDirectory("mission-jsonl-test").toFile()
        val logger = MissionDebugJsonlLogger(dir)

        logger.logTx(WaypointProtocol.buildPhotoIntervalStartFrame())
        logger.close()

        val line = logger.path.readLines().single()
        assertTrue(line.contains("\"event\":\"take_photo_tx\""))
        assertTrue(line.contains("\"sub\":81"))
        assertTrue(line.contains("\"payload_hex\":\"\""))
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

    @Test
    fun onSnapshotLogsNewTelemetryRecords() {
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
            homePoint = HomePointLite(
                longitudeDeg = -82.9262617,
                latitudeDeg = 39.9602887,
                syncFlag = 1,
                initFlag = 1,
                typeCode = 2,
            ),
            noFlyZone = NoFlyZoneLite(
                located = true,
                restricted = false,
                near = true,
                statusCode = 7,
                distanceM = 800,
            ),
            rcBindResult = RcBindResultLite(
                typeCode = 2,
                success = true,
                bound = true,
            ),
            fpvStatus = FpvStatusLite(
                raw = byteArrayOf(0x00, 0x0F, 0x5F, 0x6F),
            ),
            emptyMarker = EmptyMarkerLite(),
            lastUpdatedAtMs = 1L,
        )

        logger.onSnapshot(snapshot)
        logger.close()

        val text = logger.path.readText()
        assertTrue(text.contains("\"event\":\"home_point\""))
        assertTrue(text.contains("\"latitude_deg\":39.9602887"))
        assertTrue(text.contains("\"event\":\"no_fly_zone\""))
        assertTrue(text.contains("\"distance_m\":800"))
        assertTrue(text.contains("\"event\":\"rc_bind_result\""))
        assertTrue(text.contains("\"bound\":true"))
        assertTrue(text.contains("\"event\":\"fpv_status\""))
        assertTrue(text.contains("\"payload_hex\":\"000f5f6f\""))
        assertTrue(text.contains("\"event\":\"empty_marker\""))
    }

    @Test
    fun onSnapshotDedupesFpvStatusByPayload() {
        val dir = Files.createTempDirectory("mission-jsonl-test").toFile()
        val logger = MissionDebugJsonlLogger(dir)
        val first = TelemetrySnapshotLite(
            gps = null,
            flightState = null,
            flightSettings = null,
            waypointHeadAck = null,
            waypointDataAck = null,
            waypointTaskAck = null,
            waypointProgress = null,
            fpvStatus = FpvStatusLite(byteArrayOf(0x00, 0x0F, 0x5F, 0x6F)),
            lastUpdatedAtMs = 1L,
        )
        val second = first.copy(
            fpvStatus = FpvStatusLite(byteArrayOf(0x00, 0x0F, 0x5F, 0x6F)),
            lastUpdatedAtMs = 2L,
        )

        logger.onSnapshot(first)
        logger.onSnapshot(second)
        logger.close()

        val lines = logger.path.readLines()
        assertEquals(1, lines.size)
        assertTrue(lines.single().contains("\"event\":\"fpv_status\""))
    }
}
