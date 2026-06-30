package com.atomlink.aoabridge.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class LogExportTest {

    @Test
    fun latestJsonlLogsReturnsNewestMissionAndMavlinkLogs() {
        val filesDir = Files.createTempDirectory("log-export-test").toFile()
        val logDir = filesDir.resolve("logs").also { it.mkdirs() }

        val mavlinkOld = logDir.resolve("mavlink-20240101-000000.jsonl").apply { writeText("old") }
        val mavlinkNew = logDir.resolve("mavlink-20240101-000001.jsonl").apply { writeText("new") }
        val missionOld = logDir.resolve("mission-20240101-000000.jsonl").apply { writeText("old") }
        val missionNew = logDir.resolve("mission-20240101-000001.jsonl").apply { writeText("new") }
        logDir.resolve("other-20240101-000001.jsonl").writeText("ignore")

        assertTrue(mavlinkOld.setLastModified(1_000L))
        assertTrue(mavlinkNew.setLastModified(2_000L))
        assertTrue(missionOld.setLastModified(3_000L))
        assertTrue(missionNew.setLastModified(4_000L))

        val logs = LogExport.latestJsonlLogs(filesDir)

        assertEquals(listOf(mavlinkNew.name, missionNew.name), logs.map { it.name })
    }

    @Test
    fun latestJsonlLogsReturnsEmptyWhenLogsDirMissing() {
        val filesDir = Files.createTempDirectory("log-export-test").toFile()
        assertTrue(LogExport.latestJsonlLogs(filesDir).isEmpty())
    }
}
