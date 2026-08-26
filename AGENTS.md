# AGENTS.md — `atomlink_android/`

Active production Android AoA/MAVLink bridge notes for continuing development.

This file is intentionally practical: it records the current behavior, the
important compatibility quirks, and the quickest ways to validate changes.

Also see [`TODO.md`](TODO.md) for the current outstanding Android tasks.

---

## Scope

This repo is the recommended production Android transport path for the workspace.
It hosts the phone-side AoA bridge and now also a growing subset of MAVLink,
mission, and Remote ID behavior.

Do not confuse this repo with `../atomlink_python/android/`, which is retained as a reference/stale copy in this workspace.

Keep the existing USB/TCP/AoA forwarding path intact while extending Android.
When reasoning about bridge semantics, use the Python bridge as the oracle.
Do **not** invent new semantics when Python already defines them.

---

## Current Android status

As of the latest validated work, Android now supports:

- phone-hosted MAVLink UDP listener on `:14550`
- local telemetry display in-app
- broad MAVLink telemetry + discovery emission to QGC
- mission upload from QGC
- mission start / pause / resume handling
- mission progress emission
- mission completion corroboration
- mission/MAVLink JSONL logging
- Remote ID read/write transport and logging
- key QGC mission/control compatibility behaviors

### Important QGC-compatible command behavior already implemented

Android currently handles these MAVLink control paths:

- `MAV_CMD_DO_SET_MODE`
  - `GUIDED (4)` → ACK accepted + temporary heartbeat `custom_mode=4`
  - `AUTO (3)` → mission-start compatibility path
  - `RTL (6)` and `SMART_RTL (21)` → dispatch Potensic RTH command
  - `LAND (9)` → dispatch Potensic land command
  - `LOITER (5)` → ACK accepted no-op
- `MAV_CMD_COMPONENT_ARM_DISARM`
  - ACK accepted
  - fake armed/disarmed heartbeat state for QGC compatibility
- `MAV_CMD_MISSION_START`
  - ACK accepted immediately (terminal ACK, not `IN_PROGRESS`)
  - real mission success/failure is confirmed from telemetry/logging, not by a later ACK
- `MAV_CMD_DO_PAUSE_CONTINUE`
  - pause stops the mission, disables camera trigger, and stores telemetry-sourced resume index
  - resume restarts from the stored index with Python-oracle-compatible reject ordering
- `MAV_CMD_DO_SET_MISSION_CURRENT`
  - `reset=0` → ACK accepted no-op
  - `reset>=1` → routes through the pause path for Python parity
- `MAV_CMD_NAV_TAKEOFF`
  - dispatch Potensic takeoff command frame
  - ACK accepted
- `MAV_CMD_NAV_LAND`
  - dispatch Potensic land command frame
  - ACK accepted
- `MAV_CMD_NAV_RETURN_TO_LAUNCH`
  - dispatch Potensic RTH command frame
  - ACK accepted

### Important QGC quirk discovered during runtime validation

QGC does **not** always use direct NAV commands.
For example:

- landing from QGC was observed as `DO_SET_MODE custom_mode=9` (LAND), **not** `NAV_LAND`
- mission start often begins with `DO_SET_MODE GUIDED`, then `DO_SET_MODE AUTO` or `MISSION_START`

Do not assume a UI action maps to the obvious MAVLink command. Always confirm in
`mavlink-*.jsonl`.

---

## Key files

### Service / wiring
- `app/src/main/java/com/atomlink/aoabridge/AoABridgeService.kt`
  - top-level service wiring
  - owns USB TX queue, telemetry observer, mission handler, Remote ID manager

### MAVLink
- `app/src/main/java/com/atomlink/aoabridge/mavlink/MavlinkUdpServer.kt`
  - UDP listener on `14550`
  - heartbeat generation
  - command intake
  - client lock-on behavior
  - temporary mode override / armed override behavior
- `app/src/main/java/com/atomlink/aoabridge/mavlink/MavlinkJsonlLogger.kt`
  - MAVLink JSONL logs
