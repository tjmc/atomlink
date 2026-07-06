# Waypoint Protocol

This document describes the Potensic waypoint (mission) protocol as implemented
by the atomlink Android bridge. Mirrors the Python bridge in
`atomlink_python/src/atomlink/mission/waypoint_bridge.py`.

---

## 255-Waypoint Limit

**The drone accepts at most 255 Potensic waypoints per mission.** This is a hard
firmware limit enforced by the drone's waypoint agent (GD32F470VG FCS).

This is **not 1:1 with MAVLink mission items**. The MAVLink `MISSION_COUNT` can
be larger because many MAVLink commands are control directives, not waypoints.
Only `NAV_WAYPOINT` items become Potensic waypoints — everything else is
normalized away or consumed as metadata:

- `NAV_TAKEOFF` — skipped (sets `requires_takeoff` flag)
- `NAV_RETURN_TO_LAUNCH` — consumed as `finish_action`
- `DO_CHANGE_SPEED` — consumed as speed state
- `DO_MOUNT_CONTROL` / `DO_GIMBAL_MANAGER_PITCHYAW` — consumed as gimbal state
- `DO_DIGICAM_CONTROL` / `IMAGE_START_CAPTURE` — attached as action to preceding waypoint
- `DO_SET_CAM_TRIGG_DIST` / `DO_SET_CAM_TRIGG_INTERVAL` — consumed as trigger config
- Leading home item (`seq=0`, `current=1`) — skipped entirely

So a MAVLink mission with 100 items might produce only 60 Potensic waypoints.

The limit exists because the drone protocol uses `uint8` (single byte) for all
waypoint count and index fields:

| Field | Location | Wire Type |
|-------|----------|-----------|
| `count` | WaypointHeadBean offset 8 | `uint8` (0–255) |
| `start_index` | WaypointHeadBean offset 9 | `uint8` (1-based, 0–255) |
| `num_waypoints` | WaypointDataBean offset 0 | `uint8` (0–255) |
| `start_index` | WaypointDataBean offset 1 | `uint8` (1-based, 0–255) |
| `start_index` | WaypointTask payload offset 11 | `uint8` (1-based, 0–255) |

Both the Android bridge (`WaypointProtocol.encodeHead()`) and the Python bridge
(`encode_head()`) clamp the count to `[0, 255]` before encoding. If a MAVLink
mission exceeds 255 navigation waypoints, the mission is **rejected during
normalization** — the bridge does not silently truncate.

---

## Protocol Layers

```
MAVLink MISSION_ITEM_INT
    → NormalizedWaypoint (bridge-side model)
        → WaypointBean (32 bytes, drone wire format)
            → WaypointHeadBean / WaypointDataBean
                → K-Protocol frame (0xFF 0xFD magic)
                    → AoA wrapper (type 0x15 for media)
                        → USB / TCP transport
```

---

## K-Protocol Frame Format

```
FF FD [LEN_LE_2B] [CMD_LE_2B] [SUB_1B] [PAYLOAD_N] [XOR_CHECKSUM_1B]
```

- **LEN**: little-endian uint16, covers CMD(2) + SUB(1) + PAYLOAD(N) + CKSUM(1)
- **CMD**: little-endian uint16 command word
- **SUB**: single-byte sub-command (present for media and flight-ctrl commands)
- **CKSUM**: XOR of all bytes from LEN through PAYLOAD (inclusive)

### Command Words

| Command | Hex | Sub | Purpose |
|---------|-----|-----|---------|
| `CMD_MEDIA` | `0x1200` | `0x80` | Waypoint head (mission metadata) |
| | | `0x81` | Waypoint data (batch of waypoints) |
| | | `0x84` | Waypoint clear (delete mission) |
| | | `0x1A` | Camera PRO params (timelapse trigger) |
| | | `0x51` | Take photo |
| | | `0x50` | Start/stop video recording |
| `CMD_FLIGHT_CTRL` | `0x0301` | `0x1A` | Waypoint task (start/stop mission) |

AoA type `0x15` (camera/media channel) is used for `CMD_MEDIA` frames.
AoA type `0x14` (control channel) is used for `CMD_FLIGHT_CTRL` frames.

---

## Waypoint Head (SUB_WAYPOINT_HEAD = 0x80)

Sent first to announce the mission. 14-byte payload:

