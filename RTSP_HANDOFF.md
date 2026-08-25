# RTSP Video Flakiness — Handoff

**Area:** `atomlink_android` production APK
**Branch / HEAD:** `main` @ `d1ad135` (1.4.0 release prep)
**Date:** 2026-08-22
**Status:** actionable. Code-verified likely root cause found. **Option A is the fix to try first; Option E is a cosmetic enhancement after A; Option F is closed.** A bad-run capture (§10) is still needed to confirm before committing code.

---

## 1. TL;DR

- **Symptom:** in-app preview works, QGC RTSP often says "Waiting for video".
- **Root cause (likely):** the RTSP join gate fires 3 IDR requests in 350 ms then stops, while the bridge's own preview path and the stock app retry at 1 req/sec. If the drone is slow to honor under RF stress, the join gate waits forever. → **Option A** (parity retry, ~10 lines, reuses existing `RetryScheduler`).
- **No periodic source GOP exists** and cannot be configured (Option F closed) — late-join is entirely dependent on a bridge-requested IDR being honored. This is why the join-gate retry policy actually matters.
- **Option E (GOP cache)** is only safe as **first-paint-only**: serve cached SPS+PPS+IDR to exit "Waiting", request a fresh IDR unconditionally, keep the gate armed until the fresh IDR lands. **Never release live AUs against a cached-IDR decode context** — the successor P-frames reference frames the client never received and decode to motion-smeared garbage. E does not reduce time-to-live-video (that's A's job); it is cosmetic.
- **Verify before coding:** capture a run where QGC says "Waiting for video" and check whether `source_idr_requests` stops incrementing ≤350 ms after PLAY while the join gate is still armed (§10).

---

## 2. Symptom & open caveat

In-app video preview plays fine, but QGC RTSP frequently says "Waiting for video" or freezes/reconnects; ffplay on the same URL sometimes works while QGC waits.

> **Caveat:** the user symptom has not been captured alongside a bridge logcat yet. The analysis below uses the closest available evidence (six 2026-07-07 sessions) and is explicit about confirmed vs assumed. Get §10's capture before committing code.

---

## 3. Architecture

```
AoA 0x06 video
  → H12 frame assembler
  ├─ Android preview: MediaCodec + GL (decoder already synchronized)
  └─ RTSP path: H.264 passthrough → RtpPacketizer → RTSP interleaved TCP :8554
```

Preview is decoded locally and already synced. RTSP/QGC must receive a fresh decodable startup bundle — **SPS + PPS + IDR** — to begin. If it isn't delivered promptly after `PLAY`, QGC sits on "Waiting for video".

---

## 4. Current code state (verified 2026-08-22)

Read from `app/src/main/java/com/atomlink/aoabridge/video/*.kt`:

| Component | Current behavior | Source |
|---|---|---|
| SPS/PPS cache | `H264PassthroughController` caches `sourceSps`, `sourcePps`, `profileLevelId` for SDP | `H264PassthroughController.kt` |
| IDR/GOP cache | **None** | grep across `video/` |
| Single-client RTSP | `activeClient: RtspClient?`; new client calls `activeClient?.disconnect()`, logs `Replacing existing RTSP client` | `RtspServer.kt:238, 473-476` |
| PLAY join gate | `requestJoinKeyframeForPlay()` arms gate, enables playback, fires 1 immediate IDR request + `schedulePlaySourceKeyframeBurst()` | `RtspServer.kt:764-811` |
| **Join-gate retry** | **3 requests in 350 ms then STOP.** `PLAY_SOURCE_IDR_BURST_DELAYS_MS = longArrayOf(0L, 150L, 350L)`, loop `2..3` schedules bursts at +150 ms / +350 ms, gated on `isWaitingForJoinKeyframe()`. **No further retry** — gate then waits forever, dropping pre-IDR AUs, until a keyframe happens to arrive | `RtspServer.kt:231, 815-833, 1053, 1069, 1091` |
| **Preview-recovery retry (contrast)** | `VideoIdrCoordinator` retries at **1 req/sec, 15 attempts (bootstrap) / unlimited-while-input-flows (recovery)** — matching the stock app. The RTSP join gate does **not** use this cadence | `VideoIdrCoordinator.kt:94-97, 139-140, 257-258, 284` |
| Join release | Only `feedAccessUnit` seeing a keyframe clears `waitForJoinKeyframe`; prepends cached SPS/PPS via `prependPassthroughParameterSetsIfNeeded` | `RtspServer.kt:884-912, 1092-1100` |
| UDP RTSP SETUP | Rejected with `461 Unsupported Transport` (forces TCP) | TODO video section |

