# Android TODO

Outstanding work for the Android AoA bridge.

This list is intentionally biased toward **runtime-validated next steps**, not
just code ideas.

---

## Closed exploration: live arbitrary gimbal pitch on stock RC

- [x] Bench-probed direct gimbal `0x0306` `pitchControl` values
  - only `1/2/3` worked (known presets `0 / -90 / -45`)
  - `4..250` had no observed effect
- [x] Bench-probed `0x0306` `gimbalReset` sweep
  - no hidden live arbitrary-pitch action found
- [x] Bench-tested forced `ch5` injection on stock RC / Mode 2
  - partial one-way authority only; not reliable bidirectional arbitrary-angle control
- [x] Decision
  - keep Android live gimbal support **preset-only** on stock RC
  - do **not** implement arbitrary-angle live pitch on Android for stock RC unless a new direct command path or RC-suppressed mode is validated

---

## Highest priority

### 1. Validate QGC control actions on real hardware

These were implemented or recently fixed and should be re-verified on-device.

- [x] `MAV_CMD_NAV_TAKEOFF` works from QGC
- [x] QGC land via `DO_SET_MODE LAND (custom_mode=9)` works
- [x] QGC return-to-home works (RTL + Smart RTL)
- [ ] Re-test arm/disarm after the newer control changes
  - confirm fake armed-state heartbeat behavior still satisfies QGC

### 2. Finish real-device mission-start / pause-resume validation

Mission upload is working, but end-to-end runtime validation of the start and
mission-control paths is still the main open item.

- [x] Validate full mission-start path on-device after the command-compat fixes
  - `DO_SET_MODE GUIDED` ACKed
  - temporary heartbeat `custom_mode=4`
  - `DO_SET_MODE AUTO` or `MISSION_START` accepted
  - Potensic waypoint start K-frame sent
  - mission actually begins on the drone
- [x] Validate proactive QGC video discovery on-device
  - QGC auto-discovers the RTSP stream without needing an explicit request
  - `VIDEO_STREAM_INFORMATION` / `VIDEO_STREAM_STATUS` show up in `mavlink-*.jsonl`
- [ ] Validate `DO_PAUSE_CONTINUE` on-device
  - pause stops the mission and disables camera trigger
  - resume sends mission start with the expected `start_index`
  - pause → fresh `MISSION_START`/`AUTO` → later resume does **not** reuse a stale index
  - resume is now gated on armed state (DENIED + STATUSTEXT warning when
    disarmed or telemetry absent); see parity plan
    `atom_docs/docs/plans/2026-07-29-android-waypoint-pause-resume-parity.md`
    (Tasks 1–4 closed 2026-08-14: trigger re-arm on every start, armed gating,
    conditional pause camera reset; photo-mode pre-start reset dropped with
    APK evidence)
- [ ] Validate `DO_SET_MISSION_CURRENT` on-device
  - `reset=0` is ACKed as a no-op
  - `reset>=1` routes through the pause path the same way as Python

### 3. Fix waypoint-photo-action mission parity

Do **not** focus on interval/timelapse first.
The current focus is only **waypoint photo actions**.

Audit note: QGC's timed photo interval mission action is `MAV_CMD_IMAGE_START_CAPTURE` with `param2=interval_s`, `param3=0` (`~/code/qgroundcontrol/src/MissionManager/CameraSection.cc`). Android/Python currently reject this in mission normalization; support it only after hardware validation of mission-wide lapse trigger behavior.

Likely next parity item:

- [ ] Mirror Python's pre-start photo-mode priming for missions with waypoint
      photo actions
  - Python calls `_ensure_camera_photo_mode()` before mission start
  - Android likely needs the same `camera single-shot / photo mode` prep frame
    before sending the mission-start frame
- [ ] Validate on-device with a mission containing waypoint photo actions
  - upload succeeds
  - mission starts
  - photo actions actually fire
  - no regression for non-photo missions

---

## High priority

### 4. Validate Remote ID end-to-end on-device

The no-UI RID path is implemented, but still needs real runtime verification.

- [ ] Confirm startup automatic RID READ succeeds
  - `remote_id_read_requested`
  - `remote_id_read_tx`
  - `remote_id_read_rx`
  - `remote_id_readback_applied`
