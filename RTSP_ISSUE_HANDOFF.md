# RTSP Video Flakiness Handoff — AtomLink Android

**Created:** 2026-08-17  
**Area:** `atomlink_android` production Android APK  
**User symptom:** in-app video preview works, but QGC RTSP often says **"Waiting for video"** or RTSP is flaky.  
**Important:** This is a handoff / investigation doc only. Do not push changes without explicit user approval.

---

## Current repo/worktree context

- Repo: `/home/tj/code/atom2/atomlink_android`
- Branch: `main`, currently ahead of `origin/main` by 7 commits at time of handoff.
- Current untracked review artifact may exist: `REVIEW_LOCAL_MAIN_VS_ORIGIN_MAIN.md`.
- Latest validation before this handoff:
  - `./gradlew testDebugUnitTest assembleDebug --no-daemon --rerun-tasks` — **PASS**

Workspace source-of-truth reminder:

1. Prefer **runtime evidence**: Android JSONL logs + logcat + live device behavior.
2. Use project docs and official APK behavior when protocol semantics matter.
3. Do **not** assume old prototypes or Python bridge behavior is authoritative for video.

---

## Architecture summary

In-app preview and RTSP are different paths:

```text
AoA type 0x06 video
  -> H12 frame assembler
  -> source codec detection
  -> Android preview path: MediaCodec/GL preview
  -> RTSP path: H.264 passthrough -> RTP packetizer -> RTSP interleaved TCP
```

So the user symptom is plausible:

- Preview can look good because the local decoder is already synchronized.
- RTSP/QGC can still say "Waiting for video" if the RTSP client does not receive a decodable startup sequence: SPS + PPS + IDR.

---

## Key files

AtomLink Android:

- `app/src/main/java/com/atomlink/aoabridge/video/PhoneVideoController.kt`
  - Creates `H264PassthroughController`.
  - Starts RTSP server on `8554`.
  - Wires RTSP PLAY keyframe requests to `PreviewBootstrapper.requestIdr(source="video_rtsp_play")`.
  - Switches RTSP to source H.264 passthrough mode.
  - Emits `Video stats:` logcat lines with RTSP queue/send/pass-through counters.

- `app/src/main/java/com/atomlink/aoabridge/video/RtspServer.kt`
  - RTSP server implementation.
  - Handles `OPTIONS`, `DESCRIBE`, `SETUP`, `PLAY`, `TEARDOWN`.
  - Single-client only: new RTSP connection replaces existing active client.
  - On `PLAY`, arms passthrough join gate and requests source IDR.
  - Drops pre-IDR frames while waiting for join IDR.
  - Prepends cached SPS/PPS to first IDR if needed.

- `app/src/main/java/com/atomlink/aoabridge/video/H264PassthroughController.kt`
  - Source H.264 passthrough access-unit assembly and SPS/PPS caching.

- `app/src/main/java/com/atomlink/aoabridge/video/RtpPacketizer.kt`
  - H.264 RTP packetization.
  - Recent local change enforces monotonic RTP timestamps.

- `app/src/main/java/com/atomlink/aoabridge/video/AsyncAccessUnitSender.kt`
  - Per-client bounded async queue for RTSP access units.
  - Slow TCP client/backpressure shows up as queue drops or high send duration.

---

## Current RTSP client policy

Current Android RTSP server is **single-client only**.

Relevant code in `RtspServer.kt` around lines ~466-476:

```kotlin
// Single-client policy: reject or replace.
synchronized(clientLock) {
    if (activeClient != null) {
        Log.w(TAG, "Replacing existing RTSP client")
        activeClient?.disconnect()
    }
}
```

Implication:

- Do not test QGC and VLC/ffplay at the same time.
- A second RTSP client will disconnect/replace the first.
- This can appear as QGC "Waiting for video", freezes, or reconnect churn.

---

## RTSP join/keyframe behavior

On RTSP `PLAY`, `RtspServer.requestJoinKeyframeForPlay()` does:

```text
PLAY
  -> if passthrough mode active:
       arm join gate
       enable playback
       request source keyframe/IDR
       schedule short extra IDR burst at 150ms and 350ms while still waiting
  -> if not passthrough:
       request encoder sync frame or fallback source keyframe
```

Important log lines:

- `PLAY join gate armed: waiting for passthrough IDR`
- `PLAY: source keyframe requested burst_index=1 sent=... mode=passthrough has_params=...`
- `PLAY: scheduled source keyframe requested burst_index=2 sent=...`
- `Dropping pre-IDR passthrough AU while waiting for join keyframe: dropped=...`
- `Join gate released on passthrough IDR: dropped_before_keyframe=... prepended_params=...`
- `Join AU evidence: ...`

If QGC says **Waiting for video**, likely failure modes are:

1. `PLAY` happened but `sent=false` for source IDR request.
2. Source IDR request was sent but no keyframe arrived.
3. Keyframe arrived but SPS/PPS were missing or SDP had no usable parameters.
4. RTP packets were generated but socket/backpressure caused drops/errors before QGC decoded.
5. Another client replaced the active RTSP session.

---

## What to collect from user/device

Ask the user for a fresh bad-run log bundle captured while QGC says **Waiting for video**:

```bash
cd /home/tj/code/atom2 && bash atomlink_android/tools/adb-pull-logs.sh --all --logcat --output logs/rtsp_waiting_$(date +%Y%m%d_%H%M%S)
```

For live reproduction:

```bash
adb logcat | grep -E 'RtspServer|PhoneVideoController'
```

Also ask:

- Was any other RTSP client open (VLC, ffplay, browser, previous QGC instance)?
- Is QGC configured to RTSP URL `rtsp://<phone-ip>:8554/live`?
- Does `ffplay` show video when QGC says waiting?
- Does reconnecting QGC temporarily fix it?
- Does it fail at startup, after several seconds, or after client reconnect?

Recommended one-client ffplay test:

```bash
ffplay -rtsp_transport tcp -fflags nobuffer -flags low_delay rtsp://<phone-ip>:8554/live
```

Do **not** run ffplay while QGC is also connected unless intentionally testing replacement behavior.

---

## Quick log filters

From a pulled session directory, e.g. `logs/rtsp_waiting_YYYYMMDD_HHMMSS`:

```bash
grep -E 'RtspServer|PhoneVideoController' logs/rtsp_waiting_*/logcat-*.txt | grep -E 'RTSP client|Replacing existing|PLAY|join gate|pre-IDR|Join gate|RTP AU|RTP send|Video stats|passthrough|source keyframe|has_params'
```

Video stats only:

```bash
grep 'PhoneVideoController.*Video stats:' logs/rtsp_waiting_*/logcat-*.txt
```

RTSP connection / replacement only:

```bash
grep 'RtspServer' logs/rtsp_waiting_*/logcat-*.txt | grep -E 'connected|Replacing existing|disconnected|sender_summary|PLAY|join gate|pre-IDR|Join gate|RTP AU|RTP send'
```

AoA RF logs (`0x32`) if RF corruption suspected:

```bash
python3 -c "import json, pathlib; p=sorted(pathlib.Path('logs').glob('rtsp_waiting_*/*aoa-raw*.jsonl'))[-1];\nfor line in open(p):\n o=json.loads(line);\n if o.get('aoa_type')=='0x32':\n  s=bytes.fromhex(o.get('payload_hex','')).decode('ascii','replace').strip();\n  if any(w in s for w in ['IDR Frame','overflow','timeout','sync','pwr','flyStatus']): print(o.get('ts'), s[:180])"
```

---

## Metrics to inspect in `Video stats:`

`PhoneVideoController` logs these important fields:

- `rtsp_clients`
  - Should be `1` while QGC is connected.
  - If it flaps 0/1 or replacement logs appear, suspect multi-client/session churn.

- `rtsp_source`
  - Expect `PASSTHROUGH` once source H.264 is detected.

- `passthrough_frames`
  - Should increase continuously when source video flows.

- `passthrough_keyframes`
  - Should increase after IDR requests and periodically/source-dependent.
  - If stuck at 0 while waiting, QGC will not decode.

- `passthrough_has_params`
  - Should become `true` after SPS/PPS observed.
  - If false, SDP/startup may be bad.

- `source_idr_requests`
  - Should increment on RTSP PLAY and recovery.

- `rtsp_au_accepted`, `rtsp_au_processed`
  - Should increase while RTSP is delivering.

- `rtsp_au_drop_queued`, `rtsp_au_drop_incoming`, `rtsp_au_drop_queued_key`
  - Nonzero indicates RTSP sender queue backpressure.

