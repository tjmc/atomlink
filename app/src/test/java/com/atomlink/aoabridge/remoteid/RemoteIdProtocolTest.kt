package com.atomlink.aoabridge.remoteid

import com.atomlink.aoabridge.mission.MissionDebugJsonlLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class RemoteIdProtocolTest {

    @Test
    fun buildRemoteIdWriteFrameMatchesExpectedShape() {
        val frame = RemoteIdProtocol.buildRemoteIdWriteFrame(
            config = RemoteIdProtocol.Config(
                regionCode = "US",
                registryId = "REG123",
                productType = 2,
            ),
            operatorId = "OP456",
            selfId = "SN789",
        )

        assertEquals(0xFF, frame[0].toInt() and 0xFF)
        assertEquals(0xFD, frame[1].toInt() and 0xFF)
        assertEquals(0x00, frame[4].toInt() and 0xFF)
        assertEquals(0x12, frame[5].toInt() and 0xFF)
        assertEquals(RemoteIdProtocol.SUB_REMOTE_ID_WRITE, frame[6].toInt() and 0xFF)
        assertEquals(0x01, frame[7].toInt() and 0xFF)
        assertEquals(slinkChecksum(frame.copyOf(frame.size - 1)), frame.last().toInt() and 0xFF)

        val json = String(frame.copyOfRange(8, frame.size - 1), StandardCharsets.UTF_8)
        assertEquals(
            "{\"region_code\":\"US\",\"region_name\":\"\",\"registry_code\":\"\",\"product_type\":2,\"registry_id\":\"REG123\",\"operator_id\":\"OP456\",\"self_id\":\"SN789\"}",
            json,
        )
    }

    @Test
    fun buildRemoteIdReadFrameMatchesExpectedShape() {
        val frame = RemoteIdProtocol.buildRemoteIdReadFrame()

        assertEquals(0xFF, frame[0].toInt() and 0xFF)
        assertEquals(0xFD, frame[1].toInt() and 0xFF)
        assertEquals(0x00, frame[4].toInt() and 0xFF)
        assertEquals(0x12, frame[5].toInt() and 0xFF)
        assertEquals(RemoteIdProtocol.SUB_REMOTE_ID_READ, frame[6].toInt() and 0xFF)
        assertEquals(0x00, frame[7].toInt() and 0xFF)
        assertEquals(slinkChecksum(frame.copyOf(frame.size - 1)), frame.last().toInt() and 0xFF)
    }

    @Test
    fun missionLoggerLabelsRemoteIdWriteFrames() {
        val dir = Files.createTempDirectory("remoteid-jsonl-test").toFile()
        val logger = MissionDebugJsonlLogger(dir)
        val frame = RemoteIdProtocol.buildRemoteIdWriteFrame(
            config = RemoteIdProtocol.Config(regionCode = "US", registryId = "REG123"),
            operatorId = "OP456",
            selfId = "SN789",
        )

        logger.logTx(frame, source = "remote_id")
        logger.close()

        val line = logger.path.readLines().single()
        assertTrue(line.contains("\"event\":\"remote_id_write_tx\""))
        assertTrue(line.contains("\"source\":\"remote_id\""))
    }

    private fun slinkChecksum(frame: ByteArray): Int {
        var value = 0
        for (i in 2 until frame.size) {
            value = value xor (frame[i].toInt() and 0xFF)
        }
        return value and 0xFF
    }
}
