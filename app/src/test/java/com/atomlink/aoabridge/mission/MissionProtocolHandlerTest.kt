package com.atomlink.aoabridge.mission

import com.atomlink.aoabridge.telemetry.CameraModeStatusLite
import com.divpundir.mavlink.api.MavFrame
import com.divpundir.mavlink.api.MavMessage
import com.divpundir.mavlink.api.wrap
import com.divpundir.mavlink.definitions.common.CommandInt
import com.divpundir.mavlink.definitions.common.CommandLong
import com.divpundir.mavlink.definitions.common.MavMode
import com.divpundir.mavlink.definitions.common.SetMode
import com.divpundir.mavlink.definitions.common.MavCmd
import com.divpundir.mavlink.definitions.common.MavFrame as MissionFrameEnum
import com.divpundir.mavlink.definitions.common.MavMissionResult
import com.divpundir.mavlink.definitions.common.MavMissionType
import com.divpundir.mavlink.definitions.common.MavResult
import com.divpundir.mavlink.definitions.common.MavSeverity
import com.divpundir.mavlink.definitions.common.MissionClearAll
import com.divpundir.mavlink.definitions.common.MissionCount
import com.divpundir.mavlink.definitions.common.MissionItemInt
import com.divpundir.mavlink.definitions.common.MissionRequestInt
import com.divpundir.mavlink.definitions.common.MissionRequestList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class MissionProtocolHandlerTest {

    @Test
    fun uploadFlowRequestsItemsAcknowledgesAndStoresMission() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        assertEquals(listOf(0), responder.requestedSeqs)

        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertEquals(listOf(0, 1), responder.requestedSeqs)

        handler.onFrame(frame(missionItemInt(seq = 1, lat = 39.901, lng = 116.301)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        assertEquals(1, responder.missionAcks.size)
        assertEquals(MavMissionResult.MAV_MISSION_ACCEPTED, responder.missionAcks.single().result)
        assertEquals(1, uploader.uploadCalls.size)
        assertEquals(2, uploader.uploadCalls.single().items.size)

        handler.onFrame(frame(missionRequestList(), systemId = 255u, componentId = 190u), responder)
        assertEquals(1, responder.missionCounts.size)
        assertEquals(2, responder.missionCounts.single().count)

        handler.onFrame(frame(missionRequestInt(seq = 1), systemId = 255u, componentId = 190u), responder)
        assertEquals(1, responder.sentMissionItems.size)
        assertEquals(1, responder.sentMissionItems.single().item.seq)
        assertEquals(399010000, responder.sentMissionItems.single().item.x)
        assertEquals(1163010000, responder.sentMissionItems.single().item.y)
    }

    @Test
    fun missionUploadResponsesAreAddressedToGcsSourceForMissionPlanner() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2), systemId = 254u, componentId = 191u), responder)
        assertEquals(FakeResponder.MissionRequestCall(254u, 191u, 0, MavMissionType.MISSION), responder.missionRequests.single())

        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3), systemId = 254u, componentId = 191u), responder)
        assertEquals(FakeResponder.MissionRequestCall(254u, 191u, 1, MavMissionType.MISSION), responder.missionRequests.last())

        handler.onFrame(frame(missionItemInt(seq = 1, lat = 39.901, lng = 116.301), systemId = 254u, componentId = 191u), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)
        assertEquals(FakeResponder.MissionAckCall(254u, 191u, MavMissionResult.MAV_MISSION_ACCEPTED, MavMissionType.MISSION), responder.missionAcks.single())
    }

    @Test
    fun missionUploadRetriesMissingItemRequest() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)

        awaitCondition("missing seq 0 request retried") {
            responder.requestedSeqs.count { it == 0 } >= 2
        }
        assertTrue(responder.missionAcks.isEmpty())
    }

    @Test
    fun missionUploadItemRequestRetryStopsWhenItemArrives() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)

        awaitCondition("seq 1 requested after seq 0 arrives") {
            responder.requestedSeqs.contains(1)
        }
        Thread.sleep(600)
        assertEquals("seq 0 retry must stop after item arrives", 1, responder.requestedSeqs.count { it == 0 })
    }

    @Test
    fun missionUploadDelaysFinalAckAndKeepsQgcAliveUntilDroneUploadCompletes() {
        val uploader = SlowFakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(frame(missionItemInt(seq = 1, lat = 39.901, lng = 116.301)), responder)

        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        assertTrue("final MISSION_ACK must wait for Potensic upload", responder.missionAcks.isEmpty())
        awaitCondition("duplicate final item request keeps QGC mission transaction alive") {
            responder.requestedSeqs.count { it == 1 } >= 2
        }

        uploader.unblock()
        awaitCondition("final accepted MISSION_ACK after Potensic upload") {
            responder.missionAcks.any { it.result == MavMissionResult.MAV_MISSION_ACCEPTED }
        }
    }

    @Test
    fun missionUploadFailureSendsFinalErrorAck() {
        val uploader = FakeMissionUploader(uploadResult = false)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)

        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitCondition("final error MISSION_ACK after failed Potensic upload") {
            responder.missionAcks.any { it.result == MavMissionResult.MAV_MISSION_ERROR }
        }
    }

    @Test
    fun failedReplacementUploadDoesNotLeavePreviousMissionStartable() {
        val firstUploader = FakeMissionUploader(uploadResult = true, startResult = true)
        val secondUploader = FakeMissionUploader(uploadResult = false, startResult = true)
        var currentUploader: FakeMissionUploader = firstUploader
        val handler = MissionProtocolHandler(uploaderProvider = { currentUploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(firstUploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionRequestList(), systemId = 255u, componentId = 190u), responder)
        assertEquals(1, responder.missionCounts.last().count)

        currentUploader = secondUploader
        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.901, lng = 116.301)), responder)
        assertTrue(secondUploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ERROR)

        handler.onFrame(frame(missionRequestList(), systemId = 255u, componentId = 190u), responder)
        assertEquals(0, responder.missionCounts.last().count)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        awaitCommandAcks(responder, 1)
        assertEquals(MavResult.DENIED, responder.commandAcks.single().result)
        assertTrue(secondUploader.startCalls.isEmpty())
    }

    @Test
    fun invalidMissionIsRejectedBeforeUpload() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 0,
                    lat = 39.9,
                    lng = 116.3,
                    command = MissionNormalizer.MAV_CMD_NAV_RETURN_TO_LAUNCH,
                )
            ),
            responder,
        )

        assertEquals(1, responder.missionAcks.size)
        assertEquals(MavMissionResult.MAV_MISSION_ERROR, responder.missionAcks.single().result)
        assertTrue(uploader.uploadCalls.isEmpty())
    }

    @Test
    fun emptyFenceAndRallyUploadsAckImmediately() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 0, missionType = MavMissionType.FENCE)), responder)
        handler.onFrame(frame(missionCount(count = 0, missionType = MavMissionType.RALLY)), responder)

        assertEquals(2, responder.missionAcks.size)
        assertEquals(MavMissionResult.MAV_MISSION_ACCEPTED, responder.missionAcks[0].result)
        assertEquals(MavMissionType.FENCE, responder.missionAcks[0].missionType)
        assertEquals(MavMissionResult.MAV_MISSION_ACCEPTED, responder.missionAcks[1].result)
        assertEquals(MavMissionType.RALLY, responder.missionAcks[1].missionType)
        assertTrue(responder.requestedSeqs.isEmpty())
        assertTrue(uploader.uploadCalls.isEmpty())
    }

    @Test
    fun clearAllClearsStoredMissionAndStartUsesStoredMissionId() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        awaitCommandAcks(responder, 1)
        assertEquals(1, responder.commandAcks.size)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[0].result)
        assertEquals(1, uploader.startCalls.size)
        assertEquals(0, uploader.startCalls.single().second)

        handler.onFrame(frame(missionClearAll(), systemId = 255u, componentId = 190u), responder)
        assertEquals(2, responder.missionAcks.size)
        assertEquals(MavMissionResult.MAV_MISSION_ACCEPTED, responder.missionAcks.last().result)
        assertEquals(1, uploader.clearCalls)

        handler.onFrame(frame(missionRequestList(), systemId = 255u, componentId = 190u), responder)
        val finalCount = responder.missionCounts.last().count
        assertEquals(0, finalCount)
    }

    @Test
    fun hoverCaptureMissionStartClearsStaleIntervalTrigger() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_IMAGE_START_CAPTURE,
                    param3 = 1f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        awaitCommandAcks(responder, 1)

        assertEquals(1, uploader.disableCameraTriggerCalls)
        assertEquals(listOf("disable", "start"), uploader.events)
        assertEquals(1, uploader.startCalls.size)
    }

    @Test
    fun intervalTriggerMissionStartEnablesTriggerBeforeStart() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        uploader.autoConfirmMode = true
        uploader.autoConfirmActive = true
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL,
                    param1 = 3f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        awaitCommandAcks(responder, 1)

        assertEquals(listOf(3000), uploader.enableCameraTriggerCalls)
        assertEquals(0, uploader.disableCameraTriggerCalls)
        assertEquals(1, uploader.startPhotoIntervalCalls)
        assertEquals(listOf("enable:3000", "photo_start", "start"), uploader.events)
        assertEquals(1, uploader.startCalls.size)
    }

    @Test
    fun intervalTriggerMissionStartAbortsWhenPhotoToggleFails() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true, startPhotoIntervalResult = false)
        uploader.autoConfirmMode = true
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL,
                    param1 = 3f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        awaitCondition("photo interval start attempted") { uploader.startPhotoIntervalCalls == 1 }
        awaitCommandAcks(responder, 1)

        // Exactly one start trigger (0x51 is a start/stop toggle on the drone:
        // a retry would stop the interval it just started); the failed ACK
        // aborts and cleanup disables the trigger. No startMission call.
        assertEquals(listOf("enable:3000", "photo_start", "disable"), uploader.events)
        assertEquals(0, uploader.startCalls.size)
        assertEquals(1, uploader.disableCameraTriggerCalls)
    }

    @Test
    fun intervalTriggerMissionStartFailureStopsStartedInterval() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = false)
        uploader.autoConfirmMode = true
        uploader.autoConfirmActive = true
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL,
                    param1 = 3f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        awaitCondition("cleanup completed") { uploader.disableCameraTriggerCalls == 1 }

        assertEquals(listOf("enable:3000", "photo_start", "start", "disable"), uploader.events)
        assertEquals(1, uploader.disableCameraTriggerCalls)
    }

    @Test
    fun missionCompletionStopsStartedIntervalOnce() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        uploader.autoConfirmMode = true
        uploader.autoConfirmActive = true
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL,
                    param1 = 3f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        awaitCondition("interval started") { uploader.startPhotoIntervalCalls == 1 }

        handler.onMissionComplete()
        handler.onMissionComplete()

        assertEquals(1, uploader.startPhotoIntervalCalls)
        assertEquals(1, uploader.disableCameraTriggerCalls)
        assertEquals(listOf("enable:3000", "photo_start", "start", "disable"), uploader.events)
    }

    @Test
    fun pauseStopsStartedIntervalOnce() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true, lastWaypointIndex = 1)
        uploader.autoConfirmMode = true
        uploader.autoConfirmActive = true
        val paused = mutableListOf<Boolean>()
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            onMissionPaused = { paused += true },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL,
                    param1 = 3f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        awaitCondition("interval started") { uploader.startPhotoIntervalCalls == 1 }

        handler.onFrame(frame(doPauseContinueCommand(pause = 0), systemId = 255u, componentId = 190u), responder)

        assertEquals(1, uploader.stopCalls)
        assertEquals(1, uploader.startPhotoIntervalCalls)
        assertEquals(1, uploader.disableCameraTriggerCalls)
        assertEquals(1, paused.size)
        assertEquals(listOf("enable:3000", "photo_start", "start", "disable"), uploader.events)
    }

    // ── Hard-gated camera interval mission start ──────────────────────

    @Test
    fun triggerMissionWaitsForModeBeforeWaypointStart() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL,
                    param1 = 3f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)

        // Mode confirmation: should not start mission yet.
        awaitCondition("enable sent") { uploader.enableCameraTriggerCalls.isNotEmpty() }
        assertEquals(0, uploader.startCalls.size)
        uploader.postCameraHeartbeat(
            CameraModeStatusLite(
                workModeCode = WaypointProtocol.CAML_MODE_PHOTO,
                subModeCode = WaypointProtocol.CAML_SUB_LAPSE,
                active = false,
            )
        )

        // Single start trigger (no active gate): the single 0x51 start is
        // ACKed, so the mission starts immediately after mode confirmation.
        awaitCondition("photo_start sent") { uploader.startPhotoIntervalCalls == 1 }

        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        assertEquals(1, uploader.startCalls.size)
        assertEquals(1, uploader.startPhotoIntervalCalls)
    }

    @Test
    fun triggerMissionFailsWhenIntervalModeNotConfirmed() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        val statusTexts = Collections.synchronizedList(mutableListOf<Pair<MavSeverity, String>>())
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            cameraIntervalModeConfirmTimeoutMs = 100L,
            sendStatusText = { sev, text -> statusTexts += sev to text },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL,
                    param1 = 3f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        awaitCondition("disable cleanup") { uploader.disableCameraTriggerCalls == 1 }

        assertEquals(0, uploader.startCalls.size)
        assertEquals(1, uploader.disableCameraTriggerCalls)
        assertTrue(statusTexts.any { it.first == MavSeverity.CRITICAL && it.second.contains("mode not confirmed") })
    }

    @Test
    fun triggerMissionStartsWithoutActiveHeartbeat() {
        // 0x51 is a start/stop toggle; the bridge must not gate mission start
        // on an `active=true` heartbeat (those are sparse and transient) and
        // must never re-send the trigger.
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        uploader.autoConfirmMode = true
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL,
                    param1 = 3f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))

        assertEquals(1, uploader.startPhotoIntervalCalls)
        assertEquals(1, uploader.startCalls.size)
        assertEquals(0, uploader.disableCameraTriggerCalls)
    }

    @Test
    fun firstPhotoWatchdogFiresCriticalWhenCounterDoesNotAdvance() {
        // Interval starts successfully (mode confirmed, 0x51 enqueued) but
        // no photos are taken — operationCounter never advances. Watchdog
        // must emit CRITICAL STATUSTEXT and NOT re-send 0x51.
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        uploader.autoConfirmMode = true
        val statusTexts = Collections.synchronizedList(mutableListOf<Pair<MavSeverity, String>>())
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            cameraIntervalFirstPhotoTimeoutMs = 150L,
            sendStatusText = { sev, text -> statusTexts += sev to text },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL,
                    param1 = 3f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))

        awaitCondition("watchdog CRITICAL fired") {
            statusTexts.any { it.first == MavSeverity.CRITICAL && it.second.contains("Interval capture not producing photos") }
        }

        // Toggle-safety invariants: exactly one 0x51 send, never a disable,
        // mission NOT aborted (Option A).
        assertEquals(1, uploader.startPhotoIntervalCalls)
        assertEquals(1, uploader.startCalls.size)
        assertEquals(0, uploader.disableCameraTriggerCalls)
    }

    @Test
    fun firstPhotoWatchdogSilentWhenCounterAdvances() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        uploader.autoConfirmMode = true
        val statusTexts = Collections.synchronizedList(mutableListOf<Pair<MavSeverity, String>>())
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            cameraIntervalFirstPhotoTimeoutMs = 500L,
            sendStatusText = { sev, text -> statusTexts += sev to text },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL,
                    param1 = 3f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        awaitCondition("photo_start sent") { uploader.startPhotoIntervalCalls == 1 }

        // Advance operationCounter before the watchdog timeout.
        uploader.postCameraHeartbeat(
            CameraModeStatusLite(
                workModeCode = WaypointProtocol.CAML_MODE_PHOTO,
                subModeCode = WaypointProtocol.CAML_SUB_LAPSE,
                active = true,
                operationCounter = 1,
            )
        )

        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        // Wait past the watchdog window and confirm no CRITICAL fired.
        Thread.sleep(700L)
        assertFalse(statusTexts.any { it.first == MavSeverity.CRITICAL })
        assertEquals(0, uploader.disableCameraTriggerCalls)
        assertEquals(1, uploader.startPhotoIntervalCalls)
    }

    @Test
    fun firstPhotoWatchdogCancelledOnMissionComplete() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        uploader.autoConfirmMode = true
        val statusTexts = Collections.synchronizedList(mutableListOf<Pair<MavSeverity, String>>())
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            cameraIntervalFirstPhotoTimeoutMs = 300L,
            sendStatusText = { sev, text -> statusTexts += sev to text },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL,
                    param1 = 3f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))

        // Simulate mission completion before the watchdog timeout expires.
        handler.onMissionComplete()

        Thread.sleep(500L)
        assertFalse(
            "watchdog must not fire after mission complete",
            statusTexts.any { it.first == MavSeverity.CRITICAL && it.second.contains("not producing photos") },
        )
        assertEquals(1, uploader.startPhotoIntervalCalls)
    }

    @Test
    fun staleCameraHeartbeatDoesNotConfirmIntervalMode() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        // Pre-existing photo/lapse status before baseline.
        uploader.postCameraHeartbeat(
            CameraModeStatusLite(
                workModeCode = WaypointProtocol.CAML_MODE_PHOTO,
                subModeCode = WaypointProtocol.CAML_SUB_LAPSE,
                active = false,
            )
        )
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            cameraIntervalModeConfirmTimeoutMs = 100L,
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_INTERVAL,
                    param1 = 3f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        // No fresh heartbeat posted after baseline — must time out.
        awaitCondition("disable cleanup") { uploader.disableCameraTriggerCalls == 1 }
        assertEquals(0, uploader.startCalls.size)
    }

    @Test
    fun nonTriggerMissionPathUnchanged() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.901,
                    lng = 116.301,
                    command = MissionNormalizer.MAV_CMD_IMAGE_START_CAPTURE,
                    param3 = 1f,
                )
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))

        assertEquals(0, uploader.enableCameraTriggerCalls.size)
        assertEquals(1, uploader.disableCameraTriggerCalls)
        assertEquals(1, uploader.startCalls.size)
    }

    @Test
    fun missionStartFailureReturnsFinalFailedAck() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = false)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        awaitCommandAcks(responder, 1)
        assertEquals(1, responder.commandAcks.size)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[0].result)
    }

    @Test
    fun doSetModeGuidedAndAutoAreHandledLikeQgcExpects() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        val modeOverrides = mutableListOf<Pair<UInt?, Long>>()
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            onCustomModeOverride = { customMode, durationMs ->
                modeOverrides += customMode to durationMs
            },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(doSetModeCommand(customMode = 4), systemId = 255u, componentId = 190u), responder)
        assertEquals(1, responder.commandAcks.size)
        assertEquals(MavCmd.DO_SET_MODE, responder.commandAcks[0].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[0].result)

        handler.onFrame(frame(doSetModeCommand(customMode = 3), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        awaitCommandAcks(responder, 2)
        assertEquals(2, responder.commandAcks.size)
        assertEquals(MavCmd.DO_SET_MODE, responder.commandAcks[1].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[1].result)
        assertEquals(listOf(4u to 5_000L, 3u to 10_000L), modeOverrides)
        assertEquals(1, uploader.startCalls.size)
        assertEquals(0, uploader.startCalls.single().second)
    }

    @Test
    fun doSetModeLandAndRtlDispatchFlightCommands() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val modeOverrides = mutableListOf<Pair<UInt?, Long>>()
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            onCustomModeOverride = { customMode, durationMs ->
                modeOverrides += customMode to durationMs
            },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(doSetModeCommand(customMode = 9), systemId = 255u, componentId = 190u), responder)
        handler.onFrame(frame(doSetModeCommand(customMode = 6), systemId = 255u, componentId = 190u), responder)
        // QGC/ArduCopter maps Smart RTL to custom_mode=21. custom_mode=20 is GUIDED_NOGPS.
        handler.onFrame(frame(doSetModeCommand(customMode = 21), systemId = 255u, componentId = 190u), responder)
        handler.onFrame(frame(doSetModeCommand(customMode = 20), systemId = 255u, componentId = 190u), responder)

        assertEquals(4, responder.commandAcks.size)
        assertEquals(MavCmd.DO_SET_MODE, responder.commandAcks[0].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[0].result)
        assertEquals(MavCmd.DO_SET_MODE, responder.commandAcks[1].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[1].result)
        assertEquals(MavCmd.DO_SET_MODE, responder.commandAcks[2].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[2].result)
        assertEquals(MavCmd.DO_SET_MODE, responder.commandAcks[3].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[3].result)
        assertEquals(1, uploader.landCalls)
        assertEquals(2, uploader.returnToHomeCalls)
        assertEquals(listOf(null to 0L, null to 0L, null to 0L), modeOverrides)
    }

    @Test
    fun armDisarmAreAcknowledgedAndDriveArmedOverride() {
        val armedOverrides = mutableListOf<Pair<Boolean?, Long>>()
        val handler = MissionProtocolHandler(
            uploaderProvider = { null },
            onArmedOverride = { armed, durationMs ->
                armedOverrides += armed to durationMs
            },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(armDisarmCommand(arm = true), systemId = 255u, componentId = 190u), responder)
        handler.onFrame(frame(armDisarmCommand(arm = false), systemId = 255u, componentId = 190u), responder)

        assertEquals(2, responder.commandAcks.size)
        assertEquals(MavCmd.COMPONENT_ARM_DISARM, responder.commandAcks[0].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[0].result)
        assertEquals(MavCmd.COMPONENT_ARM_DISARM, responder.commandAcks[1].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[1].result)
        assertEquals(listOf(true to 30_000L, false to 10_000L), armedOverrides)
    }

    @Test
    fun navTakeoffLandAndRtlAreAcknowledgedAndSentToUploader() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(navTakeoffCommand(), systemId = 255u, componentId = 190u), responder)
        handler.onFrame(frame(navLandCommand(), systemId = 255u, componentId = 190u), responder)
        handler.onFrame(frame(navReturnToLaunchCommand(), systemId = 255u, componentId = 190u), responder)

        assertEquals(3, responder.commandAcks.size)
        assertEquals(MavCmd.NAV_TAKEOFF, responder.commandAcks[0].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[0].result)
        assertEquals(MavCmd.NAV_LAND, responder.commandAcks[1].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[1].result)
        assertEquals(MavCmd.NAV_RETURN_TO_LAUNCH, responder.commandAcks[2].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[2].result)
        assertEquals(1, uploader.takeoffCalls)
        assertEquals(1, uploader.landCalls)
        assertEquals(1, uploader.returnToHomeCalls)
    }

    @Test
    fun preflightCalibrationIsAcknowledgedAsNoOp() {
        val handler = MissionProtocolHandler(uploaderProvider = { FakeMissionUploader(uploadResult = true) })
        val responder = FakeResponder()

        handler.onFrame(frame(preflightCalibrationCommand(), systemId = 255u, componentId = 190u), responder)

        assertEquals(1, responder.commandAcks.size)
        assertEquals(MavCmd.PREFLIGHT_CALIBRATION, responder.commandAcks[0].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[0].result)
    }

    @Test
    fun legacySetModeMsgRoutesThroughDoSetModePath() {
        // Legacy SET_MODE (msg 11) custom_mode must reach the same mode handler as
        // DO_SET_MODE. GUIDED (4) triggers the temporary custom-mode override.
        val modeOverrides = mutableListOf<Pair<UInt?, Long>>()
        val handler = MissionProtocolHandler(
            uploaderProvider = { FakeMissionUploader(uploadResult = true) },
            onCustomModeOverride = { customMode, durationMs -> modeOverrides += customMode to durationMs },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(setModeMsg(customMode = 4), systemId = 255u, componentId = 190u), responder)

        assertEquals(1, responder.commandAcks.size)
        assertEquals(MavCmd.DO_SET_MODE, responder.commandAcks[0].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[0].result)
        assertEquals(listOf(4u to 5_000L), modeOverrides)
    }

    @Test
    fun commandIntRoutesThroughSameDispatchAsCommandLong() {
        // Python oracle: _handle_command_int delegates to _handle_command_long.
        // COMMAND_INT must reach the same flight/mission handlers as COMMAND_LONG.
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(navTakeoffCommandInt(), systemId = 255u, componentId = 190u), responder)
        handler.onFrame(frame(armDisarmCommandInt(arm = true), systemId = 255u, componentId = 190u), responder)

        assertEquals(2, responder.commandAcks.size)
        assertEquals(MavCmd.NAV_TAKEOFF, responder.commandAcks[0].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[0].result)
        assertEquals(MavCmd.COMPONENT_ARM_DISARM, responder.commandAcks[1].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[1].result)
        assertEquals(1, uploader.takeoffCalls)
    }

    @Test
    fun uploadUsesResolvedWpnavSpeedForUploader() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            defaultCruiseSpeedMsProvider = { 7.5 },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))

        assertEquals(1, uploader.uploadCalls.size)
        assertEquals(7.5, uploader.uploadCalls.single().cliSpeedMs, 0.0001)
    }

    // ── DO_SET_MISSION_CURRENT tests ──────────────────────────────────────

    @Test
    fun doSetMissionCurrentWithoutResetIsNoOpAck() {
        val handler = MissionProtocolHandler(uploaderProvider = { FakeMissionUploader(uploadResult = true) })
        val responder = FakeResponder()

        handler.onFrame(frame(doSetMissionCurrentCommand(wpIndex = 5, reset = 0), systemId = 255u, componentId = 190u), responder)

        assertEquals(1, responder.commandAcks.size)
        assertEquals(MavCmd.DO_SET_MISSION_CURRENT, responder.commandAcks[0].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[0].result)
    }

    @Test
    fun doSetMissionCurrentWithResetRoutesThroughPausePath() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val paused = mutableListOf<Boolean>()
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            onMissionPaused = { paused += true },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(doSetMissionCurrentCommand(wpIndex = 3, reset = 1), systemId = 255u, componentId = 190u), responder)

        assertEquals(1, responder.commandAcks.size)
        assertEquals(MavCmd.DO_SET_MISSION_CURRENT, responder.commandAcks[0].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[0].result)
        assertEquals(1, paused.size)
        // No stored mission trigger config → no single-shot reset frame
        // (mirrors Python _reset_camera_trigger guard).
        assertEquals(0, uploader.disableCameraTriggerCalls)
    }

    // ── DO_PAUSE_CONTINUE tests ──────────────────────────────────────────

    @Test
    fun pauseContinuePauseStopsMissionAndStoresResumeIndex() {
        val uploader = FakeMissionUploader(uploadResult = true, lastWaypointIndex = 7)
        val paused = mutableListOf<Boolean>()
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            onMissionPaused = { paused += true },
        )
        val responder = FakeResponder()

        // Upload and store a mission with a camera trigger first, so the
        // pause path is expected to reset the camera to single-shot.
        handler.onFrame(frame(missionCount(count = 2)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        handler.onFrame(
            frame(
                missionItemInt(
                    seq = 1,
                    lat = 39.9,
                    lng = 116.3,
                    command = MissionNormalizer.MAV_CMD_DO_SET_CAM_TRIGG_DIST,
                    param1 = 10f,
                ),
            ),
            responder,
        )
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        // Pause
        handler.onFrame(frame(doPauseContinueCommand(pause = 0), systemId = 255u, componentId = 190u), responder)

        assertEquals(1, responder.commandAcks.size)
        assertEquals(MavCmd.DO_PAUSE_CONTINUE, responder.commandAcks[0].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[0].result)
        assertEquals(1, paused.size)
        assertEquals(1, uploader.stopCalls)
        assertEquals(1, uploader.disableCameraTriggerCalls)
    }

    @Test
    fun pauseContinueResumeStartsMissionAtStoredResumeIndex() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true, lastWaypointIndex = 5)
        val paused = mutableListOf<Boolean>()
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            onMissionPaused = { paused += true },
            armedStateProvider = { true },
        )
        val responder = FakeResponder()

        // Upload and store a mission
        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        // Pause (saves resume index = 5)
        handler.onFrame(frame(doPauseContinueCommand(pause = 0), systemId = 255u, componentId = 190u), responder)

        // Resume
        handler.onFrame(frame(doPauseContinueCommand(pause = 1), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        awaitCommandAcks(responder, 2)

        assertEquals(2, responder.commandAcks.size)
        assertEquals(MavCmd.DO_PAUSE_CONTINUE, responder.commandAcks[1].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[1].result)
        assertEquals(1, uploader.startCalls.size)
        assertEquals(5, uploader.startCalls.single().second) // resumed from saved index
    }

    @Test
    fun pauseContinueResumeRejectedWhenUploadInProgress() {
        val uploader = SlowFakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        // Upload a mission (count + item triggers upload thread)
        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)

        // Wait for upload thread to start (uploadInProgress = true)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))

        // Resume while upload is in progress → rejected
        handler.onFrame(frame(doPauseContinueCommand(pause = 1), systemId = 255u, componentId = 190u), responder)

        assertEquals(1, responder.commandAcks.size)
        assertEquals(MavCmd.DO_PAUSE_CONTINUE, responder.commandAcks[0].command)
        assertEquals(MavResult.TEMPORARILY_REJECTED, responder.commandAcks[0].result)

        // Unblock the upload
        uploader.unblock()
    }

    @Test
    fun pauseContinueResumeRejectedWithoutStoredMission() {
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            armedStateProvider = { true },
        )
        val responder = FakeResponder()

        // No mission uploaded yet
        handler.onFrame(frame(doPauseContinueCommand(pause = 1), systemId = 255u, componentId = 190u), responder)

        assertEquals(1, responder.commandAcks.size)
        assertEquals(MavCmd.DO_PAUSE_CONTINUE, responder.commandAcks[0].command)
        assertEquals(MavResult.DENIED, responder.commandAcks[0].result)
    }

    @Test
    fun pauseContinueResumeRejectedWhenDisarmed() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            armedStateProvider = { false },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(doPauseContinueCommand(pause = 1), systemId = 255u, componentId = 190u), responder)

        assertEquals(1, responder.commandAcks.size)
        assertEquals(MavCmd.DO_PAUSE_CONTINUE, responder.commandAcks[0].command)
        assertEquals(MavResult.DENIED, responder.commandAcks[0].result)
        assertEquals(0, uploader.startCalls.size)
        assertEquals(1, responder.statusTexts.size)
        assertEquals(MavSeverity.WARNING, responder.statusTexts[0].severity)
        assertTrue(responder.statusTexts[0].text.contains("not armed"))
    }

    @Test
    fun pauseContinueResumeRejectedWhenTelemetryAbsent() {
        // Null (no telemetry) is treated as not armed — fail-safe, mirrors
        // Python's `not (vstate and vstate.armed)` rejection.
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true)
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            armedStateProvider = { null },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(doPauseContinueCommand(pause = 1), systemId = 255u, componentId = 190u), responder)

        assertEquals(1, responder.commandAcks.size)
        assertEquals(MavCmd.DO_PAUSE_CONTINUE, responder.commandAcks[0].command)
        assertEquals(MavResult.DENIED, responder.commandAcks[0].result)
        assertEquals(0, uploader.startCalls.size)
        assertEquals(1, responder.statusTexts.size)
    }

    @Test
    fun pauseContinuePauseWithNoMissionIsAccepted() {
        // Mirrors Python: pause with no active mission still ACKs accepted (no-op)
        val uploader = FakeMissionUploader(uploadResult = true)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(doPauseContinueCommand(pause = 0), systemId = 255u, componentId = 190u), responder)

        assertEquals(1, responder.commandAcks.size)
        assertEquals(MavCmd.DO_PAUSE_CONTINUE, responder.commandAcks[0].command)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[0].result)
        assertEquals(0, uploader.stopCalls) // no mission to stop
    }

    @Test
    fun pauseContinueResumeRejectedWithUnavailableUploaderPreservesStoredResumeIndex() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true, lastWaypointIndex = 5)
        var activeUploader: MissionUploader? = uploader
        val handler = MissionProtocolHandler(
            uploaderProvider = { activeUploader },
            armedStateProvider = { true },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(doPauseContinueCommand(pause = 0), systemId = 255u, componentId = 190u), responder)

        activeUploader = null
        handler.onFrame(frame(doPauseContinueCommand(pause = 1), systemId = 255u, componentId = 190u), responder)

        activeUploader = uploader
        handler.onFrame(frame(doPauseContinueCommand(pause = 1), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))
        awaitCommandAcks(responder, 3)

        assertEquals(MavResult.DENIED, responder.commandAcks[1].result)
        assertEquals(MavResult.ACCEPTED, responder.commandAcks[2].result)
        assertEquals(1, uploader.startCalls.size)
        assertEquals(5, uploader.startCalls.single().second)
    }

    @Test
    fun newUploadClearsStalePausedResumeIndex() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true, lastWaypointIndex = 7)
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            armedStateProvider = { true },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(doPauseContinueCommand(pause = 0), systemId = 255u, componentId = 190u), responder)

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 40.0, lng = 116.4)), responder)
        awaitCondition("second upload completes") { uploader.uploadCalls.size >= 2 }
        awaitCondition("second upload accepted") { responder.missionAcks.count { it.result == MavMissionResult.MAV_MISSION_ACCEPTED } >= 2 }

        handler.onFrame(frame(doPauseContinueCommand(pause = 1), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))

        assertEquals(1, uploader.startCalls.size)
        assertEquals(0, uploader.startCalls.single().second)
    }

    @Test
    fun missionStartClearsPausedResumeState() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = false, lastWaypointIndex = 5)
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            armedStateProvider = { true },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(doPauseContinueCommand(pause = 0), systemId = 255u, componentId = 190u), responder)
        handler.onFrame(frame(missionStartCommand(startIndex = 0), systemId = 255u, componentId = 190u), responder)
        awaitCondition("mission start recorded") { uploader.startCalls.size >= 1 }
        Thread.sleep(20)

        handler.onFrame(frame(doPauseContinueCommand(pause = 1), systemId = 255u, componentId = 190u), responder)
        awaitCondition("resume start recorded") { uploader.startCalls.size >= 2 }

        assertEquals(2, uploader.startCalls.size)
        assertEquals(0, uploader.startCalls[0].second)
        assertEquals(0, uploader.startCalls[1].second)
    }

    @Test
    fun doSetModeAutoClearsPausedResumeState() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = false, lastWaypointIndex = 6)
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            armedStateProvider = { true },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(doPauseContinueCommand(pause = 0), systemId = 255u, componentId = 190u), responder)
        handler.onFrame(frame(doSetModeCommand(customMode = 3), systemId = 255u, componentId = 190u), responder)
        awaitCondition("AUTO start recorded") { uploader.startCalls.size >= 1 }
        Thread.sleep(20)

        handler.onFrame(frame(doPauseContinueCommand(pause = 1), systemId = 255u, componentId = 190u), responder)
        awaitCondition("resume after AUTO recorded") { uploader.startCalls.size >= 2 }

        assertEquals(2, uploader.startCalls.size)
        assertEquals(0, uploader.startCalls[0].second)
        assertEquals(0, uploader.startCalls[1].second)
    }

    @Test
    fun pauseWithNoMissionDoesNotPoisonLaterResumeIndex() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true, lastWaypointIndex = 9)
        val handler = MissionProtocolHandler(
            uploaderProvider = { uploader },
            armedStateProvider = { true },
        )
        val responder = FakeResponder()

        handler.onFrame(frame(doPauseContinueCommand(pause = 0), systemId = 255u, componentId = 190u), responder)

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))
        awaitMissionAck(responder, MavMissionResult.MAV_MISSION_ACCEPTED)

        handler.onFrame(frame(doPauseContinueCommand(pause = 1), systemId = 255u, componentId = 190u), responder)
        assertTrue(uploader.startLatch.await(2, TimeUnit.SECONDS))

        assertEquals(1, uploader.startCalls.size)
        assertEquals(0, uploader.startCalls.single().second)
    }

    @Test
    fun clearAllAfterPauseClearsStoredResumeState() {
        val uploader = FakeMissionUploader(uploadResult = true, startResult = true, lastWaypointIndex = 6)
        val handler = MissionProtocolHandler(uploaderProvider = { uploader })
        val responder = FakeResponder()

        handler.onFrame(frame(missionCount(count = 1)), responder)
        handler.onFrame(frame(missionItemInt(seq = 0, lat = 39.9, lng = 116.3)), responder)
        assertTrue(uploader.uploadLatch.await(2, TimeUnit.SECONDS))

        handler.onFrame(frame(doPauseContinueCommand(pause = 0), systemId = 255u, componentId = 190u), responder)
        handler.onFrame(frame(missionClearAll()), responder)
        handler.onFrame(frame(doPauseContinueCommand(pause = 1), systemId = 255u, componentId = 190u), responder)

        awaitCommandAcks(responder, 2)
        assertEquals(MavResult.DENIED, responder.commandAcks.last().result)
        assertEquals(0, uploader.startCalls.size)
    }

    private fun missionCount(count: Int, missionType: MavMissionType = MavMissionType.MISSION): MissionCount = MissionCount {
        targetSystem = 1u
        targetComponent = 1u
        this.count = count.toUShort()
        this.missionType = missionType.wrap()
        opaqueId = 0u
    }

    private fun missionItemInt(
        seq: Int,
        lat: Double,
        lng: Double,
        alt: Double = 50.0,
        command: Int = MissionNormalizer.MAV_CMD_NAV_WAYPOINT,
        param1: Float = 0f,
        param2: Float = 0f,
        param3: Float = 0f,
        param4: Float = 0f,
    ): MissionItemInt = MissionItemInt {
        targetSystem = 1u
        targetComponent = 1u
        this.seq = seq.toUShort()
        frame = MissionFrameEnum.GLOBAL_RELATIVE_ALT_INT.wrap()
        this.command = commandEnum(command)
        current = if (seq == 0) 1u else 0u
        autocontinue = 1u
        this.param1 = param1
        this.param2 = param2
        this.param3 = param3
        this.param4 = param4
        x = (lat * 1e7).toInt()
        y = (lng * 1e7).toInt()
        z = alt.toFloat()
        missionType = MavMissionType.MISSION.wrap()
    }

    private fun missionRequestList(): MissionRequestList = MissionRequestList {
        targetSystem = 1u
        targetComponent = 1u
        missionType = MavMissionType.MISSION.wrap()
    }

    private fun missionRequestInt(seq: Int): MissionRequestInt = MissionRequestInt {
        targetSystem = 1u
        targetComponent = 1u
        this.seq = seq.toUShort()
        missionType = MavMissionType.MISSION.wrap()
    }

    private fun missionClearAll(): MissionClearAll = MissionClearAll {
        targetSystem = 1u
        targetComponent = 1u
        missionType = MavMissionType.MISSION.wrap()
    }

    private fun missionStartCommand(startIndex: Int): CommandLong = CommandLong {
        targetSystem = 1u
        targetComponent = 1u
        command = MavCmd.MISSION_START.wrap()
        confirmation = 0u
        param1 = startIndex.toFloat()
        param2 = 0f
        param3 = 0f
        param4 = 0f
        param5 = 0f
        param6 = 0f
        param7 = 0f
    }

    private fun doSetModeCommand(customMode: Int): CommandLong = CommandLong {
        targetSystem = 1u
        targetComponent = 1u
        command = MavCmd.DO_SET_MODE.wrap()
        confirmation = 0u
        param1 = 1f
        param2 = customMode.toFloat()
        param3 = 0f
        param4 = 0f
        param5 = 0f
        param6 = 0f
        param7 = 0f
    }

    private fun armDisarmCommand(arm: Boolean): CommandLong = CommandLong {
        targetSystem = 1u
        targetComponent = 1u
        command = MavCmd.COMPONENT_ARM_DISARM.wrap()
        confirmation = 0u
        param1 = if (arm) 1f else 0f
        param2 = 0f
        param3 = 0f
        param4 = 0f
        param5 = 0f
        param6 = 0f
        param7 = 0f
    }

    private fun navTakeoffCommand(): CommandLong = CommandLong {
        targetSystem = 1u
        targetComponent = 1u
        command = MavCmd.NAV_TAKEOFF.wrap()
        confirmation = 0u
        param1 = 0f
        param2 = 0f
        param3 = 0f
        param4 = 0f
        param5 = 0f
        param6 = 0f
        param7 = 3.048f
    }

    private fun navLandCommand(): CommandLong = CommandLong {
        targetSystem = 1u
        targetComponent = 1u
        command = MavCmd.NAV_LAND.wrap()
        confirmation = 0u
        param1 = 0f
        param2 = 0f
        param3 = 0f
        param4 = 0f
        param5 = 0f
        param6 = 0f
        param7 = 0f
    }

    private fun navReturnToLaunchCommand(): CommandLong = CommandLong {
        targetSystem = 1u
        targetComponent = 1u
        command = MavCmd.NAV_RETURN_TO_LAUNCH.wrap()
        confirmation = 0u
        param1 = 0f
        param2 = 0f
        param3 = 0f
        param4 = 0f
        param5 = 0f
        param6 = 0f
        param7 = 0f
    }

    private fun preflightCalibrationCommand(): CommandLong = CommandLong {
        targetSystem = 1u
        targetComponent = 1u
        command = MavCmd.PREFLIGHT_CALIBRATION.wrap()
        confirmation = 0u
        param1 = 0f
        param2 = 0f
        param3 = 0f
        param4 = 0f
        param5 = 0f
        param6 = 0f
        param7 = 0f
    }

    private fun setModeMsg(customMode: Int): SetMode = SetMode {
        targetSystem = 1u
        baseMode = MavMode.AUTO_ARMED.wrap()
        this.customMode = customMode.toUInt()
    }

    private fun navTakeoffCommandInt(): CommandInt = CommandInt {
        targetSystem = 1u
        targetComponent = 1u
        command = MavCmd.NAV_TAKEOFF.wrap()
        current = 0u
        autocontinue = 0u
        param1 = 0f
        param2 = 0f
        param3 = 0f
        param4 = 0f
        // COMMAND_INT replaces param5/6/7 with x/y/z; handlers must not read them.
        x = 399_000_000
        y = 1_163_000_000
        z = 3.048f
    }

    private fun armDisarmCommandInt(arm: Boolean): CommandInt = CommandInt {
        targetSystem = 1u
        targetComponent = 1u
        command = MavCmd.COMPONENT_ARM_DISARM.wrap()
        current = 0u
        autocontinue = 0u
        param1 = if (arm) 1f else 0f
        param2 = 0f
        param3 = 0f
        param4 = 0f
        x = 0
        y = 0
        z = 0f
    }

    private fun doSetMissionCurrentCommand(wpIndex: Int, reset: Int = 0): CommandLong = CommandLong {
        targetSystem = 1u
        targetComponent = 1u
        command = MavCmd.DO_SET_MISSION_CURRENT.wrap()
        confirmation = 0u
        param1 = wpIndex.toFloat()
        param2 = reset.toFloat()
        param3 = 0f
        param4 = 0f
        param5 = 0f
        param6 = 0f
        param7 = 0f
    }

    private fun doPauseContinueCommand(pause: Int): CommandLong = CommandLong {
        targetSystem = 1u
        targetComponent = 1u
        command = MavCmd.DO_PAUSE_CONTINUE.wrap()
        confirmation = 0u
        param1 = pause.toFloat()
        param2 = 0f
        param3 = 0f
        param4 = 0f
        param5 = 0f
        param6 = 0f
        param7 = 0f
    }

    private fun frame(
        message: MavMessage<*>,
        systemId: UByte = 255u,
        componentId: UByte = 190u,
    ): MavFrame<MavMessage<*>> = FakeFrame(
        sequence = 1u,
        systemId = systemId,
        componentId = componentId,
        message = message,
        checksum = 0u,
    )

    private fun commandEnum(value: Int) =
        MavCmd.entries.firstOrNull { it.value == value.toUInt() }?.wrap() ?: error("Missing MavCmd enum for $value")

    private data class FakeFrame<T>(
        override val sequence: UByte,
        override val systemId: UByte,
        override val componentId: UByte,
        override val message: T,
        override val checksum: UShort,
    ) : MavFrame<T>

    private class FakeMissionUploader(
        private val uploadResult: Boolean,
        private val startResult: Boolean = true,
        private val lastWaypointIndex: Int? = null,
        private val startPhotoIntervalResult: Boolean = true,
    ) : MissionUploader {
        data class UploadCall(val items: List<MissionItemIntLite>, val missionId: Long?, val cliSpeedMs: Double)

        override var lastError: String? = null
        val uploadCalls = mutableListOf<UploadCall>()
        val startCalls = mutableListOf<Pair<Long, Int>>()
        var takeoffCalls = 0
        var landCalls = 0
        var returnToHomeCalls = 0
        var stopCalls = 0
        var clearCalls = 0
        var disableCameraTriggerCalls = 0
        var startPhotoIntervalCalls = 0
        val enableCameraTriggerCalls = mutableListOf<Int>()
        val events = Collections.synchronizedList(mutableListOf<String>())
        val uploadLatch = CountDownLatch(1)
        val startLatch = CountDownLatch(1)

        // Camera-mode heartbeat scripting.
        private val camLock = ReentrantLock()
        private val camChanged = camLock.newCondition()
        private var camVersion = 0L
        private var camStatus: CameraModeStatusLite? = null
        /**
         * Optionally auto-confirm the next enable/start by posting a matching
         * heartbeat when the corresponding TX method is called. Used by tests
         * that just want the happy path without manual posting.
                 */
        var autoConfirmMode: Boolean = false
        var autoConfirmActive: Boolean = false

        /**
         * Post a fresh camera heartbeat from the test thread. Bumps the
         * version and wakes any waiter in [waitForCameraModeAfter].
         */
        fun postCameraHeartbeat(status: CameraModeStatusLite) {
            camLock.withLock {
                camStatus = status
                camVersion += 1
                camChanged.signalAll()
            }
        }

        override fun upload(
            missionItems: List<MissionItemIntLite>,
            missionId: Long?,
            finishAction: Int,
            lostAction: Int,
            cliSpeedMs: Double,
        ): Boolean {
            uploadCalls += UploadCall(missionItems, missionId, cliSpeedMs)
            if (!uploadResult) {
                lastError = "upload failed"
            }
            uploadLatch.countDown()
            return uploadResult
        }

        override fun startMission(taskId: Long, startIndex: Int): Boolean {
            events += "start"
            startCalls += taskId to startIndex
            if (!startResult) {
                lastError = "start failed"
            }
            startLatch.countDown()
            return startResult
        }

        override fun takeoff(): Boolean {
            takeoffCalls += 1
            return true
        }

        override fun land(): Boolean {
            landCalls += 1
            return true
        }

        override fun returnToHome(): Boolean {
            returnToHomeCalls += 1
            return true
        }

        override fun stopMission(taskId: Long): Boolean {
            stopCalls += 1
            return true
        }

        override fun clearMission(): Boolean {
            clearCalls += 1
            return true
        }

        override fun enableCameraTrigger(intervalMs: Int): Boolean {
            events += "enable:$intervalMs"
            enableCameraTriggerCalls += intervalMs
            if (autoConfirmMode) {
                postCameraHeartbeat(
                    CameraModeStatusLite(
                        workModeCode = WaypointProtocol.CAML_MODE_PHOTO,
                        subModeCode = WaypointProtocol.CAML_SUB_LAPSE,
                        active = false,
                    )
                )
            }
            return true
        }

        override fun disableCameraTrigger(): Boolean {
            events += "disable"
            disableCameraTriggerCalls += 1
            return true
        }

        override fun takePhoto(): Boolean = true

        override fun startPhotoIntervalCapture(): Boolean {
            events += "photo_start"
            startPhotoIntervalCalls += 1
            if (!startPhotoIntervalResult) {
                lastError = "photo interval start failed"
            }
            if (startPhotoIntervalResult && autoConfirmActive) {
                postCameraHeartbeat(
                    CameraModeStatusLite(
                        workModeCode = WaypointProtocol.CAML_MODE_PHOTO,
                        subModeCode = WaypointProtocol.CAML_SUB_LAPSE,
                        active = true,
                    )
                )
            }
            return startPhotoIntervalResult
        }

        override fun startRecordVideo(): Boolean = true

        override fun stopRecordVideo(): Boolean = true

        override fun cameraModeVersion(): Long = camLock.withLock { camVersion }

        override fun latestCameraModeStatus(): CameraModeStatusLite? = camLock.withLock { camStatus }

        override fun waitForCameraModeAfter(
            baselineVersion: Long,
            timeoutMs: Long,
            predicate: (CameraModeStatusLite) -> Boolean,
        ): CameraModeStatusLite? {
            camLock.withLock {
                var remainingNs = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                while (true) {
                    val status = camStatus
                    if (status != null && camVersion > baselineVersion && predicate(status)) {
                        return status
                    }
                    if (remainingNs <= 0L) {
                        return null
                    }
                    remainingNs = camChanged.awaitNanos(remainingNs)
                }
            }
        }

        override fun lastWaypointIndex(): Int? = lastWaypointIndex
    }

    /**
     * FakeMissionUploader that blocks on upload completion so tests can
     * verify behavior while uploadInProgress is true.
     */
    private class SlowFakeMissionUploader(
        private val uploadResult: Boolean,
    ) : MissionUploader {
        override var lastError: String? = null
        private val block = Object()
        private var unblocked = false
        val uploadLatch = CountDownLatch(1)

        fun unblock() {
            synchronized(block) {
                unblocked = true
                block.notifyAll()
            }
        }

        override fun upload(
            missionItems: List<MissionItemIntLite>,
            missionId: Long?,
            finishAction: Int,
            lostAction: Int,
            cliSpeedMs: Double,
        ): Boolean {
            uploadLatch.countDown()
            synchronized(block) {
                while (!unblocked) {
                    block.wait(5000)
                }
            }
            return uploadResult
        }

        override fun startMission(taskId: Long, startIndex: Int): Boolean = true
        override fun takeoff(): Boolean = true
        override fun land(): Boolean = true
        override fun returnToHome(): Boolean = true
        override fun stopMission(taskId: Long): Boolean = true
        override fun clearMission(): Boolean = true
        override fun enableCameraTrigger(intervalMs: Int): Boolean = true
        override fun disableCameraTrigger(): Boolean = true
        override fun takePhoto(): Boolean = true
        override fun startPhotoIntervalCapture(): Boolean = true
        override fun startRecordVideo(): Boolean = true
        override fun stopRecordVideo(): Boolean = true
        override fun cameraModeVersion(): Long = 0L
        override fun latestCameraModeStatus(): CameraModeStatusLite? = null
        override fun waitForCameraModeAfter(
            baselineVersion: Long,
            timeoutMs: Long,
            predicate: (CameraModeStatusLite) -> Boolean,
        ): CameraModeStatusLite? = null
        override fun lastWaypointIndex(): Int? = null
    }

    private fun awaitMissionAck(responder: FakeResponder, result: MavMissionResult) {
        awaitCondition("MISSION_ACK $result") {
            responder.missionAcks.any { it.result == result }
        }
    }

    private fun awaitCommandAcks(responder: FakeResponder, expected: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (responder.commandAcks.size >= expected) {
                return
            }
            Thread.sleep(10)
        }
        assertTrue("expected at least $expected command ACKs, got ${responder.commandAcks.size}", responder.commandAcks.size >= expected)
    }

    private fun awaitCondition(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (condition()) {
                return
            }
            Thread.sleep(10)
        }
        assertTrue("condition timed out: $label", condition())
    }

    private class FakeResponder : MissionMavlinkResponder {
        data class MissionRequestCall(val targetSystem: UByte, val targetComponent: UByte, val seq: Int, val missionType: MavMissionType)
        data class MissionAckCall(
            val targetSystem: UByte,
            val targetComponent: UByte,
            val result: MavMissionResult,
            val missionType: MavMissionType,
        )
        data class MissionCountCall(
            val targetSystem: UByte,
            val targetComponent: UByte,
            val count: Int,
            val opaqueId: Int,
            val missionType: MavMissionType,
        )
        data class MissionItemCall(
            val targetSystem: UByte,
            val targetComponent: UByte,
            val item: MissionItemIntLite,
            val missionType: MavMissionType,
        )
        data class CommandAckCall(val targetSystem: UByte, val targetComponent: UByte, val command: MavCmd, val result: MavResult, val sourceComponent: UByte = 0u)
        data class StatusTextCall(val severity: MavSeverity, val text: String)

        val missionRequests = Collections.synchronizedList(mutableListOf<MissionRequestCall>())
        val requestedSeqs = Collections.synchronizedList(mutableListOf<Int>())
        val missionAcks = Collections.synchronizedList(mutableListOf<MissionAckCall>())
        val missionCounts = Collections.synchronizedList(mutableListOf<MissionCountCall>())
        val sentMissionItems = Collections.synchronizedList(mutableListOf<MissionItemCall>())
        val commandAcks = Collections.synchronizedList(mutableListOf<CommandAckCall>())
        val statusTexts = Collections.synchronizedList(mutableListOf<StatusTextCall>())

        override fun requestMissionItem(targetSystem: UByte, targetComponent: UByte, seq: Int, missionType: MavMissionType) {
            missionRequests += MissionRequestCall(targetSystem, targetComponent, seq, missionType)
            requestedSeqs += seq
        }

        override fun sendMissionAck(
            targetSystem: UByte,
            targetComponent: UByte,
            result: MavMissionResult,
            missionType: MavMissionType,
        ) {
            missionAcks += MissionAckCall(targetSystem, targetComponent, result, missionType)
        }

        override fun sendMissionCount(
            targetSystem: UByte,
            targetComponent: UByte,
            count: Int,
            opaqueId: Int,
            missionType: MavMissionType,
        ) {
            missionCounts += MissionCountCall(targetSystem, targetComponent, count, opaqueId, missionType)
        }

        override fun sendMissionItemInt(
            targetSystem: UByte,
            targetComponent: UByte,
            item: MissionItemIntLite,
            missionType: MavMissionType,
        ) {
            sentMissionItems += MissionItemCall(targetSystem, targetComponent, item, missionType)
        }

        override fun sendCommandAck(targetSystem: UByte, targetComponent: UByte, command: MavCmd, result: MavResult, sourceComponent: UByte) {
            commandAcks += CommandAckCall(targetSystem, targetComponent, command, result, sourceComponent)
        }

        override fun sendStatusText(severity: MavSeverity, text: String) {
            statusTexts += StatusTextCall(severity, text)
        }
    }
}
