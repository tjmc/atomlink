---
name: strace-decode
description: Decode strace-captured AoA USB traffic between the Potensic Android app and RC. Use when investigating protocol behavior from captures in atom_captures/ — frame reassembly, command/response tracing, packet inspection.
---

# Strace AoA Traffic Decoder

Decodes strace captures of the Potensic Android app's USB AoA traffic into structured frames: Slink (ff fd), FE (ff fe), XDS wrappers, and AoA channel types.

## Quick Start

```bash
cd /home/tj/code/atom2/atomlink_python

# Summary — frame type counts
python3 tools/aoa_decode_all.py /path/to/capture.log

# Full detail — every frame decoded
python3 tools/aoa_decode_all.py /path/to/capture.log --detail

# JSON output
python3 tools/aoa_decode_all.py /path/to/capture.log --json > /tmp/decoded.json

# Skip video frames (AoA 0x06), filter direction
python3 tools/aoa_decode_all.py /path/to/capture.log --skip-video --direction RX
```

## Capturing Live Traffic

```bash
cd /home/tj/code/atom2/atomlink_python
python3 tools/aoa_sniff.py
```

Pulls strace log from the Android device via adb. Requires root + termux strace.

## Frame Structure

### AoA Frames (K-protocol wrapper)
```
fe 00 00 00 00 00 00 [type] 00 00 00 00 [len_be:4] [payload:N]
```

| AoA Type | Channel |
|----------|---------|
| 0x05 | Camera debug (FE frames, responses) |
| 0x06 | Video (raw H.264/H.265) |
| 0x14 | Control (sticks, heartbeat, commands) |
| 0x15 | Media (camera, Remote ID, waypoints) |
| 0x16 | Drone switching |
| 0x32 | ASCII baseband logs |

### Slink Frames (ff fd) — TX commands & RX telemetry
```
ff fd [len_le:2] [cmd_le:2] [payload:N] [xor:1]
```

Key commands:
- `0x1200` — Media channel (camera, RID, waypoints, settings)
- `0x0301` — Flight actions (takeoff, land, RTH)
- `0x16xx` — Drone switching/pairing

### FE Frames (ff fe) — RX responses on camera_debug
```
ff fe [len_be:2] [msg_id_be:2] [payload:N] [xor:1]
```

- `msg_id=0x0012` — Media ACK channel: `payload[0]` = sub-command echoed back

## Key Decode Scripts

| Script | Purpose |
|--------|---------|
| `tools/aoa_decode_all.py` | High-level decode with telemetry parsing |
| `tools/aoa_debug_common.py` | Low-level: `decode_aoa()`, `decode_slink()`, `decode_fe_frame()`, `iter_reassembled_frames()` |
| `tools/aoa_framing_vectors.py` | Generate frame parity test vectors for Android |

## Python API for Custom Inspection

```python
import sys, struct
sys.path.insert(0, 'src')
sys.path.insert(0, 'tools')
from aoa_debug_common import iter_reassembled_frames, decode_aoa, decode_fe_frame, decode_slink

for event in iter_reassembled_frames('/path/to/capture.log'):
    data = event['data']
    aoa = decode_aoa(data)
    if not aoa: continue
    
    inner = aoa['inner']
    direction = event.get('direction', '?')
    line = event.get('line', '?')
    
    # Try Slink first (TX commands + telemetry)
    slink = decode_slink(inner)
    if slink:
        print(f'[{direction}] line {line}: slink cmd=0x{slink["cmd"]:04x} payload={slink["payload"].hex()}')
        continue
    
    # Try FE frame (RX responses on camera_debug)
    fe = decode_fe_frame(inner)
    if fe:
        print(f'[{direction}] line {line}: fe msg_id=0x{fe["msg_id"]:04x} payload={fe["payload"].hex()}')
```

## Event Fields

Each reassembled event from `iter_reassembled_frames()`:

| Field | Description |
|-------|-------------|
| `data` | Raw bytes (reassembled from strace chunks) |
| `direction` | `TX` (host→device) or `RX` (device→host) |
| `line` / `line_end` | Line range in strace log |
| `confidence` | Frame boundary confidence |
| `chunk_count` | How many strace chunks were merged |
| `timestamp` | Unix timestamp if available |

## Common Investigation Patterns

### Trace a command and its response
1. Find the TX in Slink frames: search for `cmd=0x1200` with the sub-byte
2. Check for RX FE frames with `msg_id=0x0012` echoing the sub-byte
3. Compare payloads between TX and RX

### Count frame types
```bash
python3 tools/aoa_decode_all.py capture.log 2>&1 | grep -E '^\s+\S+\s+:' | sort
```