| Offset | Size | Field | Description |
|--------|------|-------|-------------|
| 0 | 8 | `mission_id` | Little-endian int64, unique mission identifier |
| 8 | 1 | `count` | **uint8** — total waypoint count (0–255) |
| 9 | 1 | `start_index` | **uint8** — 1-based start index (0–255) |
| 10 | 1 | `finish_action` | 0=hover, 1=land, 2=return, 3=back |
| 11 | 1 | `lost_action` | 0=return, 3=keep |
| 12 | 2 | `head_len` | Little-endian int16, always 32 |

The drone responds with a head ACK parsed from telemetry (`cmd=0x1200`,
`sub=0x80` ACK frame).

---

## Waypoint Data (SUB_WAYPOINT_DATA = 0x81)

Sent in batches after the head. Payload is `2 + 32*N` bytes:

| Offset | Size | Field | Description |
|--------|------|-------|-------------|
| 0 | 1 | `num_waypoints` | **uint8** — waypoints in this batch (0–255) |
| 1 | 1 | `start_index` | **uint8** — 1-based index of first WP in batch |
| 2+ | 32×N | waypoint records | WaypointBean records, 32 bytes each |

### Batch Size

Waypoints are uploaded in batches of **10** (`WAYPOINT_BATCH_SIZE`). Each batch
is sent as a separate K-protocol frame and waits for a telemetry ACK before
sending the next batch. This keeps individual frames small and allows the drone
to NACK a specific batch.

### Data ACK / NACK

After each data frame, the bridge waits for a telemetry ACK:

- **ACK success**: advance to next batch
- **ACK NACK with advanced `start_index`**: drone accepted through `start_index`,
  resume from there
- **ACK NACK at same offset**: genuine failure, retry (up to 3 times)
- **No ACK**: retry (up to 3 times), then fail

---

## WaypointBean (32 bytes)

The drone's native waypoint record format. Little-endian throughout:

| Offset | Size | Field | Description |
|--------|------|-------|-------------|
| 0 | 4 | `lat_e7` | int32, latitude × 10⁷ |
| 4 | 4 | `lng_e7` | int32, longitude × 10⁷ |
| 8 | 2 | `alt_dm` | int16, altitude in decimeters (0–32767 = 0–3276.7m) |
| 10 | 1 | `speed_dms` | **uint8**, speed in dm/s (0–255 = 0–25.5 m/s) |
| 11 | 1 | `poi_type` | 0 = no POI |
| 12 | 1 | `yaw_type` | 0 = absolute yaw |
| 13 | 2 | `yaw_deg` | int16, yaw angle in degrees (-32768 to 32767) |
| 15 | 1 | `gimbal_type` | 0 = absolute, 2 = used when pitch is non-zero |
| 16 | 1 | `gimbal_pitch` | int8, gimbal pitch in degrees (-90 to 0) |
| 17 | 1 | `action` | 0=none, 1=photo, 2=rec_start, 3=rec_stop |
| 18 | 1 | `hover_time` | **uint8**, hover duration in seconds (0–255) |
| 19 | 1 | `zoom_type` | 0 = absolute |
| 20 | 2 | `zoom_ratio` | int16, zoom × 10 (10 = 1.0×) |
| 22 | 4 | `poi_lat_e7` | int32, POI latitude (unused, 0) |
| 26 | 4 | `poi_lng_e7` | int32, POI longitude (unused, 0) |
| 30 | 2 | `poi_alt_dm` | int16, POI altitude (default 500 = 50.0m) |

### Per-Waypoint Action vs. Timelapse Trigger

The `action` byte (offset 17) triggers a **hover-and-capture**: the drone
brakes momentarily at the waypoint to take the photo. This is set by
`DO_DIGICAM_CONTROL` or `IMAGE_START_CAPTURE` (single-shot) attached to a
preceding waypoint.

For **continuous in-motion survey capture** (timelapse at fixed intervals),
the bridge uses a mission-wide camera trigger (`CMD_MEDIA` / `SUB_PRO_PARAMS`
= `0x1A`) derived from `DO_SET_CAM_TRIGG_DIST` or
`DO_SET_CAM_TRIGG_INTERVAL`. This runs independently of per-waypoint actions.

---

## Waypoint Task (SUB_WAYPOINT_TASK = 0x1A)

Starts or stops the mission. 12-byte payload:

