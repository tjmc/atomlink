# atomlink_android

Android USB accessory (AoA) bridge for the **Potensic Atom 2** drone system. The
app sits between the Atom 2 remote controller and a MAVLink ground station
(QGroundControl), providing the AoA USB transport layer **without root**.

> **⚠️ Experimental — Fly at Your Own Risk**
>
> This bridge is experimental software. It provides no safety guarantees and can
> lose connection, misbehave, or fail silently. Always have a physical RC ready
> to take over control immediately. Never fly without a clear manual takeover
> procedure.

This is the Android transport half of the `atomlink` project.

---

## What it does

The phone connects to the Atom 2 RC over a USB OTG cable as a USB accessory
(Android Open Accessory). The app:

- opens the AoA accessory and multiplexes video / telemetry / waypoint / command
  channels with the RC,
- parses Potensic telemetry and re-emits it as MAVLink on UDP `14550`,
- accepts MAVLink commands from QGroundControl (arm/disarm, takeoff, land, RTH,
  mission upload/start/pause/resume, gimbal presets, camera triggers),
- translates those commands into Potensic "Slink" command frames sent to the RC,
- forwards the drone's H.264 video stream as RTSP on `8554`,
- logs all MAVLink traffic and mission/Remote-ID K-frames to app-private JSONL,
- keeps the Wi-Fi radio in high-performance mode so the GCS link stays stable.

```
QGroundControl  <--UDP 14550-->  Android phone  <--USB OTG/AoA-->  RC  <--WiFi-->  Drone
                                 (this app)
                                 RTSP 8554 ─────> video player / QGC video
                                 TCP 8555  ─────> optional Python bridge path
```

You can point QGroundControl **directly** at the phone's IP on UDP `14550`. No
laptop intermediary is required. The TCP `8555` port is retained for the legacy
`aoa_bridge.py --tcp-host <phone-ip>` path described in the `atomlink`
QUICKSTART.

---

## Get started

### Prerequisites

- Potensic Atom 2 remote controller and aircraft
- Android phone (API 26+) with USB OTG support
- USB OTG cable
- QGroundControl installed on a device on the same Wi-Fi network

### Install

Build a debug APK (or grab a prebuilt one) and install it:

```bash
./gradlew assembleDebug --no-daemon
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Run

1. Connect the phone to the RC with the USB OTG cable.
2. Launch **AoA Bridge** and tap **Start Bridge**. Grant the USB accessory
   permission prompt when it appears.
3. Note the phone's Wi-Fi IP shown in the app.
4. In QGroundControl, add a **UDP** connection and connect to the phone's IP on
   port `14550`.

You should see HEARTBEAT, GPS, battery, and attitude in QGroundControl within a
few seconds.

### Video

The app re-publishes the drone's video stream as RTSP:

```
rtsp://<phone-ip>:8554/atom2
```

Point an RTSP-capable player (or QGroundControl's video stream settings) at that
URI.

---

## Ports

| Port | Protocol | Purpose |
|---|---|---|
| `14550` | UDP | MAVLink to/from the ground station |
| `8554` | TCP/RTSP + UDP/RTP | Drone video re-publish |
| `8555` | TCP | Legacy bridge port for `aoa_bridge.py --tcp-host` |

All listeners bind to `0.0.0.0`, i.e. any device on the same Wi-Fi network can
connect. There is **no authentication** on any of these ports — MAVLink command
authority (including arm/takeoff/mission) is granted to whoever connects. Treat
the bridge as trusted-only-on-a-trusted-network. See
[Security notes](#security-notes).

---

## Supported MAVLink behavior

This mirrors the Python bridge's semantics. Highlights:

- **Telemetry:** GPS, attitude, battery (with per-cell data), RC battery,
  system state, gimbal attitude, RC channels.
- **Heartbeat compatibility:** temporary `custom_mode` overrides and a fake
  armed/disarmed state so QGC's arm/mission-start flows proceed.
- **Commands:** `DO_SET_MODE` (GUIDED/AUTO/RTL/SMART_RTL/LAND/LOITER),
  `COMPONENT_ARM_DISARM`, `MISSION_START`, `DO_PAUSE_CONTINUE`,
  `DO_SET_MISSION_CURRENT`, `NAV_TAKEOFF`, `NAV_LAND`,
  `NAV_RETURN_TO_LAUNCH`, gimbal pitch presets, camera trigger control.
- **Mission protocol:** `MISSION_ITEM_INT` / legacy `MISSION_ITEM`,
  `MISSION_REQUEST_INT` / legacy `MISSION_REQUEST`, with `mission_type`
  preservation for the QGC FENCE/RALLY follow-up phases.
- **Mission lifecycle:** upload, start, pause/resume (telemetry-sourced resume
  index), progress emission (`MISSION_CURRENT`, `MISSION_ITEM_REACHED`), and
  completion corroboration.
- **Remote ID:** transport and logging only — QGC/MAVLink is the source of
  truth. The app reads the Potensic RID config at startup, overlays QGC-provided
  identity, and writes updates back to the drone.
- **Gimbal:** direct `0x0306` preset frames for `0`/`-45`/`-90`° tilt;
  closed-loop pitch control for arbitrary angles.

> QGroundControl does not always send the "obvious" command for a UI action
> (e.g. landing may arrive as `DO_SET_MODE custom_mode=9` rather than
> `NAV_LAND`). The bridge handles both paths. See `AGENTS.md` for the full
> compatibility matrix.

---

## Logging

App-private JSONL logs live under:

```
/data/data/com.atomlink.aoabridge/files/logs/
```

- `mavlink-*.jsonl` — inbound/outbound MAVLink (check this first when a QGC
  button "does nothing")
- `mission-*.jsonl` — Potensic K-frames, mission lifecycle, Remote ID

Retrieve them with the in-app **Share Logs** button, or via `adb`:

```bash
adb shell run-as com.atomlink.aoabridge ls -l files/logs
adb exec-out run-as com.atomlink.aoabridge sh -c 'cat files/logs/<file>.jsonl' > /tmp/<file>.jsonl
```

Plain `adb pull` of those paths will fail with permission denied — use `run-as`
or Share Logs.

---

## Build & test

```bash
# unit tests
./gradlew testDebugUnitTest --no-daemon

