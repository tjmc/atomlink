# Changelog

## 1.3.0 — 2026-07-09

Video streaming and preview release. Adds in-app live preview, H.264 passthrough RTSP, interleaved TCP transport, and smarter video recovery.

### New features

**Video / preview**

- In-app live preview surface on Android
- Fullscreen video HUD with telemetry badges and bottom-sheet details panel
- H.264 RTSP passthrough path for lower-latency streaming
- Source H.264 access-unit assembly and passthrough SPS/PPS caching
- Async RTP sender so RTSP packetization/send no longer runs on the USB reader thread
- Interleaved RTSP/TCP transport support, now the default RTSP path
- Binary-aware RTSP frame reader for interleaved TCP sessions

**Video recovery**

- New `VideoIdrCoordinator` for startup/bootstrap and runtime recovery IDR policy
- Startup bootstrap retry loop after preview restart
- Immediate recovery IDR on decoder stall, source frame loss, decoder queue overflow, and USB reconnect/session restart
- Recovery retries now continue while parsed video input is still active and stop on fresh SPS/VPS or idle input
- Reconnect IDR burst for reopened USB sessions

**Telemetry / UI**

- Preview HUD altitude now shows AGL (`heightFromHomeM`)
- Telemetry text now distinguishes `Altitude MSL` and `Altitude AGL`
- Invalid/missing GPS altitude is now treated as unavailable instead of silently clamped to `0`

**Logging / tooling**

- `adb-pull-logs.sh` now includes logcat by default
- Add `--skip-logcat` and compatibility `--logcat` flags
- Expanded Android video guidance and recovery notes in docs

### Bug fixes

**RTSP / streaming**

- Harden passthrough late-join path so RTSP clients connecting after stream start get a cleaner keyframe join
- Reject RTSP UDP `SETUP` with `461 Unsupported Transport` so clients fall back to the more reliable interleaved TCP path
- Ensure interleaved RTSP socket teardown unblocks blocked sender writes on disconnect

**Recovery**

- Bootstrap IDR loop now stops on real SPS/VPS arrival and decoder initialization
- Decoder queue backpressure now triggers source IDR recovery instead of only dropping backlog
- Recovery IDR no longer waits one retry interval before the first request

### Tests

- Add `VideoIdrCoordinatorTest`, `PreviewBootstrapperTest`, `DecoderQueueBackpressureTest`
- Add `H264AccessUnitAssemblerTest`, `H264PassthroughControllerTest`
- Add `AsyncAccessUnitSenderTest`, `RtpPacketizerTest`, `RtspFrameReaderTest`, `RtspTcpDisconnectUnblocksSenderTest`
- Expand `RtspServerTest`

### Documentation

- Sync Android AGENTS/TODO guidance with the new preview, RTSP, and recovery behavior

---

## 1.2.0 — 2026-07-06

Camera control, Android 14 compatibility, and startup reliability release.

### New features

**Camera control**

- Full QGC camera-control integration via MAVLink camera surface
- `CAMERA_INFORMATION` advertises Atom 2 metadata (vendor, model, firmware,
  focal length, sensor size, capabilities including `PARAM_EXT` and video
  stream)
- Self-hosted camera definition XML served over MAVFTP with correct opcode,
  sequence, file-size offset, burst-read and EOF handling; replies come from
  the camera component
- `PARAM_EXT` round-trip for `CAM_ISO`, `CAM_SHUTTERSPD`, `CAM_PHOTORATIO`,
  `CAM_VIDEORES` using the binary encoding QGC accepts
- `IMAGE_START_CAPTURE` / `IMAGE_STOP_CAPTURE` and video start/stop with
  pending-ack + confirm latch and cooldown after stop
- Camera capture gated on SD-ready: returns `DENIED` when SD card is
  missing/unformatted so QGC surfaces the real error
- `CAMERA_CAPTURE_STATUS.available_capacity` now spec-compliant (`NaN` when
  SD ready, `0` when missing)
- Camera mode and record state derived from Potensic camera heartbeat;
  user-set modes latched with 30 s grace period that expires cleanly if
  telemetry never confirms
- Camera/photo-ratio/video-res/mode frames now correctly routed over AoA
  type `0x15` (media channel) instead of the control channel

**Telemetry recovery**

- Startup USB telemetry recovery — if primary telemetry (GPS, battery, flight
  state, etc.) is missing after session open, the bridge retries INIT +
  flight settings READ and can reopen the accessory session as a last resort
- Recovery is budget-limited to avoid infinite retry loops

**Logging**

- New `AoARawFrameJsonlLogger` for clean per-type USB frame capture
- `adb-pull-logs.sh` helper with hardened device check and glob handling

### Bug fixes

**Compatibility**

- Fix Android 14 (API 34) USB permission `PendingIntent` — use explicit
  component intent with package name so permission request works on modern
  Android

### Tests

- `MavlinkUdpServerCameraStatusTest` — camera info, capture status, video
  start/stop pending flow, SD-ready gating, capacity semantics, camera-mode
  latching/expiry, `CAM_PHOTORATIO`/`CAM_VIDEORES`
- `AoARawFrameJsonlLoggerTest`, `MissionDebugJsonlLoggerTest`,
  `InnerFrameParserTest`