| Offset | Size | Field | Description |
|--------|------|-------|-------------|
| 0 | 2 | `request_id` | Little-endian uint16, rolling counter |
| 2 | 1 | `is_start` | 1 = start, 0 = stop |
| 3 | 8 | `task_id` | Little-endian int64, matches head's `mission_id` |
| 11 | 1 | `start_index` | **uint8** — 1-based start index (0–255) |

---

## Waypoint Clear (SUB_WAYPOINT_CLEAR = 0x84)

Empty payload. Deletes the current mission from the drone.

---

## MAVLink → Potensic Normalization

The bridge normalizes MAVLink `MISSION_ITEM_INT` messages into Potensic
waypoints. Not all MAVLink commands map directly:

| MAVLink Command | Behavior |
|-----------------|----------|
| `NAV_WAYPOINT` (16) | Becomes a Potensic waypoint |
| `NAV_TAKEOFF` (22) | Skipped as waypoint; sets `requires_takeoff` flag |
| `NAV_RETURN_TO_LAUNCH` (20) | Sets `finish_action=RETURN` if final item; rejected otherwise |
| `DO_CHANGE_SPEED` (178) | Propagates speed state to subsequent waypoints |
| `DO_MOUNT_CONTROL` (205) | Propagates gimbal pitch |
| `DO_GIMBAL_MANAGER_PITCHYAW` (2055) | Propagates gimbal pitch |
| `DO_DIGICAM_CONTROL` (203) | Attaches `ACTION_PHOTO` to preceding waypoint |
| `IMAGE_START_CAPTURE` (2000) | Attaches `ACTION_PHOTO` to preceding waypoint (single-shot only) |
| `DO_SET_CAM_TRIGG_DIST` (206) | Arms mission-wide timelapse trigger |
| `DO_SET_CAM_TRIGG_INTERVAL` (214) | Arms mission-wide timelapse trigger |

### Leading Home Item

If `seq=0`, `current=1`, `command=NAV_WAYPOINT`, and the next item is
`NAV_TAKEOFF`, the first item is treated as a "home" marker and skipped
(not uploaded as a waypoint).

---

## Camera Trigger (Timelapse)

Trigger intervals are computed from distance/speed or set directly:

- **Distance-based**: `interval_ms = (trigger_dist_m / speed_ms) × 1000`
- **Interval-based**: `interval_ms = interval_s × 1000`

Both are clamped to `[2000, 65535]` ms. The firmware validates only that
`intervalMs != 0`; the 2000ms floor is a production safety limit matching the
official Android app.

The timelapse timer starts at **mission start** (not the first survey waypoint)
and runs until explicitly disabled (mission stop, pause, or last-waypoint hook).

---

## Mission Start Confirmation

Mission start is confirmed by one of:

1. **Task ACK** — drone sends an ACK frame for the start command
2. **Progress change** — telemetry shows waypoint progress advancing
3. **Flight state** — drone enters waypoint mode in flight-state telemetry

Mission completion is corroborated by waypoint stop ACK, waypoint-mode exit,
or timeout fallback.

---

## Key Constants

| Constant | Value | Meaning |
|----------|-------|---------|
| `WAYPOINT_BATCH_SIZE` | 10 | Waypoints per data batch |
| `TRIGGER_INTERVAL_MIN_MS` | 2000 | Minimum camera trigger interval |
| `TRIGGER_INTERVAL_MAX_MS` | 65535 | Maximum camera trigger interval |
| `DEFAULT_SURVEY_SPEED_MS` | 5.0 | Default survey speed when not specified |
| `FINISH_HOVER` | 0 | Hover after mission |
| `FINISH_LAND` | 1 | Auto-land after mission |
| `FINISH_RETURN` | 2 | Return-to-home after mission |
| `FINISH_BACK` | 3 | Return to first waypoint after mission |
| `LOST_RETURN` | 0 | Return on signal loss |
| `LOST_KEEP` | 3 | Stay at last waypoint on signal loss |

---

## Reference Files

| File | Purpose |
|------|---------|
| `mission/WaypointProtocol.kt` | K-protocol frame builders, encoders |
| `mission/WaypointUploader.kt` | Upload flow, batch sending, ACK handling |
| `mission/MissionProtocolHandler.kt` | MAVLink command handling, pause/resume |
| `mission/MissionNormalizer.kt` | MAVLink → Potensic normalization |
| `mission/MissionDebugJsonlLogger.kt` | Mission lifecycle JSONL logging |
