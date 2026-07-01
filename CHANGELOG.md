# Changelog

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