- `AoAFramingTest` gains regression coverage for media-type routing
- `WaypointProtocolTest` expanded

### Documentation

- Reconcile QGC log triage checklist with merged camera branch
- Clarify active Android agent guidance
- Add `strace-decode` SKILL for AoA capture analysis

---

## 1.1.0 — 2026-07-02

Stability and compatibility release. Fixes mission completion state flapping,
waypoint upload retries, flight-stalling on longer missions, and USB permission
on Android 12+.

### Bug fixes

**Mission**

- Fix mission completion timeout tracking
- Latch completed mission state across noisy final progress — prevents QGC
  end-of-mission state flapping (progress 4/100 → 4/0 → 4/100)
- Fix waypoint upload retry handling
- Fix flight settings sync

**Video**

- Fix IDR cadence — replace per-gap IDR churn with startup-only retry loop
  (mirrors official app behavior; reduces source encoder keyframe churn)
- Add H.264 recovery keyframe after source gaps (fast QGC recovery vs ~1s GOP)
- Retain 3-byte tail on lost H.265 frame sync (recovers markers split across
  USB reads)
- Add transcode latency stats and USB RX-side health metrics

**Compatibility**

- Fix USB permission on Android 12+ (API 31+) — `FLAG_IMMUTABLE` →
  `FLAG_MUTABLE` so `requestPermission` works on modern Android
- Send Potensic flight heartbeat during AoA sessions — prevents waypoint
  missions stalling at ~29 m (now reaches 36.6 m+ targets)
- Report AUTO mode during active missions
- Filter only on the RC device for AoA (accessory filter tightened)

**Cleanup**

- Remove 15 `println()` debug statements from command handlers (JSONL logger
  already captures all traffic)

### New features

**Telemetry**

- Parse FPV RF/debug telemetry frames (0x1717/0x1719) — AP/2G/5G SNR,
  frequency/bandwidth/MCS, video rate. Logged via mission JSONL.
  *(UNVALIDATED — additive, non-regressing; do not trust values until
  validated on-wire)*

**Logging**

- FPV link debug counters in mission JSONL (`fpv_freq_params` / `fpv_link_debug`)
- AoA 0x31 debug traffic counter
- H.265 sequence-gap and interval counters in video pipeline

### Documentation

- Add manual control design notes to AGENTS.md (not yet implemented; requires
  custom RC firmware)
- Add Atom 2 drone hardware/software overview to AGENTS.md
- Add Woodpecker CI configuration
- Update TODO.md with validated items and next steps

---

## 1.0.0 — 2026-07-01

First public release.

### What it does

Android USB accessory (AoA) bridge for the Potensic Atom 2 drone. Connects the
phone to the RC via USB OTG and provides MAVLink ground station connectivity
without root.

### Features

**MAVLink ground station**

- UDP listener on port `14550` for QGroundControl
- Heartbeat with temporary `custom_mode` overrides and fake armed state
- GPS, attitude, battery (per-cell), RC battery, system state, gimbal, RC channels
- Telemetry rate-limiting scheduler (mirrors Python bridge)

**Flight commands**

- Arm/disarm (`COMPONENT_ARM_DISARM`)
- Takeoff, land, return-to-home
- Mode control (`DO_SET_MODE`: GUIDED, AUTO, RTL, SMART_RTL, LAND, LOITER)
- `COMMAND_INT` routing (mirrors Python oracle)
- `PREFLIGHT_CALIBRATION` handling

**Mission protocol**

- Upload (`MISSION_ITEM_INT` / legacy `MISSION_ITEM`)
- QGC FENCE/RALLY `mission_type` preservation
- Start, pause, resume (telemetry-sourced resume index)
- `DO_SET_MISSION_CURRENT` handling
- Progress emission (`MISSION_CURRENT`, `MISSION_ITEM_REACHED`)
- Completion corroboration (task ACK, mode exit, timeout)

**Camera and gimbal**

- Gimbal preset frames for `0`/`-45`/`-90`° tilt
- `DO_GIMBAL_MANAGER_PITCHYAW` / `DO_GIMBAL_MANAGER_CONFIGURE`
- Camera zoom and mode control
- Photo/video capture commands
- Video stream discovery (`VIDEO_STREAM_INFORMATION` / `VIDEO_STREAM_STATUS`)

**Remote ID**

- Automatic startup RID READ
- QGC-provided identity overlay
- Potensic RID WRITE transport
- ODID component `236` emission

**Video**

- H.265→H.264 transcode pipeline
- RTSP server on port `8554`
- IDR cadence management and recovery

**Logging**

- MAVLink JSONL (inbound/outbound traffic)
- Mission JSONL (Potensic K-frames, lifecycle, Remote ID)
- In-app Share Logs action

**Other**

- TCP bridge port `8555` (legacy Python bridge path)
- Compatibility parameter store (QGC parameter inspection)
- ESC telemetry (`ESC_TELEMETRY_1_TO_4`)
- `NAV_CONTROLLER_OUTPUT`, `DISTANCE_SENSOR`, `SCALED_IMU`, `VFR_HUD`
- Landscape-locked UI with local telemetry display