- `app/src/main/java/com/atomlink/aoabridge/mavlink/MissionProgressTracker.kt`
  - `MISSION_CURRENT`
  - `MISSION_ITEM_REACHED`
  - mission completion corroboration

### Mission
- `app/src/main/java/com/atomlink/aoabridge/mission/MissionProtocolHandler.kt`
  - MAVLink mission protocol + command handling
  - central QGC compatibility logic
- `app/src/main/java/com/atomlink/aoabridge/mission/WaypointUploader.kt`
  - sends Potensic mission frames
  - waits for telemetry confirmations
- `app/src/main/java/com/atomlink/aoabridge/mission/WaypointProtocol.kt`
  - low-level Potensic mission / command frame builders
- `app/src/main/java/com/atomlink/aoabridge/mission/MissionDebugJsonlLogger.kt`
  - mission / K-frame / Remote ID JSONL logs

### Remote ID
- `app/src/main/java/com/atomlink/aoabridge/remoteid/RemoteIdManager.kt`
- `app/src/main/java/com/atomlink/aoabridge/remoteid/RemoteIdProtocol.kt`

### Telemetry parsing
- `app/src/main/java/com/atomlink/aoabridge/telemetry/InnerFrameParser.kt`
- `app/src/main/java/com/atomlink/aoabridge/telemetry/TelemetryModels.kt`
- `app/src/main/java/com/atomlink/aoabridge/telemetry/TelemetryObserver.kt`

### Video / RTSP / preview
- `app/src/main/java/com/atomlink/aoabridge/video/PhoneVideoController.kt`
  - top-level video owner for preview + RTSP
  - feeds `VideoIdrCoordinator` with parsed frame activity
  - periodic stats now include decoder init/reinit/release/overflow/starvation counters and last init/release reasons
- `app/src/main/java/com/atomlink/aoabridge/video/PreviewBootstrapper.kt`
  - preview restart bootstrap (`preview off` → `LiveViewParams` → `preview on` → immediate `0x1200/0xD9` IDR)
- `app/src/main/java/com/atomlink/aoabridge/video/VideoIdrCoordinator.kt`
  - bootstrap retry loop at 1 Hz after the bootstrapper's initial IDR
  - recovery retry loop sends its first IDR immediately, then retries at 1 Hz while video input still looks alive
  - recovery stops on fresh SPS/VPS or after input-idle timeout (`video_input_idle`), not just on a small fixed retry cap
- `app/src/main/java/com/atomlink/aoabridge/video/DecoderController.kt`
  - `MediaCodec` lifecycle, parameter-set caching, watchdog recovery, queue backpressure
  - queue overflow drains now trigger `onDecoderRecoveryRequested("queue_overflow")`
  - watchdog stalls trigger `onDecoderRecoveryRequested("stall_timeout")` and log codec release/reinit reasons
- `app/src/main/java/com/atomlink/aoabridge/video/H264PassthroughController.kt`
  - source H.264 access-unit assembly + SPS/PPS caching for passthrough RTSP
- `app/src/main/java/com/atomlink/aoabridge/video/RtspServer.kt`
  - RTSP DESCRIBE/SETUP/PLAY/TEARDOWN
  - interleaved TCP (`RTP/AVP/TCP`) is the default supported RTSP transport
  - UDP RTSP `SETUP` is rejected with `461 Unsupported Transport` so clients like QGC/ffplay fall back to TCP
  - passthrough late-join gate still requests source keyframes on PLAY and on source-switch-to-passthrough

Capture-driven parser notes (2026-07):
- Android now routes the common FE-wire keys seen in `atom_captures/`, including
  `0x0502` (home point), `0x0602/0x0702` (flight log / flight record path),
  `0x0A02` (cv1 flight settings), `0x0D02` (no-fly zone), `0x1402`
  (RC bind result), `0x1502` (waypoint progress), `0x1517` (FPV status),
  and `0x1000` (empty marker).
- `0x5c00` is still only classified structurally as a high-rate heartbeat-like
  FE frame; semantics are not yet decoded.
- AoA `0x33` remains an unresolved 64-byte binary stream.

---

## Potensic command frames currently mirrored from Python

These are intentionally mirrored from the Python bridge.
If behavior changes, update both sides deliberately.