**Two gaps:** (a) RTSP join-gate retry is far weaker than the bridge's own preview path and the stock app — **Option A**; (b) no IDR cache for first paint — **Option E**.

### Stat field names (real, from logcat)

| Field | Meaning |
|---|---|
| `pass_keyframes` | cumulative passthrough IDRs forwarded |
| `pass_aus` | cumulative passthrough access units |
| `src_sps` / `src_pps` / `src_idr` | cumulative source param-set/IDR counters (params present when `>0`) |
| `src_codec` / `src_ready` / `src_profile` | codec / readiness (note: no `rtsp_source` field) |
| `rtsp_clients` | connected RTSP client count (0 or 1) |
| `source_idr_requests` (a.k.a. `sir`) | cumulative bridge→source IDR requests |
| `recovery_syncs` / `recovery_syncs_suppressed` | preview recovery IDR counters |

All `src_*` / `pass_*` values are **cumulative counters**, not booleans.

---

## 5. Evidence (all runtime/code-verified)

### 5.1 No natural source GOP; IDRs are request-driven only
Across all six 2026-07-07 sessions, every increment of `pass_keyframes` coincides with an increment of `source_idr_requests` (sir) in the same 5 s window — including session 093015 where QGC was never connected (rc=0 throughout). Once the bridge stops requesting IDRs, no keyframes arrive even as 30 fps P-frames keep flowing. **Implication:** late-join is entirely dependent on a bridge-requested IDR being honored. If the request isn't honored, the stream stays broken until one is. This is why the join-gate retry policy (§4) is load-bearing.

### 5.2 `isKeyFrame` == nal_unit_type 5 (IDR) — safe as a startup bundle
`corr(delta pass_keyframes, delta src_idr) = 1.000` in every session (per-window deltas equal 43/43, 24/24, 27/27, 45/45, 38/38, 48/48) + assembler code `if (nalType == 5) pendingIsKeyFrame = true`. A cached `isKeyFrame==true` AU is a real IDR that resets the DPB, not "any I-frame". (A non-IDR I-frame would not set the flag.)

### 5.3 Cached-AU byte format == Annex-B, 4-byte start codes
`prependPassthroughParameterSetsIfNeeded` (RtspServer.kt:884-912) writes `00 00 00 01`+NAL via `appendStartCodeNal`; `RtpPacketizer` "Split Annex-B data into individual NAL units (excluding start codes)" (RtpPacketizer.kt:309); `H264AccessUnitAssembler` emits exactly that. A cached `EncodedAccessUnit.data` feeds straight into the live prepend→packetize path, **zero conversion**.

### 5.4 No buffer pooling — caching an `EncodedAccessUnit` by reference is safe
`H12FrameAssembler` uses `ByteArrayOutputStream`+`copyOfRange` (fresh `ByteArray`/frame); `H264AccessUnitAssembler.buildPendingAccessUnit()` joins into a fresh `ByteArray(size)` then clears. `EncodedAccessUnit.data` is independently owned, never mutated/reused. **No copy-on-cache needed.** Caveat: `data` is a `ByteArray` in a `data class` → content-based `equals`/`hashCode`; don't key a `HashMap` on the AU unless intended.

### 5.5 Cache-age distribution — and what it actually proves
`pass_keyframes` timestamps across all six sessions (220 window-granularity samples). "Cache age at a random join instant" = time since the most recent `pass_keyframes` increment:

```
min=1s  p25=5s  p50=5s  p75=15s  p90=35s  max=201s  mean=16s   (N=220)
  0–5s: 5.9%   5–10s: 51.8%   10–30s: 30.0%   30–60s: 5.5%   60–120s: 5.5%   120s+: 1.4%
≈88% of joins ≤30 s old; ≈58% ≤10 s.
```

Sampling caveats: p25=p50=5 s is a **5 s window-floor artifact** (those are really "≤5 s", the bucket carrying ~half the mass); real joins aren't uniform in time (reconnects follow disruptions that trigger recovery IDRs, so actual joins may skew fresher).

**Read through the reference chain, not IDR decodability, this is the key design constraint:** a cached IDR decodes fine in isolation (it resets the DPB) — that was never in doubt. The question is whether the **live P-frames that arrive immediately after it** decode. They don't. Serve a cached IDR from t=−30 s, release into live passthrough at t=0: the DPB has one picture (the 30 s-old IDR); the first live P-frame references the picture that preceded it in the live stream, which the client never received. Depending on `gaps_in_frame_num_value_allowed_flag`, the decoder infers non-existent frames or flags a conformance error; the output is motion-smeared garbage and **stays wrong until a real IDR arrives** — which per §5.1 won't happen unless someone requests one. p90 ≈ 1000 frames of missing reference history. **This is why §8 must be "serve first paint only; never release live AUs against the cached IDR", not "serve-then-release with an age threshold."** Under that hybrid, age becomes irrelevant to correctness (you can serve an arbitrarily stale IDR as first paint because you never release live video against it) and only feeds the safety question (§8.5).

