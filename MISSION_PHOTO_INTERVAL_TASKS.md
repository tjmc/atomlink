# Mission Photo Interval Fix — Task Tracker

Goal: make QGC survey/photo-interval missions save photos autonomously on the Atom 2 SD card.

Status: **firmware/APK correction implemented locally; needs unit/build verification and field validation**.

---

## Runtime evidence

Latest field run:

- `/tmp/mission_photo_check/mission-20260814-095521.jsonl`
- `/tmp/mission_photo_check/mavlink-20260814-095521.jsonl`
- `/tmp/mission_photo_check/aoa-raw-20260814-095521.jsonl`
- `/tmp/mission_photo_check/logcat-100346.txt`

Observed bridge sequence from the disproven implementation:

```text
camera_trigger_enable_tx payload=0101590f00000000
photo_interval_toggle_tx frame=fffd05000012830296
waypoint_task_start_tx
mission_start_confirmed
...
photo_interval_toggle_tx frame=fffd05000012830296
camera_trigger_disable_tx payload=0100000000000000
```

Mission completed, but camera remained idle:

- `MissionCurrent seq=5 total=5 missionState=COMPLETE`
- Camera heartbeat changed to LAPSE mode: `workMode=1 subMode=1 active=0 interval≈3929 sd=0x1`
- `active` never became `1`
- `CameraCaptureStatus.imageCount` stayed `0`
- No SD-card images

Conclusion: `cmd=0x1200 sub=0x1A` configures LAPSE mode/interval, but does not start capture. The previous `sub=0x83 payload=02` hypothesis is wrong for AtomLink.

---

## Firmware/APK conclusion

Firmware/APK evidence:

- APK `u20.B0()` / `c80.P4()` maps UI take-photo to decimal `81` = `0x51`.
- APK `r40`/`g00` maps decimal `83` = hex `0x53` as the **RC photo-key response/notify**, not `0x83`.
- Drone firmware `Datatransfer_TakePhoto` handles `cmd=0x1200 sub=0x51` and calls the photo manager trigger path.
- Firmware `PHOTOMNG_StartTrigger` configures and starts timed trigger capture when the selected photo mode is a trigger/lapse mode.

Correct mission interval sequence:

1. Configure LAPSE params with existing `cmd=0x1200 sub=0x1A` frame.
2. Start autonomous capture with normal take-photo `cmd=0x1200 sub=0x51` and no payload.
3. Stop/revert with existing LAPSE disable / single-shot config `cmd=0x1200 sub=0x1A`, not a second `0x51`.

Expected start frame bytes:

```text
fffd040000125147
```

---

## Implementation tasks

- [x] Replace disproven `buildPhotoIntervalToggleFrame()` / `0x83 02` with `buildPhotoIntervalStartFrame()` / `0x51`.
- [x] Change `MissionUploader` API from `togglePhotoIntervalCapture()` to `startPhotoIntervalCapture()`.
- [x] In mission start, send: camera LAPSE config (`0x1A`) → photo interval start trigger (`0x51`) → waypoint start.
- [x] On mission failure/pause/clear/completion, do not send a second `0x51`; mark interval stopped and call `disableCameraTrigger()` / single-shot revert.
- [x] Keep direct MAVLink single-photo path using the same `0x51` frame.
- [x] Update JSONL labels: `0x51` remains `take_photo_tx`; `0x53` is `remote_photo_key_tx` if observed.
- [ ] Add/adjust `0xEA` photo-event parsing later for image-count telemetry.

---

## Verification commands

```text
cd /home/tj/code/atom2/atomlink_android && ./gradlew testDebugUnitTest --no-daemon
cd /home/tj/code/atom2/atomlink_android && ./gradlew assembleDebug --no-daemon
```

Latest local results:

- [x] `./gradlew testDebugUnitTest --no-daemon` — passed
- [x] `./gradlew assembleDebug --no-daemon` — passed

---

## Field validation checklist

Expected Android mission log sequence:

```text
camera_trigger_enable_tx
take_photo_tx                  # 0x51, interval start while LAPSE is configured
waypoint_task_start_tx
mission_start_confirmed
...
camera_trigger_disable_tx
```

Expected MAVLink / telemetry:

- [ ] Camera heartbeat shows `mode=1 submode=1 active=1 interval≈requested` while mission is active
- [ ] `CameraCaptureStatus.imageStatus` indicates interval in progress, if parsed
- [ ] `CameraCaptureStatus.imageCount > 0` or `0xEA` photo events appear
- [ ] mission reaches `MissionState.COMPLETE`
- [ ] photos exist on SD card after mission

Red flags:

- [ ] `camera_trigger_enable_tx` without following `take_photo_tx`
- [ ] `take_photo_tx` sent again on mission stop/completion
- [ ] LAPSE mode appears but `active` stays `0`
- [ ] `CameraCaptureStatus.imageCount` remains `0`
- [ ] no photos on SD card despite active LAPSE status