- Takeoff:
  - `fffd08000103048d00010183`
- Land:
  - `fffd08000103048f00020182`
- Return-to-home:
  - `fffd0800010304000003010c`

When adding future simple flight commands, prefer mirroring Python’s exact bytes
unless there is strong runtime evidence they need to differ.

---

## Mission semantics to preserve

### ACK semantics
For QGC compatibility, Android should usually match Python:

- `MISSION_START` gets immediate terminal `COMMAND_ACK(..., ACCEPTED)`
- do **not** send `IN_PROGRESS` and then a later terminal `COMMAND_ACK`
  unless you have hard evidence QGC expects that specific pattern

The real success/failure of mission start is derived from Potensic telemetry and
logged in mission JSONL.

Mission upload `MISSION_ACK` is intentionally delayed until the Potensic waypoint
upload succeeds or fails. QGC only waits about 1500ms after the final item, so
Android sends duplicate final `MISSION_REQUEST_INT` keepalives while the Potensic
upload is still in progress; QGC resends the already-sent final item and keeps
waiting for the final truthful `MISSION_ACK`.

### Mission start confirmation sources
Mission start is considered confirmed from:

- task ACK success
- progress change / route change
- entering waypoint mode in flight-state telemetry

### Mission completion corroboration
Final waypoint arrival alone is a soft signal. Completion should be corroborated
by one of:

- waypoint stop ACK success
- waypoint-mode exit
- timeout fallback

### Mission upload compatibility
Keep support for incoming/upload items:

- `MISSION_ITEM_INT`
- legacy `MISSION_ITEM`

Outbound item requests intentionally use only `MISSION_REQUEST_INT`; sending both
`MISSION_REQUEST_INT` and legacy `MISSION_REQUEST` makes QGC answer twice and
resend every mission item.

### `mission_type` compatibility matters
QGC performs follow-up empty uploads for:

- `FENCE`
- `RALLY`

ACKs and requests must preserve the requested `mission_type`, or QGC rejects the
upload as malformed.

---

## Remote ID policy

The current policy is:

- QGC / MAVLink is the RID source of truth
- Android is bridge / transport / logging only
- there is **no** permanent phone-owned RID UI
- `ACTION_REMOTE_ID_READ` remains as a debug hook

### Current RID flow
- service startup automatically sends Potensic RID READ (`cmd=0x1200`, `sub=0x73`)
- if no RID config is known, RID READ is retried when media-channel RX (`FE msg_id=0x0012`) first appears after startup
- RID READ does not require the official-app-adjacent media probes (`0xEC`, `0x26`, `0x7D`); session `143214` validated media-ready timing alone
- readback is parsed from `cmd=0x1200`, `sub=0x73`
- readback becomes the baseline Potensic config
- QGC-provided identity updates are overlaid onto that baseline
- if a write arrives before config is known, Android defers it and flushes it
  after readback arrives

### Current RID constraints
- blank region defaults to `US`
- blank/zero readback `ridType` must not clobber product type to `0`
- for `US`, blank `registry_id` still blocks Potensic RID WRITE
- `BasicId.uasId` is kept as Potensic `self_id`

Do not reintroduce a phone settings UI unless explicitly requested.

---

## Logging and diagnostics

### App-private logs
Logs live under app-private storage:

- `/data/data/com.atomlink.aoabridge/files/logs/`
- `/data/user/0/com.atomlink.aoabridge/files/logs/`

App id:

- `com.atomlink.aoabridge`

### Recommended log retrieval
Use one of:

- in-app **Share Logs**
- `adb shell run-as com.atomlink.aoabridge ls -l files/logs`
- `adb exec-out run-as com.atomlink.aoabridge sh -c 'cat files/logs/<file>.jsonl' > /tmp/<file>.jsonl`
- `adb exec-out run-as com.atomlink.aoabridge sh -c 'cd files/logs && tar -cf - .' > atomlink-logs.tar`

Plain `adb pull /data/user/0/...` will fail with permission denied.

### Compact video status log

