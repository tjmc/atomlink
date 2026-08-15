package com.atomlink.aoabridge.mission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WaypointProtocolTest {
    @Test
    fun encodeWaypointMatchesParityFixtureHex() {
        val wp1 = WaypointProtocol.encodeWaypoint(
            latE7 = 399602343,
            lngE7 = -829262401,
            altM = 30.0,
            speedMs = 10.0,
            gimbalType = 2,
            gimbalPitchDeg = -90.0,
            hoverTime = 2,
            action = WaypointProtocol.ACTION_PHOTO,
        )
        val wp2 = WaypointProtocol.encodeWaypoint(
            latE7 = 399602322,
            lngE7 = -829262401,
            altM = 36.0,
            speedMs = 10.0,
            gimbalType = 2,
            gimbalPitchDeg = -90.0,
            hoverTime = 3,
            action = WaypointProtocol.ACTION_PHOTO,
        )

        assertEquals(
            "a772d117bf7592ce2c01640000000002a60102000a000000000000000000f401",
            wp1.toHex(),
        )
        assertEquals(
            "9272d117bf7592ce6801640000000002a60103000a000000000000000000f401",
            wp2.toHex(),
        )

        val batch = WaypointProtocol.encodeDataBatch(0, listOf(wp1, wp2))
        assertEquals(
            "0201" +
                "a772d117bf7592ce2c01640000000002a60102000a000000000000000000f401" +
                "9272d117bf7592ce6801640000000002a60103000a000000000000000000f401",
            batch.toHex(),
        )
    }

    @Test
    fun mavCmdToActionAcceptsLegacyAndQgcVideoCommandIds() {
        assertEquals(WaypointProtocol.ACTION_START_RECORD, WaypointProtocol.mavCmdToAction(2004))
        assertEquals(WaypointProtocol.ACTION_STOP_RECORD, WaypointProtocol.mavCmdToAction(2005))
        assertEquals(WaypointProtocol.ACTION_START_RECORD, WaypointProtocol.mavCmdToAction(2500))
        assertEquals(WaypointProtocol.ACTION_STOP_RECORD, WaypointProtocol.mavCmdToAction(2501))
    }

    @Test
    fun encodeHeadMatchesPythonLayout() {
        val head = WaypointProtocol.encodeHead(
            missionId = 12345L,
            count = 10,
            start = 0,
            finishAction = WaypointProtocol.FINISH_LAND,
            lostAction = WaypointProtocol.LOST_RETURN,
        )

        val bb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(14, head.size)
        assertEquals(12345L, bb.long)
        assertEquals(10, head[8].u8())
        assertEquals(1, head[9].u8())
        assertEquals(WaypointProtocol.FINISH_LAND, head[10].u8())
        assertEquals(WaypointProtocol.LOST_RETURN, head[11].u8())
        assertEquals(32, ByteBuffer.wrap(head, 12, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt())
    }

    @Test
    fun buildKFramesUseExpectedChecksumAndHeaders() {
        val payload = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val frame = WaypointProtocol.buildKFrameWithSub(
            WaypointProtocol.CMD_MEDIA,
            WaypointProtocol.SUB_WAYPOINT_HEAD,
            payload,
        )

        assertTrue(frame.copyOfRange(0, 2).contentEquals(byteArrayOf(0xFF.toByte(), 0xFD.toByte())))
        assertEquals(payload.size + 4, le16(frame, 2))
        assertEquals(WaypointProtocol.CMD_MEDIA, le16(frame, 4))
        assertEquals(WaypointProtocol.SUB_WAYPOINT_HEAD, frame[6].u8())
        assertEquals(frame.last().u8(), xor(frame, 2, frame.lastIndex))

        val simple = WaypointProtocol.buildKFrame(WaypointProtocol.CMD_FLIGHT_CTRL, byteArrayOf(0x55.toByte()))
        assertEquals(4, le16(simple, 2))
        assertEquals(WaypointProtocol.CMD_FLIGHT_CTRL, le16(simple, 4))
        assertEquals(simple.last().u8(), xor(simple, 2, simple.lastIndex))
    }

    @Test
    fun encodeWaypointTaskAndMissionStartFrameUseIncrementingRequestIds() {
        WaypointProtocol.resetWaypointTaskRequestIdForTests(0x007D)

        val payload = WaypointProtocol.encodeWaypointTask(0x008A, true, 12345L, 0)
        assertEquals(12, payload.size)
        assertEquals(0x008A, le16(payload, 0))
        assertEquals(1, payload[2].u8())
        assertEquals(12345L, ByteBuffer.wrap(payload, 3, 8).order(ByteOrder.LITTLE_ENDIAN).long)
        assertEquals(1, payload[11].u8())

        val startFrame = WaypointProtocol.buildMissionStartFrame(12345L, 0)
        assertEquals("fffd100001031a7d00013930000000000000017c", startFrame.toHex())

        val stopFrame = WaypointProtocol.buildMissionStopFrame(999L)
        assertEquals(0x007E, le16(stopFrame, 7))
        assertEquals(0, stopFrame[9].u8())
    }

    @Test
    fun flightHeartbeatFrameMatchesStockAppAndPython() {
        assertEquals("fffd0600000300000005", WaypointProtocol.buildFlightHeartbeatFrame().toHex())
    }

    @Test
    fun flightSettingsReadFrameMatchesStockAppGetConfig() {
        // Official app capture (aoa_beginner_mode.log): cmd=0x0301 sub=0x02 GET current
        // config with a 2-byte LE request token.  Token 0x81 => fffd0600010302810087.
        val frame = WaypointProtocol.buildFlightSettingsReadFrame(0x81)
        assertEquals("fffd0600010302810087", frame.toHex())
    }

    @Test
    fun cameraTriggerFramesClampAndResetLikePython() {
        val enable = WaypointProtocol.buildCameraTriggerEnableFrame(500)
        assertEquals("fffd0c0000121a0101d00700000000d3", enable.toHex())

        val disable = WaypointProtocol.buildCameraTriggerDisableFrame()
        assertEquals("fffd0c0000121a010000000000000005", disable.toHex())

        val plainRecord = WaypointProtocol.buildCameraProFrame(
            WaypointProtocol.CAML_MODE_RECORD,
            WaypointProtocol.CAML_SUB_SINGLE,
            0,
        )
        assertEquals("fffd0c0000121a000000000000000004", plainRecord.toHex())

        val takePhoto = WaypointProtocol.buildTakePhotoFrame()
        assertEquals("fffd040000125147", takePhoto.toHex())

        val photoIntervalStart = WaypointProtocol.buildPhotoIntervalStartFrame()
        assertEquals("fffd040000125147", photoIntervalStart.toHex())

        val photoRes43 = WaypointProtocol.buildSetPhotoResolutionFrame(1)
        assertEquals("fffd0500001209011f", photoRes43.toHex())

        val videoRes4k = WaypointProtocol.buildSetRecordResolutionFrame(0)
        assertEquals("fffd05000012070010", videoRes4k.toHex())

        val recordToggle = WaypointProtocol.buildToggleRecordVideoFrame()
        assertEquals("fffd040000125046", recordToggle.toHex())

        val recordStart = WaypointProtocol.buildRecordVideoFrame(true)
        assertEquals("fffd05000012500146", recordStart.toHex())
    }

    @Test
    fun setCameraModeFrameMatchesStockSerializer() {
        val photo = WaypointProtocol.buildSetCameraModeFrame(
            WaypointProtocol.CAML_MODE_PHOTO,
            WaypointProtocol.CAML_SUB_SINGLE,
        )
        val video = WaypointProtocol.buildSetCameraModeFrame(
            WaypointProtocol.CAML_MODE_RECORD,
            WaypointProtocol.CAML_SUB_SINGLE,
        )

        assertEquals("fffd0600001203010016", photo.toHex())
        assertEquals("fffd0600001203000017", video.toHex())
    }

    @Test
    fun gimbalPresetFrameMatchesPythonFallbackWireFormat() {
        val level = WaypointProtocol.buildGimbalPresetFrame(1)
        val down90 = WaypointProtocol.buildGimbalPresetFrame(2)
        val down45 = WaypointProtocol.buildGimbalPresetFrame(3)

        assertEquals("fffd0e000603011900000000000000000013", level.toHex())
        assertEquals("fffd0e000603021900000000000000000010", down90.toHex())
        assertEquals("fffd0e000603031900000000000000000011", down45.toHex())
    }

    @Test
    fun missionClearFrameUsesMediaChannelSubcommand() {
        val clear = WaypointProtocol.buildMissionClearFrame()
        assertEquals("fffd040000128492", clear.toHex())
    }

    @Test
    fun setWbExposureFrameManualExp() {
        // iso=400, 1/1000s shutter, 5500K wb, manual exposure, auto wb
        val frame = WaypointProtocol.buildSetWbExposureFrame(
            iso = 400,
            ssUp = 1,
            ssDown = 1000,
            wbKelvin = 5500,
            manualExp = true,
            autoWb = true,
        )
        assertEquals("fffd0f0000121c010100e8039001007c150012", frame.toHex())
    }

    @Test
    fun setWbExposureFrameAutoExp() {
        // auto exposure → byte[10] = 0x01 (inverted isManualExp)
        val frame = WaypointProtocol.buildSetWbExposureFrame(
            iso = 400,
            ssUp = 1,
            ssDown = 1000,
            wbKelvin = 5500,
            manualExp = false,
            autoWb = true,
        )
        assertEquals("fffd0f0000121c010100e8039001007c150113", frame.toHex())
    }

    @Test
    fun setWbExposureFrameManualWb() {
        // manual WB → byte[7] = 0x01, wb values take effect
        val frame = WaypointProtocol.buildSetWbExposureFrame(
            iso = 800,
            ssUp = 1,
            ssDown = 500,
            wbKelvin = 3200,
            manualExp = true,
            autoWb = false,
        )
        // iso=800=0x320, ssUp=1, ssDown=500=0x1F4, wbKelvin=3200=0x0C80, manualExp=true→byte[10]=0
        // manualWb=true→byte[7]=0x01
        assertEquals("fffd0f0000121c010100f401200301800c005a", frame.toHex())
    }

    @Test
    fun buildFlightSettingsFrameMatchesPythonWireFormat() {
        val frame = WaypointProtocol.buildFlightSettingsFrame(
            limitHeight = 120,
            limitDistance = 500,
            returnHeight = 80,
            beginnerMode = false,
            rockerMode = 0,
            lostAction = 0,
            speedMode = 1,
        )

        assertEquals("fffd140001030100007800f40150000000000100000000cb", frame.toHex())
    }

    private fun Byte.u8(): Int = toInt() and 0xFF

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.u8()) }

    private fun le16(data: ByteArray, offset: Int): Int =
        (data[offset].u8()) or (data[offset + 1].u8() shl 8)

    private fun xor(data: ByteArray, start: Int, endExclusive: Int): Int {
        var value = 0
        for (i in start until endExclusive) {
            value = value xor data[i].u8()
        }
        return value
    }
}