# debug APK
./gradlew assembleDebug --no-daemon
```

Nix users can drop into a dev shell with `nix-shell` / `nix develop`; otherwise
just use the bundled `./gradlew` wrapper with JDK 11+.

Focused test runs:

```bash
./gradlew testDebugUnitTest --tests com.atomlink.aoabridge.mission.MissionProtocolHandlerTest --no-daemon
./gradlew testDebugUnitTest --tests com.atomlink.aoabridge.mission.WaypointUploaderTest --no-daemon
./gradlew testDebugUnitTest --tests com.atomlink.aoabridge.remoteid.RemoteIdManagerTest --no-daemon
```

---

## Security notes

- The MAVLink UDP listener, TCP bridge, and RTSP server are unauthenticated and
  bind to all interfaces. Only run this on a network you control.
- Anyone who can reach port `14550` can issue MAVLink commands, including arm,
  takeoff, and mission start.
- The RTSP stream is unencrypted and carries the live camera feed.
- The app runs as a foreground service (special-use subtype: *USB bridge for RC
  telemetry and control*) and holds a partial wake lock plus a high-perf Wi-Fi
  lock while the bridge is running.

---

## Project layout

```
app/src/main/java/com/atomlink/aoabridge/
  AoABridgeService.kt        service wiring, USB TX queue, telemetry/mission/RID ownership
  mavlink/                   UDP server, heartbeat, command intake, JSONL logger, state
  mission/                   MAVLink mission protocol, waypoint uploader, Potensic frames
  remoteid/                  Remote ID transport + Potensic RID protocol
  telemetry/                 inner-frame parser, models, observer
  video/                     H.264 decode/encode relay, RTSP/RTP server, GL pipeline
app/src/test/                unit tests
```

Internal development notes (current behavior, do-not-regress rules, runtime
validation checklists) live in `AGENTS.md` and `TODO.md`.

---

## About this experiment

Most of this Kotlin codebase was written by Qwen 3.6 running locally on an
RTX 3090, with some parts handled by cloud models. The prompt was simple:
mirror the Python bridge implementation into an Android app, using the Python
code as the oracle. I have not read any of the Kotlin myself. It works. YOLO.

---

## License

Copyright (C) atomlink contributors.

This program is free software: you can redistribute it and/or modify it under
the terms of the **GNU Affero General Public License v3.0** as published by the
Free Software Foundation. See [`LICENSE`](LICENSE) for the full text.

This program is distributed in the hope that it will be useful, but WITHOUT ANY
WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
PARTICULAR PURPOSE.