`PhoneVideoController` emits a compact `video_status:` line every ~5s alongside
the verbose `Video stats:` line. Fields: `bytes_per_sec`, `codec_config`,
`last_idr_age_ms`, `rtsp_client_connected`, `last_reason`, `reason_age_ms`,
`no_marker_window`, `no_marker_bytes_window`, `mode`, `source_codec`.

```bash
adb logcat -v time PhoneVideoController:I '*:S' | grep video_status
```

Use this first to classify a video failure before reading verbose stats:

- `bytes_per_sec=0` → source not sending / RC-drone link.
- `codec_config=false` with `bytes_per_sec>0` → h12/param-set problem.
- `rtsp_client_connected=false` → client-side problem, not source.
- `last_reason=h12_gap|h12_wrap|queue_overflow|stall_timeout|video_input_idle`
  → which recovery path last fired.

### Debug raw source-video dump

Disabled by default. Bounded to 256 MiB per session, written on a dedicated
writer thread so it cannot block USB RX. Extension picked from detected codec
(`.h264` / `.h265`).

Enable/disable at runtime:

```bash
adb shell am startservice -a com.atomlink.aoabridge.VIDEO_DUMP_TOGGLE --ez video_dump_enabled true com.atomlink.aoabridge/.AoABridgeService
adb shell am startservice -a com.atomlink.aoabridge.VIDEO_DUMP_TOGGLE --ez video_dump_enabled false com.atomlink.aoabridge/.AoABridgeService
```

Pull + inspect (must use `run-as`):

```bash
adb shell run-as com.atomlink.aoabridge sh -c 'rm -f files/video-dump/*'
adb shell am startservice -a com.atomlink.aoabridge.VIDEO_DUMP_TOGGLE --ez video_dump_enabled true com.atomlink.aoabridge/.AoABridgeService
# ... reproduce the failure (~30s) ...
adb shell am startservice -a com.atomlink.aoabridge.VIDEO_DUMP_TOGGLE --ez video_dump_enabled false com.atomlink.aoabridge/.AoABridgeService
adb shell run-as com.atomlink.aoabridge ls -l files/video-dump
adb exec-out run-as com.atomlink.aoabridge sh -c 'cat files/video-dump/source-*.h264' > /tmp/source.h264
ffprobe -v error -show_streams /tmp/source.h264
ffplay -autoexit /tmp/source.h264
```

Two gotchas that cost us a session (2026-08-26):

- **Clear `files/video-dump/*` before enabling.** `cat source-*.h264` globs
  every file in the dir, so stale captures from earlier sessions get
  concatenated into one blob; frame indices then no longer map to a single
  capture and the analysis lies. The `rm -f` above is mandatory.
- **Pull logcat in the same window.** The gap/drop timestamps you need to
  correlate against the dump live in logcat, and the buffer rotates them out
  within minutes. Run `tools/adb-pull-logs.sh` immediately after disabling
  the dump.

Use this to answer "is the source H.264/H.265 stream valid before RTSP?" See
`atom_docs/docs/plans/2026-08-25-minimal-rtsp-stability-plan.md`.

### Log types
- `mavlink-*.jsonl`
  - inbound/outbound MAVLink
  - use this first to see what QGC actually sent
  - since 2026-08-11 also carries `mavlink_command_dispatched` records that
    summarize inbound command → `consumed_by_builtin` → ACK result/source
    component → Potensic frame tags emitted at the builtin layer. See
    `atom_docs/docs/plans/2026-08-11-mavlink-dispatch-trace-and-analyzer.md`.
- `mission-*.jsonl`
  - Potensic K-frames for mission and Remote ID
  - mission lifecycle logging
  - start-confirmation and failure reasons

### Dispatch/ACK anomaly analyzer

```bash
python3 /home/tj/code/atom2/atomlink_python/tools/analyze_mavlink_dispatch.py <mavlink-*.jsonl>
python3 /home/tj/code/atom2/atomlink_python/tools/analyze_mavlink_dispatch.py --detailed <mavlink-*.jsonl>
```

Detects two classes of bug this tree keeps hitting: inbound commands with no
ACK (missing-handler bugs like `f7016dc`) and ACKs with wrong source
component (routing bugs like `f1c4cc5`). Exit code 0 if no anomalies, 1
if any.

