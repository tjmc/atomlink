# Changelog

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
