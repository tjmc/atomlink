package com.atomlink.aoabridge.mavlink

import com.divpundir.mavlink.api.MavFrame
import com.divpundir.mavlink.api.MavMessage
import com.divpundir.mavlink.api.wrap
import com.divpundir.mavlink.definitions.common.MavMissionType
import com.divpundir.mavlink.definitions.common.MissionCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class MavlinkJsonlLoggerTest {

    @Test
    fun logOutboundWritesStructuredJsonLine() {
        val dir = Files.createTempDirectory("mav-jsonl-test").toFile()
        val logger = MavlinkJsonlLogger(dir)

        logger.logOutbound(1u, 1u, missionCount(count = 2))
        logger.close()

        val lines = logger.path.readLines()
        assertEquals(1, lines.size)
        val line = lines.single()
        assertTrue(line.contains("\"dir\":\"out\""))
        assertTrue(line.contains("\"type\":\"MissionCount\""))
        assertTrue(line.contains("\"msg_id\":44"))
        assertTrue(line.contains("\"src\":\"1:1\""))
        assertTrue(line.contains("\"tgt\":\"1:1\""))
        assertTrue(line.contains("\"payload_hex\":"))
        assertTrue(line.contains("\"fields\":"))
    }

    @Test
    fun logInboundIncludesSequenceAndChecksum() {
        val dir = Files.createTempDirectory("mav-jsonl-test").toFile()
        val logger = MavlinkJsonlLogger(dir)

        logger.logInbound(
            FakeFrame(
                sequence = 7u,
                systemId = 255u,
                componentId = 190u,
                message = missionCount(count = 0),
                checksum = 0x1234u,
            )
        )
        logger.close()

        val line = logger.path.readLines().single()
        assertTrue(line.contains("\"dir\":\"in\""))
        assertTrue(line.contains("\"src\":\"255:190\""))
        assertTrue(line.contains("\"seq\":7"))
        assertTrue(line.contains("\"checksum\":4660"))
    }

    private fun missionCount(count: Int): MissionCount = MissionCount {
        targetSystem = 1u
        targetComponent = 1u
        this.count = count.toUShort()
        missionType = MavMissionType.MISSION.wrap()
        opaqueId = 0u
    }

    private data class FakeFrame<T>(
        override val sequence: UByte,
        override val systemId: UByte,
        override val componentId: UByte,
        override val message: T,
        override val checksum: UShort,
    ) : MavFrame<T>
}