- [ ] Confirm QGC discovers ODID component `236`
- [ ] Confirm QGC `OPEN_DRONE_ID_BASIC_ID` reaches the phone
- [ ] Confirm QGC `OPEN_DRONE_ID_OPERATOR_ID` reaches the phone
- [ ] Confirm Potensic RID WRITE frames are accepted by the drone
  - `cmd=0x1200`, `sub=0x6E`
- [ ] Confirm Potensic RID READ frames continue to return parseable config
  - `cmd=0x1200`, `sub=0x73`
- [ ] Capture example logs of a successful full RID round-trip

### 5. Verify mission progress/completion behavior on real hardware

Android now emits mission progress and completion states, but this still needs
runtime confirmation against QGC behavior.

- [x] Confirm `MISSION_CURRENT` emits during execution
- [x] Confirm `MISSION_ITEM_REACHED` emits on waypoint transitions
- [x] Confirm completion reaches QGC cleanly
- [x] Confirm completion corroboration works from:
  - waypoint stop ACK
  - waypoint-mode exit
  - timeout fallback

---

## QGC log triage (`/tmp/qgc.log`) — reconciled

From the QGC log review performed against the squashed camera branch.
Categorized as **done**, **QGC-side / not actionable**, or **still open**.

### Done in the camera branch (already on `main`)

- [x] `REQUEST_MESSAGE` matrix built and audited in `MavlinkUdpServer.kt`
      (`handleRequestMessageLocked`)
  - Full body responses for: `148` `AUTOPILOT_VERSION`, `300`
    `PROTOCOL_VERSION`, `259` `CAMERA_INFORMATION`, `260` `CAMERA_SETTINGS`,
    `261` `STORAGE_INFORMATION`, `262` `CAMERA_CAPTURE_STATUS`,
    `269` `VIDEO_STREAM_INFORMATION`, `270` `VIDEO_STREAM_STATUS`,
    `280` `GIMBAL_MANAGER_INFORMATION`, `281` `GIMBAL_MANAGER_STATUS`,
    `283` `GIMBAL_DEVICE_INFORMATION`.
  - Everything else returns `MAV_RESULT_UNSUPPORTED` (correct: `395`, `397`,
    `435` are QGC compat probes, no bridge action needed).
- [x] QGC operates from camera definition + `PARAM_EXT_*` only
      (`CameraDefinition.kt`, XML `version="2"`, binary uint32 encoding).
      Log shows all four params round-trip: `CAM_ISO`, `CAM_SHUTTERSPD`,
      `CAM_PHOTORATIO`, `CAM_VIDEORES`.
- [x] `CAMERA_CAPTURE_STATUS.available_capacity` now spec-compliant
      (`NaN` when SD ready, `0f` when missing).
- [x] `IMAGE_START_CAPTURE` / `VIDEO_START_CAPTURE` gated on SD-ready:
      returns `DENIED` and skips forwarding the Potensic frame when the SD
      card is missing/unformatted.
- [x] Camera routing bug fixed: mode / photo-ratio / video-res frames now
      go over AoA type `0x15` (media) instead of the control channel.
- [x] Pending camera-mode latch expires cleanly after
      `CAMERA_MODE_PENDING_GRACE_MS` if telemetry never confirms.
- [x] Camera capture status is broadcast at ~1 s cadence (from
      `TelemetryScheduler.kt` / Potensic heartbeat sync); `VIDEO_STREAM_*`
      answered on request — log confirms `handleVideoInfo` fires by 14.4 s
      even in a slow-start session.

### QGC-side / not actionable from the bridge

- [x] `void Vehicle::_sendMavCommandWorker ... failing duplicate command`
      and `Command failed for 512` — QGC’s `_sendMessageMultipleNext` fires
      the same `REQUEST_MESSAGE` on every link, then its own dedup rejects
      the second copy. Bridge never sees the retry.
- [x] `"Vehicle does not support Mavlink 2.0 / MISSION_ITEM_INT / ..."` at
      startup — legacy QGC log wording; INT-based mission protocol still
      succeeds (see `_handleMissionCount` in the same log). Capability bits
      are correctly advertised in `AUTOPILOT_VERSION`.
- [x] `GCS GPS data error (no altitude)` — desktop QGC has no GPS altitude
      source for the GCS position it broadcasts in OpenDroneID. Not
      fixable from `RemoteIdManager.kt`; user must supply a GPS or manual
      GCS altitude.
