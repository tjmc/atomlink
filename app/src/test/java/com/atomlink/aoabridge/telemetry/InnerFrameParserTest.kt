package com.atomlink.aoabridge.telemetry

import com.atomlink.aoabridge.mission.WaypointProtocol
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InnerFrameParserTest {

    @Test
    fun parseGeoTofFromFeFrame() {
        val payload = geoPayload(tofHeightM = 1.75f)

        val update = parseSingle(buildFeFrame(0x0800, payload), outerType = 0x14)
        val geo = update.geo
        assertNotNull(geo)
        assertEquals(1.75, geo!!.tofHeightM, 0.0001)
    }

    @Test
    fun parseGeoTofFromSlinkFrame() {
        val payload = geoPayload(tofHeightM = 2.5f)

        val update = parseSingle(buildSlinkFrame(0x0008, payload), outerType = 0x14)
        val geo = update.geo
        assertNotNull(geo)
        assertEquals(2.5, geo!!.tofHeightM, 0.0001)
    }

    @Test
    fun parseFlightStateIncludesMissionBits() {
        val payload = ByteArray(32)
        payload[0] = 0x07 // unlocked + flying + gps
        payload[1] = 0x18 // rcConnected(bit3) + takingOff(bit4)
        payload[2] = 0x12 // speed=high(2), attitude=gps(2)
        payload[11] = 0x80.toByte() // cannotTakeoff
        payload[25] = 0x40 // waypointMode

        val update = parseSingle(buildSlinkFrame(0x0202, payload), outerType = 0x14)
        val state = update.flightState
        assertNotNull(state)
        assertTrue(state!!.unlocked)
        assertTrue(state.flying)
        assertTrue(state.gpsDataReceived)
        assertTrue(state.rcConnected)
        assertEquals("gps", state.attitudeMode)
        assertEquals("high", state.speedMode)
        assertTrue(state.waypointMode)
        assertTrue(state.takingOff)
        assertTrue(state.cannotTakeoff)
    }

    @Test
    fun parseWaypointUploadAcksFromMediaFrames() {
        val head = parseSingle(
            WaypointProtocol.buildKFrameWithSub(0x1200, 0x80, byteArrayOf(0x00)),
            outerType = 0x15,
        )
        val headAck = requireNotNull(head.waypointHeadAck)
        assertTrue(headAck.success)
        assertEquals(0, headAck.errorCode)

        val data = parseSingle(
            WaypointProtocol.buildKFrameWithSub(0x1200, 0x82, byteArrayOf(0x01, 0x05)),
            outerType = 0x15,
        )
        val dataAck = requireNotNull(data.waypointDataAck)
        assertFalse(dataAck.success)
        assertEquals(4, dataAck.startIndex)
        assertEquals(1, dataAck.errorCode)
    }

    @Test
    fun parseWaypointTaskAckFromFlightControlFrame() {
        val payload = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x1A.toByte())
            .putShort(7)
            .put(0x00.toByte())
            .put(0x01.toByte())
            .putLong(99999L)
            .put(0x03.toByte())
            .array()

        val update = parseSingle(buildSlinkFrame(0x0301, payload), outerType = 0x14)
        val ack = update.waypointTaskAck
        assertNotNull(ack)
        assertEquals(7, ack!!.seqId)
        assertEquals(0, ack.ackStatus)
        assertTrue(ack.isStart)
        assertEquals(99999L, ack.taskId)
        assertEquals(3, ack.startIndex)
    }

    @Test
    fun parseWaypointProgressFromSlinkFrame() {
        val payload = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(7777L)
            .put(0x02.toByte())
            .put(0x50.toByte())
            .put(0x00.toByte())
            .put(0x0A.toByte())
            .putInt(120)
            .putInt(300)
            .putInt(250)
            .putInt(1500)
            .putInt(0)
            .array()

        val update = parseSingle(buildSlinkFrame(0x0215, payload), outerType = 0x14)
        val progress = update.waypointProgress
        assertNotNull(progress)
        assertEquals(7777L, progress!!.routeId)
        assertEquals(2, progress.wpIndex)
        assertEquals(80, progress.wpProgress)
        assertEquals(10, progress.wpSum)
        assertEquals(120, progress.currentTimeS)
        assertEquals(1500, progress.totalDistanceM)
    }

    @Test
    fun parseWaypointProgressFromFeFrame() {
        val payload = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(8888L)
            .put(0x03.toByte())
            .put(0x64.toByte())
            .put(0x00.toByte())
            .put(0x0C.toByte())
            .putInt(111)
            .putInt(222)
            .putInt(333)
            .putInt(444)
            .putInt(0)
            .array()

        val update = parseSingle(buildFeFrame(0x1502, payload), outerType = 0x21)
        val progress = requireNotNull(update.waypointProgress)
        assertEquals(8888L, progress.routeId)
        assertEquals(3, progress.wpIndex)
        assertEquals(100, progress.wpProgress)
        assertEquals(12, progress.wpSum)
        assertEquals(444, progress.totalDistanceM)
    }

    @Test
    fun parseHomePointFromFeFrame() {
        val payload = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            .putInt((-829262617).toInt())
            .putInt(399602887)
            .put(1)
            .put(1)
            .put(2)
            .putInt((-829262600).toInt())
            .putInt(399602900)
            .array()

        val update = parseSingle(buildFeFrame(0x0502, payload), outerType = 0x21)
        val home = requireNotNull(update.homePoint)
        assertEquals(39.9602887, home.latitudeDeg, 0.000001)
        assertEquals(-82.9262617, home.longitudeDeg, 0.000001)
        assertEquals(1, home.syncFlag)
        assertEquals(1, home.initFlag)
        assertEquals(2, home.typeCode)
        assertEquals(39.96029, home.takeoffLatitudeDeg!!, 0.00001)
        assertEquals(-82.92626, home.takeoffLongitudeDeg!!, 0.00001)
    }

    @Test
    fun parseNoFlyZoneFromFeFrame() {
        val payload = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .put(1)
            .put(0)
            .put(1)
            .put(7)
            .putShort(800)
            .putInt(0)
            .putShort(0)
            .array()

        val update = parseSingle(buildFeFrame(0x0D02, payload), outerType = 0x21)
        val noFly = requireNotNull(update.noFlyZone)
        assertTrue(noFly.located)
        assertFalse(noFly.restricted)
        assertTrue(noFly.near)
        assertEquals(7, noFly.statusCode)
        assertEquals(800, noFly.distanceM)
    }

    @Test
    fun parseRcBindResultFromFeFrame() {
        val update = parseSingle(buildFeFrame(0x1402, byteArrayOf(2, 1, 1)), outerType = 0x21)
        val bind = requireNotNull(update.rcBindResult)
        assertEquals(2, bind.typeCode)
        assertTrue(bind.success)
        assertTrue(bind.bound)
    }

    @Test
    fun parseEmptyMarkerFromFeFrame() {
        val update = parseSingle(buildFeFrame(0x1000, byteArrayOf(0x00)), outerType = 0x21)
        assertNotNull(update.emptyMarker)
    }

    @Test
    fun parseFpvStatusFromFeFrame() {
        val payload = byteArrayOf(0x00, 0x0F, 0x5F, 0x6F, 0x09, 0x58, 0x00, 0x04, 0x02, 0x0D, 0x00)
        val update = parseSingle(buildFeFrame(0x1517, payload), outerType = 0x31)
        val fpv = requireNotNull(update.fpvStatus)
        assertEquals(11, fpv.raw.size)
        assertEquals(0x5F, fpv.raw[2].toInt() and 0xFF)
    }

    @Test
    fun parseFlightRevLogFromFeWireKey() {
        val payload = ByteArray(503)
        payload[0x1D5] = 0xE8.toByte()
        payload[0x1D5 + 1] = 0x03
        payload[0x1D5 + 2] = 0xD0.toByte()
        payload[0x1D5 + 3] = 0x07
        payload[0x1D5 + 4] = 0xB8.toByte()
        payload[0x1D5 + 5] = 0x0B
        payload[0x1D5 + 6] = 0xA0.toByte()
        payload[0x1D5 + 7] = 0x0F
        payload[0x1EB] = 0xE8.toByte()
        payload[0x1EB + 1] = 0x03
        payload[0x1EB + 2] = 0xD0.toByte()
        payload[0x1EB + 3] = 0x07
        payload[0x1EB + 4] = 0xB8.toByte()
        payload[0x1EB + 5] = 0x0B
        payload[0x1EB + 6] = 0xA0.toByte()
        payload[0x1EB + 7] = 0x0F

        val update = parseSingle(buildFeFrame(0x0602, payload), outerType = 0x21)
        val log = requireNotNull(update.flightRevLog)
        assertEquals(listOf(1000, 2000, 3000, 4000), log.escRpm)
        assertEquals(1.0f, log.escCurrentA[0], 0.001f)
        assertEquals(4.0f, log.escCurrentA[3], 0.001f)
    }

    @Test
    fun parseRemoteIdReadFromMediaFrame() {
        val json = "{\"region_list\":[{\"region_code\":\"US\",\"registry_id\":\"REG123\",\"operator_id\":\"OP456\",\"self_id\":\"SN789\",\"rid_type\":2}]}"
        val payload = byteArrayOf(0x00) + json.toByteArray(Charsets.UTF_8)
        val update = parseSingle(
            WaypointProtocol.buildKFrameWithSub(0x1200, 0x73, payload),
            outerType = 0x15,
        )

        val remoteId = requireNotNull(update.remoteIdConfig)
        assertEquals(1, remoteId.entries.size)
        assertEquals("US", remoteId.entries[0].regionCode)
        assertEquals("REG123", remoteId.entries[0].registryId)
        assertEquals("OP456", remoteId.entries[0].operatorId)
        assertEquals("SN789", remoteId.entries[0].selfId)
        assertEquals(2, remoteId.entries[0].ridType)
    }

    @Test
    fun parseCameraRecordResultFromMediaFrame() {
        val update = parseSingle(
            buildFeFrame(0x0012, byteArrayOf(0x50, 0x00, 0x01)),
            outerType = 0x15,
        )

        assertEquals(true, update.cameraRecordState)
    }

    @Test
    fun parseCameraHeartbeatFromMediaFrame() {
        val payload = cameraHeartbeatPayload(
            workMode = 0,
            subMode = 0,
            active = true,
            operationCounter = 321,
            sdCardState = 2,
        )
        val update = parseSingle(
            buildFeFrame(0x0012, byteArrayOf(0xC0.toByte()) + payload),
            outerType = 0x15,
        )

        val camera = requireNotNull(update.cameraModeStatus)
        assertEquals(0, camera.workModeCode)
        assertEquals(0, camera.subModeCode)
        assertTrue(camera.active)
        assertEquals("recording", camera.captureStateLabel())
        assertEquals(321, camera.operationCounter)
        assertEquals(2, camera.sdCardStateCode)
    }

    @Test
    fun geoSnapshotDisplaysTofHeight() {
        val text = TelemetrySnapshotLite(
            gps = null,
            geo = GeoTelemetryLite(tofHeightM = 1.75),
            flightState = null,
            flightSettings = null,
            waypointHeadAck = null,
            waypointDataAck = null,
            waypointTaskAck = null,
            waypointProgress = null,
            lastUpdatedAtMs = 1L,
        ).toDisplayText()

        assertTrue(text.contains("TOF: 1.75 m"))
    }

    @Test
    fun missionOnlySnapshotStillDisplaysMissionText() {
        val text = TelemetrySnapshotLite(
            gps = null,
            flightState = null,
            flightSettings = null,
            waypointHeadAck = WaypointHeadAckLite(success = true, errorCode = 0),
            waypointDataAck = null,
            waypointTaskAck = null,
            waypointProgress = null,
            lastUpdatedAtMs = 1L,
        ).toDisplayText()

        assertFalse(text.contains("Waiting for local telemetry"))
        assertTrue(text.contains("Upload head ACK: ok"))
    }

    @Test
    fun remoteIdSnapshotDisplaysReadbackText() {
        val text = TelemetrySnapshotLite(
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
        ).toDisplayText()

        assertTrue(text.contains("Remote ID: US reg=REG123"))
        assertTrue(text.contains("RID IDs: operator=OP456 self=SN789"))
    }

    @Test
    fun cameraSnapshotDisplaysModeStatusText() {
        val text = TelemetrySnapshotLite(
            gps = null,
            flightState = null,
            flightSettings = null,
            waypointHeadAck = null,
            waypointDataAck = null,
            waypointTaskAck = null,
            waypointProgress = null,
            cameraModeStatus = CameraModeStatusLite(
                workModeCode = 0,
                subModeCode = 0,
                active = true,
            ),
            lastUpdatedAtMs = 1L,
        ).toDisplayText()

        assertTrue(text.contains("Camera: record sub=0 state=recording"))
    }

    @Test
    fun parseRcSticksRealInputMapsAxes() {
        val payload = rcStickPayload(
            leftUd = 200, leftLr = -300, rightUd = 1500,
            rightLr = -1500, leftWheel = 50, rightWheel = 0,
        )
        val update = parseSingle(buildFeFrame(0x1102, payload), outerType = 0x14)
        val sticks = update.rcSticks
        assertNotNull(sticks)
        assertEquals(200, sticks!!.leftUd)
        assertEquals(-300, sticks.leftLr)
        assertEquals(1500, sticks.rightUd)
        assertEquals(-1500, sticks.rightLr)
        assertEquals(50, sticks.leftWheel)
        assertEquals(0, sticks.rightWheel)
    }

    @Test
    fun parseRcSticksSuppressesNoSignalFrame() {
        // All-zero axes carry no real RC signal -> mirror stream.py has_signal() gate.
        val payload = rcStickPayload(0, 0, 0, 0, 0, 0)
        val updates = parseUpdates(buildFeFrame(0x1102, payload), outerType = 0x14)
        assertTrue("no-signal stick frame must not surface rcSticks",
            updates.all { it.rcSticks == null })
    }

    @Test
    fun parseRcSticksSuppressesSyntheticFrame() {
        // Firmware-synthetic frames pin every axis to 0/1000/-1000 (Mode 1, sticks
        // suppressed). These must not surface as real RC input. See stream.py:95.
        val payload = rcStickPayload(1000, 1000, 1000, -1000, 0, 1000)
        val updates = parseUpdates(buildFeFrame(0x1102, payload), outerType = 0x14)
        assertTrue("synthetic stick frame must not surface rcSticks",
            updates.all { it.rcSticks == null })
    }

    @Test
    fun parseGimbalStateFromSlinkFrame() {
        val payload = gimbalPayload(
            rollDeg = 12.34, pitchDeg = -5.0, yawDeg = 90.0,
            rollSpeed = 1.5f, pitchSpeed = -2.0f, yawSpeed = 3.0f, errorStatus = 0,
        )
        val update = parseSingle(buildSlinkFrame(0x020E, payload), outerType = 0x14)
        val gimbal = update.gimbal
        assertNotNull(gimbal)
        assertEquals(12.34, gimbal!!.roll, 0.01)
        assertEquals(-5.0, gimbal.pitch, 0.01)
        assertEquals(90.0, gimbal.yaw, 0.01)
        assertEquals(1.5f, gimbal.rollSpeed, 0.001f)
        assertEquals(-2.0f, gimbal.pitchSpeed, 0.001f)
        assertEquals(3.0f, gimbal.yawSpeed, 0.001f)
        assertEquals(0, gimbal.errorStatus)
    }

    @Test
    fun parseGimbalStateFromFeFrame() {
        val payload = gimbalPayload(
            rollDeg = 0.0, pitchDeg = -30.0, yawDeg = 0.0,
            rollSpeed = 0f, pitchSpeed = 0f, yawSpeed = 0f, errorStatus = 1,
        )
        val update = parseSingle(buildFeFrame(0x020E, payload), outerType = 0x14)
        val gimbal = update.gimbal
        assertNotNull(gimbal)
        assertEquals(-30.0, gimbal!!.pitch, 0.01)
        assertEquals(1, gimbal.errorStatus)
    }

    @Test
    fun parseFpvFreqParamsFromFeFrame() {
        val payload = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .put(0, 0x00)
            .putShort(1, 2455.toShort())
            .put(3, 0x04) // current_mcs raw => 2
            .putShort(4, 36.toShort()) // ap_snr => 0.0 dB
            .put(6, 20.toByte())
            .put(7, 0x02) // dual band
            .putShort(8, 512.toShort()) // tx2g => 0.0 dB
            .put(10, 11.toByte())
            .put(11, 12.toByte())
            .putShort(12, 1024.toShort()) // tx5g => ~3.01 dB
            .put(14, 13.toByte())
            .put(15, 14.toByte())
            .putShort(16, 2048.toShort()) // rx2g => ~6.02 dB
            .put(18, 15.toByte())
            .put(19, 16.toByte())
            .putShort(20, 512.toShort()) // rx5g => 0.0 dB
            .put(22, 17.toByte())
            .put(23, 18.toByte())
            .array()

        val update = parseSingle(buildFeFrame(0x1719, payload), outerType = 0x31)
        val fpv = requireNotNull(update.fpvFreqParams)
        assertEquals(0, fpv.result)
        assertEquals(2455, fpv.currentFreq)
        assertEquals(2, fpv.currentMcs)
        assertEquals(0.0, fpv.currentApSnrDb, 0.01)
        assertEquals("dual", fpv.availableBandLabel)
        assertEquals(0.0, fpv.tx2gChanSnrDb, 0.01)
        assertEquals(3.01, fpv.tx5gChanSnrDb, 0.02)
        assertEquals(6.02, fpv.rx2gChanSnrDb, 0.02)
        assertEquals(0.0, fpv.rx5gChanSnrDb, 0.01)
    }

    @Test
    fun parseFpvLinkDebugFromFeFrame() {
        val payload = ByteBuffer.allocate(45).order(ByteOrder.LITTLE_ENDIAN)
            .put(0, 0x00)
            .putShort(1, 111.toShort())
            .putShort(3, 222.toShort())
            .putShort(5, 333.toShort())
            .put(7, 4.toByte())
            .put(8, 5.toByte())
            .putShort(13, 444.toShort())
            .putShort(15, 555.toShort())
            .putShort(17, 666.toShort())
            .put(19, 6.toByte())
            .put(20, 7.toByte())
            .put(25, 0x01) // channel_count
            .put(37, 0x05) // mcs raw => 3
            .put(42, 0x01) // dev_rf_state
            .array().also {
                // mcsThroughput stored big-endian in the official parser tail.
                it[38] = 0x00
                it[39] = 0x01
                it[40] = 0xE2.toByte()
                it[41] = 0x40
                // videoRate stored big-endian.
                it[43] = 0x10
                it[44] = 0xE1.toByte()
            }

        val update = parseSingle(buildFeFrame(0x1717, payload), outerType = 0x31)
        val fpv = requireNotNull(update.fpvLinkDebug)
        assertTrue(fpv.isSuccess)
        assertEquals(111, fpv.remoterSnr)
        assertEquals(222, fpv.remoterLdpcErr)
        assertEquals(333, fpv.remoterLdpcNum)
        assertEquals(4, fpv.remoterGainA)
        assertEquals(5, fpv.remoterGainB)
        assertEquals(444, fpv.flightSnr)
        assertEquals(555, fpv.flightLdpcErr)
        assertEquals(666, fpv.flightLdpcNum)
        assertEquals(6, fpv.flightGainA)
        assertEquals(7, fpv.flightGainB)
        assertEquals(1, fpv.channelCount)
        assertEquals(3, fpv.mcs)
        assertEquals(123456, fpv.mcsThroughput)
        assertTrue(fpv.devRfState!!)
        assertEquals(4321, fpv.videoRate)
    }

    private fun gimbalPayload(
        rollDeg: Double, pitchDeg: Double, yawDeg: Double,
        rollSpeed: Float, pitchSpeed: Float, yawSpeed: Float, errorStatus: Int,
    ): ByteArray =
        ByteBuffer.allocate(23).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(0, Math.round(rollDeg * 100).toShort())
            .putShort(2, Math.round(pitchDeg * 100).toShort())
            .putShort(4, Math.round(yawDeg * 100).toShort())
            .putFloat(6, rollSpeed)
            .putFloat(10, pitchSpeed)
            .putFloat(14, yawSpeed)
            .putShort(18, errorStatus.toShort())
            .array()

    private fun rcStickPayload(
        leftUd: Int, leftLr: Int, rightUd: Int,
        rightLr: Int, leftWheel: Int, rightWheel: Int,
    ): ByteArray =
        ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(0, leftUd.toShort())
            .putShort(2, leftLr.toShort())
            .putShort(4, rightUd.toShort())
            .putShort(6, rightLr.toShort())
            .putShort(8, leftWheel.toShort())
            .putShort(10, rightWheel.toShort())
            .array()

    private fun cameraHeartbeatPayload(
        workMode: Int,
        subMode: Int,
        active: Boolean,
        operationCounter: Int,
        sdCardState: Int,
    ): ByteArray =
        ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
            .put(0, 0x00)
            .put(1, workMode.toByte())
            .put(2, subMode.toByte())
            .put(9, if (active) 1 else 0)
            .putShort(10, operationCounter.toShort())
            .put(12, sdCardState.toByte())
            .array()

    private fun parseUpdates(frame: ByteArray, outerType: Int): List<InnerFrameParser.PartialTelemetryUpdate> {
        val updates = mutableListOf<InnerFrameParser.PartialTelemetryUpdate>()
        InnerFrameParser.parse(outerType, frame) { updates += it }
        return updates
    }

    @Test
    fun parseCameraThermalFromFeFrame() {
        // AoA type 0x05, FE frame, msgId 0x0012 (BE), sub_type 0xCA.
        // Payload: ca 00 02 ec 01 ae 01
        //   state=2, camTemp=(0xEC-127)=109, camEnable=false, sensorTemp=(0xAE-127)=47, lowPower=true
        val payload = byteArrayOf(
            0xCA.toByte(), 0x00, 0x02,
            0xEC.toByte(), 0x01, 0xAE.toByte(), 0x01
        )
        val update = parseSingle(buildFeFrame(0x0012, payload), outerType = 0x05)
        val thermal = update.cameraThermal
        assertNotNull(thermal)
        assertEquals(2, thermal!!.stateCode)
        assertEquals(109, thermal.camTempC)
        assertFalse(thermal.isCameraEnable)
        assertEquals(47, thermal.sensorTempC)
        assertTrue(thermal.isLowPowerMode)
    }

    @Test
    fun parseRealCapturedCameraThermalFrame() {
        // Literal bytes from a real AoA 0x05 capture (aoa-raw-*.jsonl):
        //   fffe 0a00 0012 ca 00 02 e5 01 be 01 8b
        //     ff fe        header
        //     0a 00        LE length 10 (parser falls back to LE when BE=0x0a00 is invalid)
        //     00 12        msg_id (BE=0x0012=18)
        //     ca           sub_type
        //     00           flag
        //     02           state
        //     e5           camTemp = 0xE5 - 127 = 229 - 127 = 102C
        //     01           isCameraEnable (non-zero => disabled)
        //     be           sensorTemp = 0xBE - 127 = 190 - 127 = 63C
        //     01           isLowPowerMode (active)
        //     8b           XOR checksum (parser ignores trailing byte)
        val frame = byteArrayOf(
            0xFF.toByte(), 0xFE.toByte(), 0x0A, 0x00, 0x00, 0x12,
            0xCA.toByte(), 0x00, 0x02, 0xE5.toByte(), 0x01, 0xBE.toByte(), 0x01, 0x8B.toByte()
        )
        val update = parseSingle(frame, outerType = 0x05)
        val thermal = update.cameraThermal
        assertNotNull(thermal)
        assertEquals(2, thermal!!.stateCode)
        assertEquals(102, thermal.camTempC)
        assertFalse(thermal.isCameraEnable)
        assertEquals(63, thermal.sensorTempC)
        assertTrue(thermal.isLowPowerMode)
    }

    @Test
    fun parseCameraThermalNormalTemp() {
        // No low power: camTemp=45C, sensorTemp=35C, lowPower=false, camEnable=true
        val payload = byteArrayOf(
            0xCA.toByte(), 0x00, 0x00,
            (45 + 127).toByte(), 0x00, (35 + 127).toByte(), 0x00
        )
        val update = parseSingle(buildFeFrame(0x0012, payload), outerType = 0x05)
        val thermal = update.cameraThermal
        assertNotNull(thermal)
        assertEquals(45, thermal!!.camTempC)
        assertTrue(thermal.isCameraEnable)
        assertEquals(35, thermal.sensorTempC)
        assertFalse(thermal.isLowPowerMode)
    }

    private fun parseSingle(frame: ByteArray, outerType: Int): InnerFrameParser.PartialTelemetryUpdate {
        val updates = mutableListOf<InnerFrameParser.PartialTelemetryUpdate>()
        InnerFrameParser.parse(outerType, frame) { updates += it }
        assertTrue("expected at least one parsed update", updates.isNotEmpty())
        return updates.last()
    }

    private fun geoPayload(tofHeightM: Float): ByteArray =
        ByteBuffer.allocate(39).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(0, 0.0f)
            .putFloat(4, 0.0f)
            .putFloat(8, 0.0f)
            .putFloat(29, tofHeightM)
            .array()

    private fun buildSlinkFrame(cmd: Int, payload: ByteArray): ByteArray {
        val length = payload.size + 3
        val frame = ByteArray(2 + 2 + 2 + payload.size)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xFD.toByte()
        frame[2] = (length and 0xFF).toByte()
        frame[3] = ((length ushr 8) and 0xFF).toByte()
        frame[4] = (cmd and 0xFF).toByte()
        frame[5] = ((cmd ushr 8) and 0xFF).toByte()
        payload.copyInto(frame, 6)

        var checksum = 0
        for (i in 2 until frame.size) {
            checksum = checksum xor (frame[i].toInt() and 0xFF)
        }
        return frame + byteArrayOf(checksum.toByte())
    }

    private fun buildFeFrame(msgId: Int, payload: ByteArray): ByteArray {
        val length = payload.size + 3
        val frame = ByteArray(2 + 2 + 2 + payload.size)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xFE.toByte()
        frame[2] = ((length ushr 8) and 0xFF).toByte()
        frame[3] = (length and 0xFF).toByte()
        frame[4] = ((msgId ushr 8) and 0xFF).toByte()
        frame[5] = (msgId and 0xFF).toByte()
        payload.copyInto(frame, 6)

        var checksum = 0
        for (i in 2 until frame.size) {
            checksum = checksum xor (frame[i].toInt() and 0xFF)
        }
        return frame + byteArrayOf(checksum.toByte())
    }
}
