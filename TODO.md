# Android TODO

Outstanding work for the Android AoA bridge.

This list is intentionally biased toward **runtime-validated next steps**, not
just code ideas.

---

## Highest priority

### 1. Validate QGC control actions on real hardware

These were implemented or recently fixed and should be re-verified on-device.

- [x] `MAV_CMD_NAV_TAKEOFF` works from QGC
- [x] QGC land via `DO_SET_MODE LAND (custom_mode=9)` works
- [ ] QGC return-to-home works (RTL works, smart RTL didn't do anything)
  - verify whether QGC sends:
    - `MAV_CMD_NAV_RETURN_TO_LAUNCH`, or 
    - `MAV_CMD_DO_SET_MODE` with `custom_mode=6`, or
    - `MAV_CMD_DO_SET_MODE` with `custom_mode=20` (Smart RTL)
  - confirm Android sends the Potensic RTH frame
  - collect `mavlink-*.jsonl` if behavior differs from expectations
- [ ] Re-test arm/disarm after the newer control changes
  - confirm fake armed-state heartbeat behavior still satisfies QGC

### 2. Finish real-device mission-start / pause-resume validation

Mission upload is working, but end-to-end runtime validation of the start and
mission-control paths is still the main open item.

- [ ] Validate full mission-start path on-device after the command-compat fixes
  - `DO_SET_MODE GUIDED` ACKed
  - temporary heartbeat `custom_mode=4`
  - `DO_SET_MODE AUTO` or `MISSION_START` accepted
  - Potensic waypoint start K-frame sent
  - mission actually begins on the drone
- [ ] Validate `DO_PAUSE_CONTINUE` on-device
  - pause stops the mission and disables camera trigger
  - resume sends mission start with the expected `start_index`
  - pause → fresh `MISSION_START`/`AUTO` → later resume does **not** reuse a stale index
- [ ] Validate `DO_SET_MISSION_CURRENT` on-device
  - `reset=0` is ACKed as a no-op
  - `reset>=1` routes through the pause path the same way as Python
- [ ] Validate proactive QGC video discovery on-device
  - QGC auto-discovers the RTSP stream without needing an explicit request
  - `VIDEO_STREAM_INFORMATION` / `VIDEO_STREAM_STATUS` show up in `mavlink-*.jsonl`
- [ ] If mission start still does not begin, compare Android behavior against
      Python around pre-start camera preparation

### 3. Fix waypoint-photo-action mission parity

Do **not** focus on interval/timelapse first.
The current focus is only **waypoint photo actions**.

Likely next parity item:

- [ ] Mirror Python’s pre-start photo-mode priming for missions with waypoint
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

- [ ] Confirm `MISSION_CURRENT` emits during execution
- [ ] Confirm `MISSION_ITEM_REACHED` emits on waypoint transitions
- [ ] Confirm completion reaches QGC cleanly
- [ ] Confirm completion corroboration works from:
  - waypoint stop ACK
  - waypoint-mode exit
  - timeout fallback

---

## Medium priority

### 6. Improve mission observability

Current logging is much better than before, but there is still a small polish gap.

- [ ] Optionally wire `MissionProgressTracker.Event.completionSource` through to
      explicit mission-completion JSONL records everywhere
- [ ] Continue keeping mission replies on the synchronized MAVLink send path
      to avoid socket races/regressions

### 7. Broaden MAVLink status coverage for QGC

Current telemetry is much better than before, but there is still room for more
QGC-friendly status detail.

- [ ] Add other low-cost QGC-friendly status fields as needed
- [ ] Re-check whether any QGC warnings disappear once more status is present
- [ ] Consider any small parity/status emitters that runtime logs show QGC still wants

### 8. Add another parity fixture / telemetry sample

- [ ] Expand Android-side parity expectations where useful

---

## Lower priority polish

### 9. Improve in-app status display

Keep networking/UI minimal unless it helps debugging.

- [ ] Optionally show phone IP
- [ ] Optionally show `UDP :14550`
- [ ] Optionally show `RTSP :8554`
- [ ] Optionally show active QGC endpoint

### 10. Cleanup / maintenance

- [ ] Decide whether `MavlinkKotlinCompileProbe.kt` should be removed or repurposed
- [ ] Replace reflection-based peer detection in `MavlinkUdpServer.kt` if the
      library later exposes a cleaner API
- [ ] Keep Android docs in sync with actual validated behavior

---

## Quick runtime debugging checklist

When something “does not work,” check in this order:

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
- [ ] Then test **RTH** from QGC on-device
- [ ] Then retry a **mission with waypoint photo actions** and compare Android
      behavior with Python’s pre-start photo-mode priming



--- figure out why video "tears" during movement at times