### Practical debugging rule
If a QGC button “does nothing”, check `mavlink-*.jsonl` before touching code.
Very often the issue is that QGC sent a different command than expected.

Examples already observed:

- mission start path using `DO_SET_MODE GUIDED` then `AUTO`
- landing via `DO_SET_MODE LAND`

---

## Build / test workflow

Run from the repo root:

```bash
./gradlew testDebugUnitTest --no-daemon
./gradlew assembleDebug --no-daemon
```

Useful focused runs:

```bash
./gradlew testDebugUnitTest --tests com.atomlink.aoabridge.mission.MissionProtocolHandlerTest --no-daemon
./gradlew testDebugUnitTest --tests com.atomlink.aoabridge.mission.WaypointUploaderTest --no-daemon
./gradlew testDebugUnitTest --tests com.atomlink.aoabridge.remoteid.RemoteIdManagerTest --no-daemon
```

Nix/SDK warnings about inconsistent Android SDK package locations are currently
non-fatal and expected in this environment.

---

## Runtime validation checklist

When validating with QGC on-device, verify these separately:

### Basic command compatibility
- arm/disarm
- takeoff
- land
- return-to-home

### Mission flow
- upload succeeds
- empty GeoFence/Rally phases succeed
- `DO_SET_MODE GUIDED` gets ACKed
- heartbeat temporarily shows `custom_mode=4`
- `DO_SET_MODE AUTO` or `MISSION_START` gets accepted
- Potensic mission start frame is sent
- `MISSION_CURRENT` / `MISSION_ITEM_REACHED` emit
- completion transitions to complete

### Remote ID flow
- startup RID READ is sent
- RID readback is parsed
- ODID component `236` is visible to QGC
- QGC ODID updates trigger Potensic RID WRITE

### Video flow
- startup bootstrap restarts preview and sends an immediate source IDR
- recovery IDR starts immediately on:
  - decoder stall (`stall_timeout`)
  - decoder-queue overflow (`queue_overflow`)
  - H12/source frame loss (`h12_gap`, `h12_wrap`) once decoder recovery is considered ready
- repeated recovery retries continue at 1 Hz while parsed video input is still arriving
- SPS/VPS arrival stops bootstrap/recovery retries
- periodic logcat stats expose:
  - `decoder_inits`, `decoder_reinits`, `decoder_releases`
  - `decoder_overflows`, `decoder_starvations`
  - `decoder_last_init_reason`, `decoder_last_release_reason`
- validate recovery with logcat by looking for reasons such as:
  - `queue_overflow`
  - `stall_timeout`
  - `h12_gap`
  - `h12_wrap`
  - `sps_or_vps_seen`
  - `video_input_idle`

---

## Current known gaps / next likely work

These are the most likely follow-ups:

1. **Mission start runtime parity on real devices**
   - upload now works
   - command compatibility improved
   - but start confirmation still depends on what Potensic telemetry actually reports

2. **Waypoint photo-action parity**
   - do not focus on interval/timelapse first unless needed
   - likely next parity item is Python’s pre-start camera single-shot/photo-mode priming

3. **Mission completion JSONL polish**
   - `MissionProgressTracker` already knows completion source
   - optional: wire that through to explicit mission completion log records everywhere

4. **Telemetry semantic gaps from captures**
   - FE `0x5c00` is still unresolved beyond “heartbeat-like / high-rate”
   - AoA `0x33` is still unresolved beyond “repeating 64B binary stream”
   - keep Android naming/status claims aligned with capture evidence (`confirmed` vs `inferred`)

5. **Broader MAVLink status coverage**
   - richer status for QGC where runtime logs show it still helps
   - fill any remaining small/status-only parity gaps driven by real QGC behavior

6. **Video recovery runtime validation**
   - confirm the `queue_overflow` / `stall_timeout` / `h12_gap` / `h12_wrap` / `video_input_idle` paths on real devices
   - verify the smarter recovery policy improves recovery without spamming IDRs during hard disconnects

