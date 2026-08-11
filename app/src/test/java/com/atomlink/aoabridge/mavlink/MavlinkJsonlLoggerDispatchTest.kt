package com.atomlink.aoabridge.mavlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MavlinkJsonlLoggerDispatchTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun logDispatchWritesExpectedFields() {
        val logger = MavlinkJsonlLogger(tmp.root)
        val trace = DispatchTrace(
            tsSeconds = 1723402145.123,
            messageType = "CommandLong",
            msgId = 76L,
            cmd = 22,
            cmdName = "NAV_TAKEOFF",
            targetSystem = 1,
            targetComponent = 1,
            srcSystem = 255,
            srcComponent = 190,
            sequence = 42,
        )
        trace.consumedByBuiltin = false
        trace.commandAcks += CommandAckRecord(
            cmd = 22,
            cmdName = "NAV_TAKEOFF",
            result = "ACCEPTED",
            srcComponent = 1,
        )
        trace.potensicFrames += "TAKE_PHOTO"

        logger.logDispatch(trace)
        logger.close()

        val contents = logger.path.readText()
        val line = contents.lineSequence()
            .first { it.contains("\"event\":\"mavlink_command_dispatched\"") }

        assertTrue("must record inbound cmd_name", line.contains("\"cmd_name\":\"NAV_TAKEOFF\""))
        assertTrue("must record inbound seq", line.contains("\"seq\":42"))
        assertTrue("must record consumed_by_builtin", line.contains("\"consumed_by_builtin\":false"))
        assertTrue("must record ACK result", line.contains("\"result\":\"ACCEPTED\""))
        assertTrue("must record ACK src_comp", line.contains("\"src_comp\":1"))
        assertTrue("must record potensic frame tag", line.contains("\"potensic_frames\":[\"TAKE_PHOTO\"]"))
    }

    @Test
    fun logDispatchEmitsEmptyArraysWhenNothingCaptured() {
        val logger = MavlinkJsonlLogger(tmp.root)
        val trace = DispatchTrace(
            tsSeconds = 1.0,
            messageType = "CommandLong",
            msgId = 76L,
            cmd = 999,
            cmdName = null,
            targetSystem = 1,
            targetComponent = 1,
            srcSystem = 255,
            srcComponent = 190,
            sequence = 0,
        )

        logger.logDispatch(trace)
        logger.close()

        val line = logger.path.readText().lineSequence()
            .first { it.contains("mavlink_command_dispatched") }
        assertTrue("cmd_name null preserved", line.contains("\"cmd_name\":null"))
        assertTrue("empty acks", line.contains("\"acks\":[]"))
        assertTrue("empty mission_acks", line.contains("\"mission_acks\":[]"))
        assertTrue("empty potensic_frames", line.contains("\"potensic_frames\":[]"))
    }

    @Test
    fun logDispatchIncludesMissionAckRecord() {
        val logger = MavlinkJsonlLogger(tmp.root)
        val trace = DispatchTrace(
            tsSeconds = 2.0,
            messageType = "MissionCount",
            msgId = 44L,
            cmd = null,
            cmdName = null,
            targetSystem = 1,
            targetComponent = 1,
            srcSystem = 255,
            srcComponent = 190,
            sequence = 5,
        )
        trace.missionAcks += MissionAckRecord(
            result = "MAV_MISSION_ACCEPTED",
            missionType = "MISSION",
            srcComponent = 1,
        )

        logger.logDispatch(trace)
        logger.close()

        val line = logger.path.readText().lineSequence()
            .first { it.contains("mavlink_command_dispatched") }
        assertEquals(
            "expected exactly one mission ack",
            1,
            "\"result\":\"MAV_MISSION_ACCEPTED\"".toRegex().findAll(line).count(),
        )
        assertTrue(line.contains("\"mission_type\":\"MISSION\""))
    }
}