### 5.6 SPS/PPS are not the failure mode in real captures
The only `rtsp_clients=1` + `src_sps=0` window across all sessions is the startup transient (bytes_in=24, h12_frames=0). Once frames flow, params are present. De-prioritize "SPS/PPS missing at DESCRIBE/PLAY" as a culprit.

---

## 6. Root cause: join-gate retry parity (Option A)

The RTSP join gate fires `longArrayOf(0L, 150L, 350L)` = 3 requests in 350 ms then stops (`RtspServer.kt:231, 815-833`), then waits forever (gate cleared only by `feedAccessUnit` seeing a keyframe). The bridge's **own** `VideoIdrCoordinator` retries at 1 req/sec, 15 attempts (bootstrap) / unlimited-while-input-flows (recovery), matching the stock app's `BootstrapIdrLoop`/`RecoveryIdrLoop`/`GIdrLoop` (1 req/sec, terminated by `IdrReceivedHandler` on SPS/VPS). If the drone is slow to honor under RF stress, the join gate stops asking long before either the bridge's preview path or the stock app would. That is a plausible complete explanation for "Waiting for video".

---

## 7. Fix — Option A (do first)

Make the RTSP join gate retry at 1 req/sec until the fresh IDR arrives (gate release) or a sane cap (e.g. the same 15 s, or unlimited-while-input-flows like recovery), reusing `RetryScheduler` — replacing the 350 ms burst in `schedulePlaySourceKeyframeBurst`. Stop on `isWaitingForJoinKeyframe()==false`. This is not "more aggressive bursts"; it is parity with machinery the bridge already ships for preview. ~10 lines.

- **Confirm first** with §10's capture: `source_idr_requests` stops incrementing ≤350 ms after PLAY while the join gate is still armed (`Dropping pre-IDR passthrough AU` continuing).
- **Test:** join gate retries at 1 req/sec until fresh IDR (fake AU source + fake clock), stops on gate release.

If §10 shows the failure is "IDR request not honored under RF stress", **A is the fix and E (below) is cosmetic.** Implement A before E.

---

## 8. Enhancement — Option E: hybrid cache-and-serve (after A)