- [x] `_storageInfoTimeout()` on the first probe — QGC falls back to
      legacy `MAV_CMD_REQUEST_STORAGE_INFORMATION` which the bridge answers;
      state latches correctly on the fallback path.
- [x] `QGCSlider Binding loop detected for property "value"` — QGC QML bug.

### Still open

- [ ] `STORAGE_INFORMATION`: no drone-side capacity telemetry has been
      observed. Current message reports `total_capacity=0` /
      `used_capacity=0` and only trusts the SD state code from
      `InnerFrameParser` / `TelemetryModels`. Document as synthetic in
      `TelemetryModels.kt` and revisit only if a capacity FE frame is
      identified in `atom_captures/`.
- [ ] Consider suppressing the second `COMMAND_ACK` that fires after each
      `REQUEST_MESSAGE` follow-up message. Currently harmless (QGC logs
      `_handleCommandAck Ack not in list`) but noisy.
- [ ] MAVFTP `@PARAM/param.pck` returns `File Not Found`. QGC treats this
      as optional; leave unhandled unless a real UI regression appears.
- [ ] Optional: pre-emit `CAMERA_INFORMATION` / `VIDEO_STREAM_INFORMATION`
      once on link-up so the initial QGC probe of msg 259 does not
      time out before the second attempt.

### Validation on the next real flight

- [ ] Re-run QGC against the merged build and diff a fresh `qgc.log`:
  - Confirm `IMAGE_START_CAPTURE` with no SD returns `DENIED` (not
    `ACCEPTED` → silent no-op).
  - Confirm `CAMERA_CAPTURE_STATUS` shows `Capacity: nan` with SD ready.
  - Camera panel still exposes `CAM_ISO`, `CAM_SHUTTERSPD`,
    `CAM_PHOTORATIO`, `CAM_VIDEORES` and RTSP `handleVideoInfo` succeeds.
- [ ] Pull matching `mavlink-*.jsonl` / `mission-*.jsonl` / new
      `aoa-raw-*.jsonl` (from `AoARawFrameJsonlLogger`) for correlation.

## Medium priority

### 6. Improve mission observability

- [ ] Optionally wire `MissionProgressTracker.Event.completionSource` through to
      explicit mission-completion JSONL records (`logMissionCompletion` exists but
      is not called; completion reaches QGC correctly via MAVLink)
- [x] Continue keeping mission replies on the synchronized MAVLink send path
      to avoid socket races/regressions

### 7. Broaden MAVLink status coverage for QGC

- [x] Add other low-cost QGC-friendly status fields as needed
- [x] Re-check whether any QGC warnings disappear once more status is present
- [x] Consider any small parity/status emitters that runtime logs show QGC still wants

### 8. Add another parity fixture / telemetry sample

- [ ] Expand Android-side parity expectations where useful

---

## Lower priority polish

### 9. Cleanup / maintenance

- [x] ~~Decide whether `MavlinkKotlinCompileProbe.kt` should be removed or repurposed~~
      — file already removed
- [ ] Replace reflection-based peer detection in `MavlinkUdpServer.kt` if the
      library later exposes a cleaner API
- [x] Capture-driven FE parser parity pass
  - route FE keys seen in `atom_captures/`: `0x0502`, `0x0602/0x0702`,
    `0x0A02`, `0x0D02`, `0x1402`, `0x1502`, `0x1517`, `0x1000`
- [ ] Resolve remaining capture-only telemetry semantics
  - FE `0x5c00` high-rate heartbeat-like frame
  - AoA `0x33` repeating 64B binary stream
- [ ] Keep Android docs in sync with actual validated behavior

---

## Video streaming

- [x] Video tearing improved (startup-only IDR strategy)
- [ ] Validate the newer recovery-IDR paths on-device
  - confirm immediate recovery on `stall_timeout`
  - confirm source frame-loss recovery on `h12_gap` / `h12_wrap`
  - confirm decoder queue backpressure logs `queue_overflow` and requests recovery
  - confirm retries stop on `sps_or_vps_seen` during healthy recovery
  - confirm retries stop on `video_input_idle` during hard disconnect / idle input
- [ ] Investigate remaining tearing during movement (if still noticeable)