- `rtsp_au_send_max_ms`
  - High values indicate blocking TCP/client/network.

- `h12_resyncs`, `h12_no_marker_bytes`, `h12_gap_events`, `h12_missing`
  - If rising, source/H12/RF corruption may be causing missing IDRs or malformed stream.

---

## RosettaDrone comparison

Repo inspected: `/home/tj/code/rosettadrone`

RosettaDrone does **not** primarily solve this as RTSP. It uses RTP/UDP push:

- `app/src/main/java/sq/rogue/rosettadrone/video/VideoService.java`
  - `setParameters(ip, videoPort, ...)` -> `initPacketizer(...)` -> `RtpSocket.setDestination(ip, videoPort, videoPort)`.
  - Receives H.264, splits NALs, sends each NAL via `H264Packetizer`.

- `app/src/main/java/sq/rogue/rosettadrone/video/RtpSocket.java`
  - Default transport is RTP/UDP.
  - Optional `UseDualVideo(true)` sends same RTP packets to `port` and `port + 1` on the same destination IP.

Rosetta README config:

```text
QGC -> Video Source: UDP Video Stream
UDP Port: 5600
```

So Rosetta path is:

```text
RosettaDrone -> RTP/UDP push -> QGC listening on UDP 5600
```

AtomLink current path is:

```text
QGC/VLC/ffplay -> RTSP TCP connection -> AtomLink RTSP server -> interleaved RTP/TCP
```

Consequences:

- Rosetta avoids RTSP `DESCRIBE`/`SETUP`/`PLAY`, RTSP session replacement, and TCP backpressure.
- Rosetta UDP push has a late-join problem: a listener that starts mid-stream may not decode until SPS/PPS/IDR arrives.
- Rosetta has limited dual output (`port` and `port+1`), not general multi-client RTSP.
- Rosetta’s WebRTC plugin has multiple P2P sessions via a hashtable of clients, but that is a separate WebRTC path, not QGC RTSP/RTP.

---

## Design options for AtomLink

### Option A — Debug/fix current RTSP join path first

This is the lowest-scope option.

Investigate with logs whether the issue is:

- IDR request not sent (`sent=false`)
- IDR never arrives (`Dropping pre-IDR...` continues; no `Join gate released`)
- SPS/PPS missing (`has_params=false`)
- second client replacing QGC (`Replacing existing RTSP client`)
- TCP/backpressure (`RTP AU queue drop`, high `send_max_ms`)

Potential fixes after evidence:

- Prefer **Option E (GOP cache-and-serve)** below over making explicit `requestIdr()` bursts more aggressive. Current code already caches SPS/PPS but does **not** cache a complete joinable IDR access unit/GOP; this keeps RTSP joins dependent on a future IDR arriving after `PLAY`.
- If `has_params=false`, delay DESCRIBE/PLAY readiness or emit better SDP fallback only after params known.
- Add explicit log for PLAY state outcome after N seconds: waiting_for_idr with counters.
- On client connect/reconnect, clear stale playback state more aggressively.
- Improve client replacement behavior: reject second client instead of silently replacing active QGC, or expose in UI/logs.

### Option E — GOP cache-and-serve for RTSP joins (validated preferred direction)

This should be treated as close to mandatory for robust RTSP late-join/rejoin behavior, not merely a nice-to-have.

Current code state:

- `H264PassthroughController` caches source SPS/PPS for SDP (`sourceSps`, `sourcePps`, `profileLevelId`).
- `RtspServer` can prepend cached SPS/PPS to a keyframe once a keyframe arrives after `PLAY`.
- `RtspServer` currently arms a join gate on `PLAY`, drops pre-IDR AUs, requests source IDR, and waits for a future IDR.
- There is no cache of the last complete source-cadence IDR AU/GOP for immediate serving to a joining client.

Recommended behavior:

1. Continuously cache the last source-normal-cadence decodable startup bundle:
   - latest SPS
   - latest PPS
   - latest complete IDR access unit (or minimal GOP segment starting at IDR if later evidence shows QGC needs more than one AU)
   - arrival timestamp / monotonic age
   - parameter-set generation/version
2. On RTSP `PLAY` or rejoin:
   - if cache is fresh, serve cached `SPS + PPS + IDR` first to that client immediately;
   - then release the client into live passthrough.