The cache, under the hybrid, buys **session-setup completes / QGC exits "Waiting for video" / something appears on screen** — **not** time-to-live-video (still gated on the drone honoring `requestIdr()`, which is A's job). Implement after A, only if the cosmetic improvement is wanted. The correctness shape is mandatory if implemented at all:

1. **Continuously cache** the last source-cadence decodable bundle: latest SPS, latest PPS (already cached), latest complete IDR `EncodedAccessUnit` (`isKeyFrame`; hold by reference — safe per §5.4), arrival timestamp, parameter-set generation.
2. **On PLAY/rejoin, if cache valid:** serve cached `SPS+PPS+IDR` as **first paint only**; **fire `requestIdr()` unconditionally** (warm or cold); **keep the join gate armed** — keep dropping live AUs on the existing `Dropping pre-IDR passthrough AU` path until the fresh IDR lands, then release. **Never release live AUs against the cached-IDR decode context.**
3. **Thread visibility (mandatory):** written on the assembler thread, read on the RTSP thread. Use an **immutable snapshot data class** (`GopSnapshot(sps, pps, idr, ageMs, generation)`) swapped through a single `@Volatile var snapshot: GopSnapshot?`. Do NOT expose independent mutable `@Volatile` fields for sps/pps/idr separately — a torn read can pair an IDR with the previous generation's SPS.
4. **Fall back to `requestIdr()` only (skip the cached first paint)** when: no cached IDR (cold join); SPS/PPS don't match the IDR generation / codec params changed; or recent H12 corruption/gap/resync invalidated the cache. **Age is not a correctness criterion** — it may optionally gate *whether the stale frame is shown at all* (§8.5), but never *whether live AUs may be released* (only the fresh IDR does).
5. **Stale-first-paint safety (open — needs a deliberate decision + §12 line):** the first paint is a still frame that §5.5 says is 35 s old at p90 and up to 201 s at max, in the window a pilot uses to fly. Not cosmetic. Pick one: overlay/flag a stale still; blank immediately after decoder config until the fresh IDR; or suppress first paint above an age threshold (serve-to-configure-only, no display). This is the dominant open design question now that the threshold is off the table.
6. **SPS-generation-change policy (DESCRIBE vs PLAY):** the client configured its decoder from `profileLevelId` in the SDP. If the cached IDR's in-band params are a newer generation than the SDP advertised, do not serve silently — invalidate, fall back to a fresh request, and consider tearing the session.
7. **Invalidate** the cache on H12 sequence gaps / resync / no-marker bursts near the cached IDR.
8. **Per-client safety:** cached AU re-packetized with the client's own RTP sequence/timestamp state (do not reuse RTP packets across clients); independent `AsyncAccessUnitSender` queues.

### Observability (stat names follow the `pass_`/`src_`/`sir` convention)
`gop_has_idr` (bool gauge), `gop_age_ms` (gauge), `gop_served` (count), `gop_served_age_ms` (**per-serve event value** — age of the IDR at the moment it was served, so post-hoc you see per-join staleness), `gop_stale_fallback_idr_req` (count); join result `cache_hit_first_paint | cache_miss_no_idr | cache_miss_gen_change | cache_invalidated_gap | cold_request_only`.

### Acceptance criteria
- [ ] **Correctness invariant (unit-testable with a fake AU source):** on a warm join, `gop_served` increments **and** `source_idr_requests` increments **and zero live AUs are forwarded between the cached serve and the join-gate release** on a fresh IDR.
- [ ] Cold join still issues an IDR request and caches the result.
- [ ] After an H12 gap burst, stale cache is downgraded and `requestIdr()` fires.
- [ ] SPS-generation change invalidates the cache (no silent contradicting serve).
- [ ] Stale-first-paint policy from §8.5 is implemented and logged.
- [ ] Single-client replacement still works; serving cached IDR does not block a replacing client.
- [ ] `./gradlew testDebugUnitTest assembleDebug --no-daemon` PASS.

---

## 9. Option F — configure periodic source IDRs (CLOSED, not available)

This was the highest-leverage unexplored option (periodic source IDRs would solve late-join, reference-chain continuity, and post-corruption recovery at once, with almost no cache code). **Foreclosed** by wire docs + JADX of `com.ipotensic.protocol.data.send.entity.*` (APK 3.2.0):

- `LiveViewParams` (`0xD8`, 6-byte payload) = exactly 4 fields (`h264Level`, `h264Rate`, `h265Level`, `h265Rate`) — resolution + bitrate only. No keyframe/GOP/interval field.
- `CameraFunction` (`0x16`) = 11 flag fields + two `functionMask` ints — all mode toggles. No interval.
- `0xD9 requestIdrFrame()` is a **null-body on-demand request** — no interval parameter is even possible.
- The official app itself does **not** configure periodic IDRs — it runs the same on-demand 1 req/sec loop, killed by `IdrReceivedHandler` on SPS/VPS.
- `atom_docs/docs/platforms/android_app/VIDEO_VALIDATION.md:119`: **"No GOP size control."**
- Negative searches: `"Iframe"` in `com.ipotensic` = 0 hits; `"interval"` in `com.ipotensic.protocol` → only `DelayShotParamType` (timelapse), capture-mode, `RemoterSyncBean`; `"fps"` → only receive-side beans `VideoInfo`/`VideoPacket`. `MessageRegistry_320` (u20) exposes ~60 send accessors; their target entities carry no interval field, so even an undocumented message would have nowhere to carry the value.

Residual uncertainty: an undocumented raw `0x1200` sub-command not wired into the Kotlin entities could in principle exist; fully closing that needs a register-level camera-param sweep — low priority given everything above agrees. Do not pursue F unless new evidence appears.

---

## 10. Capture-first gate

The single most important missing artifact is a bad-run bundle captured **while QGC says "Waiting for video"**, with the QGC-side symptom time noted so it can be correlated to bridge stats windows.

```bash
cd /home/tj/code/atom2 && bash atomlink_android/tools/adb-pull-logs.sh --all --logcat --output logs/rtsp_waiting_$(date +%Y%m%d_%H%M%S)
```

Single-client ffplay repro (do NOT run while QGC is also connected unless testing replacement):

```bash
ffplay -rtsp_transport tcp -fflags nobuffer -flags low_delay rtsp://<phone-ip>:8554/live
```

Ask the user, and **write the answers into the capture directory** so they survive handoff:
- Was another RTSP client open (VLC/ffplay/browser/old QGC)?
- Is QGC pointed at `rtsp://<phone-ip>:8554/live`?
- Does ffplay show video when QGC says waiting?
- Does reconnecting QGC temporarily fix it?
- Fail at startup, after seconds, or after a client reconnect?
- **Exact QGC "Waiting for video" wall-clock times** to correlate with stats.

> **For Option A specifically:** the capture should show whether `source_idr_requests` stops incrementing ≤350 ms after PLAY while the join gate is still armed (`Dropping pre-IDR passthrough AU` continuing). That single correlation settles whether A is the fix.

---

## 11. Log filters & metrics

```bash
# RTSP connection / replacement / join lifecycle
# (note: `has_params` here is a log-line token from `pt.hasParameterSets` in
#  RtspServer debug lines — NOT a stat field. It still usefully marks
#  PLAY/source-switch moments where params were known.)
grep 'RtspServer' logs/rtsp_waiting_*/logcat-*.txt | \
  grep -E 'connected|Replacing existing|disconnected|PLAY|join gate|pre-IDR|Join gate|has_params|source keyframe|burst_index'

# Video stats timeline (correct fields)
grep 'PhoneVideoController.*Video stats:' logs/rtsp_waiting_*/logcat-*.txt
```

Per-5 s-window deltas (cumulative counters → deltas):

| Field | Healthy | Suspicious |
|---|---|---|
| `rtsp_clients` | `1` while QGC connected | flaps 0/1 → client churn |
| `pass_aus` | rises ~150/window (30 fps) | flat → passthrough stalled |
| `pass_keyframes` | rises only on IDR requests | flat for >15 s while connected + frames flowing → expected if healthy, but the smoking gun if QGC is waiting |
| `src_sps` / `src_pps` / `src_idr` | `>0` once flowing | `0` while `rtsp_clients=1` → cold/startup only |
| `source_idr_requests` (sir) | bumps on PLAY/recovery | stops incrementing ≤350 ms after PLAY while join gate still armed → **Option A confirmed** |
| `rtsp_au_drop_queued` | `0` | rising → TCP backpressure |
| `rtsp_au_send_max_ms` | low | >500ms → blocking client/network |
| `h12_resync_events` / `h12_no_marker_bytes` / `h12_gap_events` | stable | rising → RF/H12 corruption starving RTSP |

AoA 0x32 RF corruption check:

```bash
python3 -c "import json, pathlib; p=sorted(pathlib.Path('logs').glob('rtsp_waiting_*/*aoa-raw*.jsonl'))[-1];
[print(o.get('ts'), bytes.fromhex(o.get('payload_hex','')).decode('ascii','replace').strip()[:180])
 for line in open(p) for o in [json.loads(line)]
 if o.get('aoa_type')=='0x32' and any(w in bytes.fromhex(o.get('payload_hex','')).decode('ascii','replace') for w in ['IDR Frame','overflow','timeout','sync','pwr','flyStatus'])]"
```

---

## 12. Invariants (do-not-regress)

- RTSP `PLAY` → source keyframe request behavior must remain (as fallback).
- Local encoder sync-frame recovery after clean post-gap resume must remain.
- `0x1200 / 0xD9` wire bytes unchanged.
- `LiveViewParams` short endianness little-endian.
- RTSP UDP `SETUP` still rejected with `461` (TCP default).
- Interleaved TCP socket teardown must still unblock blocked sender writes.
- Per-client RTP sequence/timestamp state must stay independent.
- **Never forward live AUs against a cached-IDR decode context** (Option E correctness invariant — the cached IDR's DPB does not extend to the live stream's successor frames; releasing early produces motion-smeared garbage with no natural terminator).
- **Stale first-paint frame is a safety decision, not cosmetic** — a still frame up to 201 s old shown in a GCS flight window must be flagged/blanked/suppressed by policy; never silently show arbitrary-age cached frames to a pilot.

---

## 13. Validation

```bash
cd /home/tj/code/atom2/atomlink_android && ./gradlew testDebugUnitTest assembleDebug --no-daemon
cd /home/tj/code/atom2/atomlink_android && ./gradlew testDebugUnitTest --tests 'com.atomlink.aoabridge.video.*' --no-daemon
```

For **Option A**: a focused test that the join gate retries at 1 req/sec until a fresh IDR (and stops on gate release), replacing the 350 ms burst — directly assertable with a fake AU source + fake clock.

For **Option E**: cache hit/miss/stale, invalidation on H12 gap, per-client independent packetization, cold-vs-warm join, SPS-generation-change invalidation, torn-read safety of the `@Volatile` snapshot swap, **and** the correctness invariant (zero live AUs forwarded between cached serve and join-gate release).