### Official-app video parity work

Track the stock-app parity series here. Detailed behavior notes live in
`../atom_docs/docs/knowledge/08_video.md`; architecture/call-flow notes live in
`../atom_docs/docs/platforms/android/app_map.md`.

Note: Atom 2 has no 4G/cellular video path. The stock app contains broader
video-recovery logic, but Android bridge parity work for this hardware should
focus on USB/AoA + RC link behavior, not 4G feature support.

- [x] Add `VideoIdrCoordinator` skeleton
- [x] Move bootstrap IDR retry loop out of `PhoneVideoController` into coordinator
- [x] Cancel IDR retries on H.264 SPS or H.265 VPS arrival
- [x] Expand decoder lifecycle / recovery callbacks for IDR coordination
  - [x] decoder-initialized stop signal wired
  - [x] decoder-watchdog recovery loop trigger wired
- [x] Trigger remote IDR recovery on H12/source frame loss
- [x] Add 2-shot immediate IDR burst on USB transport reconnect/session restart
  - Atom 2 approximation of the stock app's link-switch burst, not a literal path-switch detector
- [x] Send the first recovery IDR immediately instead of waiting one retry interval
- [x] Trigger recovery IDR when decoder queue backpressure drains old frames
- [x] Keep recovery IDR retries alive while parsed video input is still active
  - stop retries on `video_input_idle` instead of always using a small fixed cap
- [x] Add decoder recovery instrumentation
  - codec init / reinit / release counters
  - queue overflow / output starvation counters
  - last init/release reasons in periodic video stats
- [ ] Fix reconnect flapping after USB session reopen
  - restarting the AoA bridge currently clears it, so reconnect recovery is still incomplete
  - determine whether the failure is preview-surface-only or also affects RTSP/QGC video
  - [x] instrument reconnect burst + surface attach/detach + pipeline reset ordering
  - confirm in logcat whether `isReconnect=true` reaches `PhoneVideoController.start()` and whether reconnect burst logs fire
- [ ] RTSP UDP transport debt if UDP is ever re-enabled
  - default policy is now to reject UDP RTSP `SETUP` with `461` and force interleaved TCP fallback
  - if UDP support is re-enabled later, current SETUP replies still advertise `server_port=<rtp>-<rtcp>` for client interop, but only the RTP socket is actually bound/used
  - ffmpeg/ffplay tolerate this today; stricter RTSP clients may not
  - either bind a real RTCP socket or stop advertising unsupported RTCP server-port behavior
- [x] Expand focused video unit tests
  - [x] `VideoIdrCoordinatorTest`
  - [x] `PreviewBootstrapperTest`
  - [x] `DecoderQueueBackpressureTest`

Behavior invariants to preserve while doing this work:
- [ ] Keep RTSP `PLAY` → source keyframe request behavior
- [ ] Keep local encoder sync-frame recovery after clean post-gap resume
- [ ] Keep `0x1200 / 0xD9` wire bytes unchanged
- [ ] Keep `LiveViewParams` short endianness little-endian

---

## Quick runtime debugging checklist

When something "does not work," check in this order:

1. `mavlink-*.jsonl`
   - what did QGC actually send?
2. `mission-*.jsonl`
   - did Android emit the expected Potensic K-frame?

Common lesson already learned:

- QGC UI actions often arrive as `DO_SET_MODE`, not the obvious `NAV_*` command.

---

## Likely next concrete step

If resuming immediately, do this first:

- [ ] Validate **pause/resume + set-current** from QGC on-device
- [ ] Retry a **mission with waypoint photo actions** and compare Android
      behavior with Python's pre-start photo-mode priming

## Future cleanup (not urgent)

- [ ] Remove the dual `MISSION_REQUEST_INT` (51) + legacy `MISSION_REQUEST` (40)
      send in `MavlinkUdpServer.requestMissionItem`; keep only `MISSION_REQUEST_INT`.
  - sent today for GCS compatibility (mirrors Python's `_request_mission_item`)
  - side effect: QGC answers each request, so every `MISSION_ITEM_INT` arrives twice
    (the "sequence number requested which has already been sent, sending again"
    console spam); harmless because the bridge dedupes by seq, but wasteful.
  - do this only once we've confirmed no legacy-only GCS needs msg 40.