3. Only fall back to explicit `requestIdr()` if:
   - no cached IDR exists;
   - cached IDR is older than a threshold;
   - cached SPS/PPS do not match the IDR generation;
   - codec/stream parameters changed;
   - recent H12 corruption/gap invalidated the cache.
4. Keep this per-client safe:
   - cached AU must be packetized with that client's own RTP sequence/timestamp state;
   - do not reuse RTP packets across clients;
   - preserve independent sender queues.
5. Add observability:
   - `gop_cache_has_idr`
   - `gop_cache_age_ms`
   - `gop_cache_served`
   - `gop_cache_stale_fallback_idr_requests`
   - join result: `cache_hit`, `cache_miss_no_idr`, `cache_miss_stale`, `cache_invalidated_gap`, etc.

Why this matters:

- RTSP `PLAY` is not guaranteed to coincide with a prompt source IDR response.
- In-app preview can already be decoded while a new RTSP client has no startup context.
- Serving a cached source-cadence IDR avoids unnecessary drone IDR requests and gives QGC immediate decodable media.
- Explicit `requestIdr()` should become fallback/recovery, not the primary join mechanism.

Threshold guidance (needs runtime validation):

- Start with a conservative freshness threshold, e.g. 2–5 seconds, then tune with logs.
- Invalidate or downgrade cache confidence after H12 sequence gaps/resync/no-marker bursts around the cached IDR.
- If source IDR cadence is sparse but stable, a longer threshold may still be acceptable because SPS/PPS+IDR remains independently decodable; prefer evidence from QGC/ffplay.

### Option B — Add Rosetta-style RTP/UDP push mode

Potential path:

```text
AtomLink -> RTP/UDP H.264 -> QGC UDP Video Stream port 5600
```

Benefits:

- Avoids RTSP single-client replacement.
- Avoids RTSP TCP backpressure.
- QGC UDP video mode is known/common.

Risks:

- Late join can still show "Waiting for video" if QGC starts after the last SPS/PPS/IDR.
- UDP packet loss may be worse than TCP on bad Wi-Fi.
- Need a keyframe/parameter-set strategy; do not blindly spray the stream.

Minimum safe UDP keyframe policy:

1. Cache source SPS/PPS (already done in passthrough controller).
2. When UDP output is enabled, request source IDR.
3. Gate initial UDP output until first IDR if possible.
4. Prepend SPS/PPS to the first IDR.
5. Prepend SPS/PPS to every IDR or periodically.
6. Periodically request IDR while UDP output active, or provide a user/QGC-triggered restart.
7. Make clear that QGC must be set to **UDP Video Stream**, port e.g. `5600`.

### Option C — True multi-client RTSP

This is more work than it appears.

Would require:

- Replace `activeClient: RtspClient?` with a client map/list.
- Per-client join gate state.
- Per-client RTP packetizer state: SSRC, sequence, timestamp base, interleaved channel, queue.
- Broadcast each access unit to all clients.
- Slow client isolation so one bad TCP client cannot block or increase latency for QGC.
- On PLAY for any client, request source IDR, but rate-limit shared source IDR requests.
- Decide whether a new client gets a fresh IDR without disrupting existing client(s).

Do not implement multi-client by sharing one packetizer/sequence stream across clients without careful review.

---

## Most likely immediate culprit

Given user wording:

- In-app video works.
- RTSP says "Waiting for video" often.
- User asked about multiple RTSP clients.

Most likely initial suspects:

1. **Multiple RTSP clients accidentally open** causing `Replacing existing RTSP client` and QGC losing active session.
2. **PLAY join gate never released** because source IDR request failed or IDR did not arrive soon enough.
3. **SPS/PPS missing at DESCRIBE/PLAY time** (`passthrough_has_params=false`, `has_params=false`).

First action for next model: get a fresh log bundle and check for these three before changing code.

---

## Validation command after any code change

```bash
cd /home/tj/code/atom2/atomlink_android && ./gradlew testDebugUnitTest assembleDebug --no-daemon
```

If touching RTP packetizer/RTSP tests, also run focused tests where available:

```bash
cd /home/tj/code/atom2/atomlink_android && ./gradlew testDebugUnitTest --tests 'com.atomlink.aoabridge.video.*' --no-daemon
```