7. **Network/UI polish**
   - optional phone IP display
   - connected QGC endpoint display

---

## Manual control — design notes (not yet implemented)

`MANUAL_CONTROL` / `RC_CHANNELS_OVERRIDE` stick forwarding from QGC is planned
but not yet implemented in Android. The Python bridge has this behavior; it is
**not shipped** in the APK because it requires custom RC firmware that most
users won't have.

### Why custom firmware is needed

The RC's STM32 (IC2) constantly reads physical RC sticks and sends Slink stick
frames over UART to the drone at ~50 Hz. Without a firmware patch, if the
bridge also injects `MANUAL_CONTROL` stick frames from QGC, both sources reach
the drone simultaneously — the physical RC and MAVLink fight each other for
control. Sending conflicting stick inputs to the drone is unsafe.

The custom firmware patch adds a PD2-button toggle gate at `0x0800c2d6` that
can suppress IC2's stick frames when MAVLink injection is active. Boot default
is safe (`uart_tx_enabled = 1`, manual RC control works normally).

### Planned Mode 1 vs Mode 2 detection

The bridge will detect whether raw `RCStickValues` telemetry is present:

- **Mode 1** (sticks suppressed, custom firmware): `snap.rc_sticks is None` —
  QGC has full joystick authority via `MANUAL_CONTROL`. Arm/disarm from QGC
  work. This is the normal mode for QGC-controlled flight.
- **Mode 2** (sticks streaming, stock firmware): `snap.rc_sticks is not None` —
  physical RC owns control. `MANUAL_CONTROL` and `RC_CHANNELS_OVERRIDE` from
  QGC are dropped. Arm/disarm from QGC are rejected with
  `MAV_RESULT_DENIED`. Mission, camera, gimbal, telemetry, and Remote ID all
  work normally.

When implemented, `MavlinkUdpServer` will emit `manual_control_enabled` in the
heartbeat based on this detection (`true` in Mode 1, `false` in Mode 2).



---

## Important do-not-regress behaviors

- Do not revert `MISSION_START` back to `IN_PROGRESS` + delayed final ACK.
  QGC timed out on that.
- Do not remove `mission_type` preservation for `FENCE`/`RALLY`.
- Do not remove the fake armed heartbeat override.
  QGC arm/start flows depend on it.
- Do not assume land/RTL always arrive as direct NAV commands.
  QGC may use `DO_SET_MODE`.
- Do not reintroduce app-owned RID config UI unless explicitly requested.
- Do not assume app-private logs are directly pullable without `run-as` or Share Logs.
- Do not remove RTSP `PLAY` → source keyframe request behavior or the local post-gap encoder sync-frame recovery without replacement runtime evidence.
- Do not enable the raw video dump by default; it must stay off outside debug sessions and must never run on the USB reader thread's blocking path.

---

## If resuming after a long gap

Start here:

1. read this file
2. inspect latest Android JSONL logs from a real run
3. compare with Python bridge behavior
4. run:
   ```bash
   ./gradlew testDebugUnitTest assembleDebug --no-daemon
   ```
5. only then make the next runtime-driven change

The biggest risk in this tree is not build failure; it is subtle QGC / Potensic
behavior drift. Prefer runtime evidence over assumptions.

---

## About the Atom 2 drone

The drone is more capable than it looks:

- **Linux 5.10** running on a HiSilicon HI3519DV500 (aarch64) SoC in the camera
  module
- **Integrated NPU** running ML models for obstacle avoidance, subject tracking,
  and cinematic shot modes (Circle, Screw, Comet, Skyward, Hitchcock, etc.)
- **13 AI camera modes** — automated cinematic sequences controllable via Slink
  protocol
- **8-slot 1VN mode** — native multi-drone architecture in the RC firmware
- **AR8030 datalink** — custom RC↔drone communication protocol
- **GD32F470VG flight controller** — ARM Cortex-M4, 128KB flash, waypoint agent
  with 16KB stack
- **ESC firmware** with tunable PID profiles (P/I/D values modifiable via OTA)

This is a full Linux-based drone with ML inference, not a simple microcontroller
platform. The bridge sits on top of a surprisingly rich stack.
