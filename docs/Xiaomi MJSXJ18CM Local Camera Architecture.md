# MiCam architecture for Xiaomi MJSXJ18CM

> **Hardware-verified baseline · 20 December 2026.** This document replaces the original online-research assessment with measurements from two India-market MJSXJ18CM cameras, both `chuangmi.camera.029b06`, stock firmware `5.1.6_0500`, MISS `3.2.7.0`, vendor `cs2`. The host was a Mi 11 Lite NE 5G (`2109119DI`, arm64-v8a), PixelOS Android 16 / API 36, build `BP4A.251205.006`, acting as the 2.4 GHz hotspot. MiCamTestBench v0.1.0–v0.1.5 defines the baseline. Later v0.1.6 observations are labeled separately.

**GO — stock firmware is production-ready as the foundation for standalone, local-first MiCam.** Ship the camera path directly on the phone. No flashing, third-party NVR, Home Assistant or Docker service is required. The phone can discover both units, stream locally, control them and retrieve recordings. Initial pairing and fresh session credentials still depend on Xiaomi. Do not promise indefinite offline availability, reliable cold starts or release-quality live microphone audio.

This is the decision record for MiCam. The [original research at the v0.1.5 tag](https://github.com/shbhmprdhi/MiCamTestBench/blob/v0.1.5/docs/Xiaomi%20MJSXJ18CM%20Local%20Camera%20Architecture.md) preserves the historical bibliography, comparisons and hardware hypotheses. [Field notes](FIELD_NOTES.md) describe earlier experiments. Where they disagree, use the scoped findings below.

**Implementation companions** — [Porting map and release checks](MICAM_HANDOFF.md) · [Synthetic parser and audio cases](MICAM_TEST_VECTORS.md). These describe proposed MiCam behavior. The measurements and hardware boundaries below take precedence.

## Evidence and interpretation

Reviewed the private exports below, including each summary, environment, chronological JSONL, gap ledger and available plugin diagnostics. The evidence is summarized here to keep raw household data out of Git. Export suffixes identify captures, not independent experiments.

| Capture | Evidence used |
| --- | --- |
| v0.1.0 · 19 Dec 182927 | Initial identity, discovery, properties, streams, binary index and decoder failures |
| v0.1.1 · unpacked report | Audio response bytes, motor variants, cached reconnects, plugin attempts and MP4 header |
| v0.1.2 · 20 Dec 000126 and 002454 | Extended profiles, microphone, siren, decoder, transport and offline trials |
| v0.1.5 · 20 Dec 023443 | Cumulative journal, complete MP4s, four historical JPEGs and local extraction |
| v0.1.6 · 20 Dec 104717 | Separate follow-up on failures, duplicate detection, timing and resource costs |

No separately versioned v0.1.3 or v0.1.4 export was available. Earlier cumulative exports identify the exporting build. A later skip can replace an earlier result in the summary. Sequence numbers below refer to the 023443 journal and preserve earlier measurements without counting repeated exports twice. A passing transport counter does not certify the decoder. An operator verdict does not prove exact frame identity. Bench timing excludes work outside the stated interval.

## Online research vs. local hardware reality

| Superseded research assumption | Local result and decision |
| --- | --- |
| Model inferred from related 029a02 devices | T03 confirmed 029b06 and India i2. Select by reported model and firmware. Do not inherit sibling firmware, board, flash, UART or recovery assumptions. |
| Fixed 192.168.x.1 gateway, broadcast-only discovery | T01/T04 saw wlan1 at 10.165.40.103/24. Enumerate the live RFC 1918 interface. Directed broadcast and unicast both worked. Unicast RTT was 4.3–4.7 ms on UDP 32108 and 4.5–11.8 ms on UDP 54321. |
| UDP preferred for latency, sub-200 ms viewing guaranteed | T06/T11 TCP handshakes included 93–177 ms. The five-minute TCP trial had zero transport stalls, sequence gaps or reorder events on both streams. UDP on the weaker link (RSSI around −75 dBm in nearby readings) reached 625 reordered packets, 164 sequence gaps and four stalls. Default to cs2+tcp. Keep cs2+udp with popBuf ≥256 as fallback. No glass-to-glass latency guarantee. |
| One session per camera and mandatory 60 s recycle | T12 measured first-frame reconnect in 742 ms after clean close and 577 ms after hard drop. Two concurrent 2K sessions on camera 1 passed with zero gaps. Prefer one shared session. Retry promptly with backoff on failure. The concurrency ceiling is unknown. |
| Fixed 20 fps, extra quality tiers or a two-second GOP cache | T07 found only 640×360 and 2304×1296. A 60-frame GOP reached 6.038 s at 9.97 fps in low light. Keep roughly 6.5 s of compressed video with a byte cap and keyframe-aware eviction. |
| One advertised codec describes both directions | T08 returned G.711 A-law text while live media was Opus. T09 proved PCMA8 speaker playback separately. Select by direction and observed packet metadata. |
| Two PTZ paths, ~1.4 s dead time and inherent asymmetric steps | T10 confirmed only MISS 0x112. Motion began 213–433 ms after ACK. Both paired vertical measurements had 0 px asymmetry at the estimator resolution. Relative return reached angle error 0. Absolute targeting remains open. |
| Fresh cloud exchange required on every reopen, or disconnect implies reboot | T13/T14 reused cached credentials offline. TCP reset around four minutes while uptime advanced normally. Recover locally before requesting cloud renewal. Offline power-cycle behavior remains unknown. |
| Plugin JSON, NAS or filesystem access required for a gallery | T16 retrieved an index, historical JPEGs and playable MP4s over binary RDT without a plugin URL. Implement browsing and export from those three reads. Native calendar, remote seek and speed commands remain unknown. |
| Advertised Qualcomm decoder count proves dual 2K hardware support | T11 hardware startup failed. Android software decode sustained both feeds at reported thermal status 0. Keep a tested software path. |

## Verified protocol and control reference

### Session lifecycle and routing

1. Pair through Xiaomi Home in India. Use signed HTTPS against `i2.api.io.mi.com` and the supported `i2.business.smartcamera.api.io.mi.com` fallback for `/v2/device/miss_get_vendor`. Generate an ephemeral X25519 key pair for each fresh ticket. Handle session expiry and reauthentication explicitly. A returned expiry corresponds to about 15 days. It is not a measured offline lifetime.
2. Keep session material per camera in Keystore-protected storage. Never place it in diagnostics, UI links or hub responses. Keep cloud HTTPS on the default route. Bind LAN sockets to the live SoftAP IPv4 address, recalculate the directed broadcast on changes and reject off-subnet destinations. Observe validated upstream separately from hotspot presence.
3. Try the last verified peer on the current subnet, then directed discovery. Match the intended device and learn the reply port. Do not depend on ARP access, a fixed peer port or process-wide network binding. Re-resolve after address changes and repeated timeouts.
4. Open CS2, authenticate MISS, then start media. The Go bridge derives a shared key and wraps control and RDT payloads. Reuse its tested framing. Separate command, RDT and media consumers. Preserve sequence-aware ACKs, continuous command draining, independent speaker payload buffers and bounded queues. Historical go2rtc issues #2854, #2393, #2424, #2057 and #2679 explain these precautions. They do not establish universal firmware behavior.

| MISS request | Purpose and expected evidence |
| --- | --- |
| 0x100 → 0x101 | Authentication success before starting media |
| 0x102 / 0x103 | Start with videoquality, subtype and enableaudio, then stop. Verify actual media arrival and SPS. Record teardown errors separately. |
| 0x106 / 0x108 | Start and stop speaker. Check start result, pace frames and stop in cleanup. |
| 0x10B → 0x10C | Audio format query. Raw bytes 67 37 31 31 61 00 mean g711a followed by NUL. |
| 0x110 | Device information. T16 responses can fail independently of local miIO. |
| 0x112 → 0x113 | Relative PTZ, decimal 274 → 275. Inspect ret, angle and elevation. |

### Local miIO and MIoT properties

Use the encrypted UDP 54321 client for `miIO.info`, `get_properties` and `set_properties`. T03 supplies the model map. T05 reads below succeeded on both units. **RW** is declared access. Only the verification column establishes which writes the bench exercised. Values are snapshots, not factory defaults.

| SIID | PIID | Property | Access | Observed value and verification |
| --- | --- | --- | --- | --- |
| 2 | 1 | camera-control.on | RW | true, read |
| 2 | 2 | image-rollover | RW | 0°, read. Model also declares 180°. |
| 2 | 3 | night-shot | RW | 2 auto, read. 0 on, 1 off. |
| 2 | 5 | wdr-mode | RW | true, read |
| 2 | 6 | glimmer-full-color | RW | true, read |
| 2 | 7 | recording-mode | RW | Map only. 0 off, 1 motion, 2 continuous. No change tested. |
| 2 | 8 | human-tracking | RW | false, read |
| 2 | 9 | time-watermark | RW | Map only. No T05 readback or write proof. |
| 3 | 1 | indicator-light.on | RW | true, toggle, readback and restoration verified |
| 4 | 1–4 | card status, total, free, used | R | Map only. Exclude format and eject actions. |
| 6 | 1 | talk-mode | R | 0 two-way |
| 6 | 2 | audio-codec | R | 2 Opus |
| 6 | 3 | audio-bit-width | R | 1, 16-bit PCM representation |
| 6 | 4 | video-codec | R | 1 H.265 |
| 6 | 5 | audio-smp-rate | R | 1, 16 kHz |
| 6 | 6 | audio-channel | R | 0 mono |
| 6 | 7 | talk-codec | R | 2 Opus declared. PCMA8 worked in speaker tests. |
| 6 | 8, 9 | distortion-crt-osdx, distortion-crt-osdy | R | 0.255, 0.044. No verified lens-correction switch. |
| 6 | 10 | resolution-types | R | 4, 1296 tier |
| 7 | — | ai-detection | Events | No readable detection properties. Event delivery to MiCam remains unverified. |
| 8 | 1 | speaker.volume | RW | 100% initially on both siren trials. Restoration checked. No upward adjustment was needed. |

The [029b06 property map](https://home.miot-spec.com/en/spec/chuangmi.camera.029b06) supplies declared access and enumerations. Check per-property result codes and verify readback before claiming a change. Persist rollback intent before temporary writes. T05 partial status includes missing MCU metadata and unavailable AI reads. It does not invalidate successful properties.

### Streaming, decode and control

**Video.** T07 paired videoquality and subtype 0–2 gave 640×360, 3–5 gave 2304×1296 HEVC Main Level 5.0. The extended sweep tried 6–10 together and each of resolution, clarity, stream_type and profile at 0–5. All 29 extended cases per camera yielded 2K in the completed baseline. A default response cannot prove recognition of a key. No independent 720p or 1080p profile was demonstrated. Use a verified 2K subtype and inspect the SPS after every switch.

**Buffering.** Retain VPS/SPS/PPS and the newest complete IDR-led GOP. The 6.5 s target covers the clean low-light sample. A degraded UDP sample reached 12.52 s between IDRs (event 2809). Discard broken dependencies, wait for a fresh keyframe and cap memory rather than promising instant replay. Account for transport counters separately from decoder drops.

**Dual decode.** T11 event 3144 ran 300.05 s with TCP queue high-water marks 2 and 3. Software output yielded 2,938 and 3,685 images with 1 and 6 reported drops. Thermal status was 0. T11 remains partial for the hardware objective. UDP event 2839 is a different trial. Neither establishes long-term battery cost or a controlled radio comparison.

**Audio.** Incoming codec ID 1032 carried variable-length 40 ms Opus frames. The mapped stream format is 16 kHz mono. Decode incoming packets separately from the speaker path. T09.talk produced Clean and full-duplex results for a generated tone. T09.siren produced Loud & Clear on both cameras using a three-second 800–2400 Hz sweep at −1 dBFS and maximum volume. Require explicit confirmation, safe distance and rollback. These ratings do not verify microphone quality.

**PTZ.** Send bounded relative operation values 1/2 for paired horizontal moves and 3/4 for vertical moves. Use feedback, not guessed degrees. Seven of eight ACKs were around 88–93 ms, one took 468 ms. Image-based stop estimates were typically 0.7–1.1 s from command with a 1.575 s outlier. Motion was estimated on a 24 px grid with a 350 ms settling rule. A zero residual does not prove pixel-perfect positioning. Implement software presets with a move budget, progress check, timeout and manual cancel.

### Offline evidence and recovery policy

| Evidence | Interpretation |
| --- | --- |
| T14.10, T14.70, T14.300 | Successful cached reconnect at those offsets after session close. Ticket issuance predates the start of the timer. |
| T15.cached event 2512 | Successful reuse at ticket age 481.056 s. The camera remained powered, so this is neither a validated cold boot nor a 481 s post-close checkpoint. |
| T13.warm event 3208 | First gaps at 240.207 and 240.848 s, followed by TCP connection resets. Both uptime counters advanced 278 s over about 278 s. No reboot evidence. The full uninterrupted soak failed. |
| T13 post-soak recovery | Cached TCP handshakes took 160 and 102 ms. The corresponding recovery attempts took 1,504 and 1,707 ms including media readiness. |
| T13.recovery event 3217 | Separate forced-disconnect local recovery took 704 ms end to end. |

Watch frame age and socket errors. On loss, preserve telemetry, dispose of the old session, retry the cached ticket over TCP and verify a newly decoded frame. Rediscover a stale route, use bounded retry with jitter and offer UDP fallback. Refresh credentials only when upstream is available and needed. Show an explicit offline/reconnecting state. Do not force a disconnect every four minutes or confuse discovery failure with authentication rejection.

### SD gallery and export

**Production allowlist is exactly 1, 5 and 6.** The diagnostic app also had a fixed 11 query. Do not carry that probe, custom bodies or exploratory command dispatch into MiCam.

Use encrypted CS2 channel 1 with one RDT operation in flight. The bridge writes little-endian 32-bit command and body length, followed by the body. Decrypt each chunk independently, then reassemble the 12-byte command, payload length and status header plus payload. Validate command, status, exact length, deadlines and cancellation. Keep the 1,024-byte request ceiling and 2,048-byte plaintext chunk bound. Stream recordings to private storage.

| ID | Request | Evidence and production behavior |
| --- | --- | --- |
| 6 | Empty body | Binary timeline in 31.677–56.305 ms. Require an 8-byte record stride. The first LE uint32 is a usable Unix start in seconds. Keep the remaining four bytes opaque. Validate timestamps before indexing. |
| 5 | Four-byte LE start from 6 | Four 640×360 JPEGs, 28.6–45.0 decimal KB, 29.6–53.4 ms transfer. Older and recent samples on both cameras visually matched. Validate FF D8 and FF D9, dimensions and decode. Cache by camera and start. |
| 1 | Same start encoding | Complete MP4 files at 3.72–4.06 decimal MB/s, HEVC video and Opus audio. Local length and SHA-256 readback matched the received stream. Playback and seeking passed on both. Preserve original bytes for single-clip export. |
| 11 | Historical fixed empty JSON object | Both returned 0xFFFFFFFF and zero body bytes. Rejected on this request shape. Exclude from production. |
| 2–4, 7–10 and all other IDs | Disabled | Permanently block unmapped requests. Never blind-probe, including with empty bodies. |

The historical comparison establishes matching scenes, not exact frame offsets. On a missing image, refresh the index and preserve the requested timestamp. A neighboring recording must be labeled separately. For an already downloaded MP4, use Android `MediaMetadataRetriever.getScaledFrameAtTime(0, OPTION_CLOSEST_SYNC, 640, 360)`. Baseline extraction took 204–287 ms plus 9–10 ms JPEG compression with zero extra downloads. No FFmpeg dependency is required. Bound cache size, clear private media on sign-out and export only by explicit user action. Implement calendar grouping, seeking and playback speed locally. Multi-clip export needs container-aware remuxing and timestamp continuity checks.

## Consolidated gaps, client bugs and hard boundaries

### A. Known Android client bugs to fix in MiCam

1. **Live voice screech (T09.1.voice).** Silent-room feedback reported noise with PCM peak 6,796 (event 2957). The exact cause is unresolved. The bench already uses Kotlin `alaw` for tone, siren and voice. Go sends encoded bytes. For MiCam, port the verified mapping to one Go PCMA8 encoder, compare byte-for-byte against known vectors and route every source through it. Capture mono signed PCM16 at 8 kHz into `ShortArray(160)`, handle short reads, serialize little-endian across the bridge and send 160 A-law bytes every 20 ms (50 packets/s). Check negotiated rate, clipping, queue delay, speaker stop and AEC/NS state. Compare headphones, muted push-to-talk and live duplex before declaring a fix.
2. **Qualcomm decoder startup (T10/T11).** Both c2.qti.hevc.decoder.low_latency and c2.qti.hevc.decoder failed at start with MediaCodec.error_1100 (ERROR_INSUFFICIENT_RESOURCE). Advertised capacity is insufficient evidence. Gate startup on VPS/SPS/PPS and IDR, provide Annex-B csd-0, release failed instances, retry without low-latency options and fall back automatically to c2.android.hevc.decoder. It sustained smooth dual 2K at thermal status 0 in the measured trial. Validate visible Surface output and headless ByteBuffer timing separately. Recheck resource use on sustained runs.

### B. Unverified or operator-skipped tests

| Ledger item | What would close it |
| --- | --- |
| T15 true offline cold boot | Earlier apparent pass lacked a power cycle. v0.1.5 skipped it. Prove uptime reset while upstream remains absent, rejoin, local reads and cached first frame independently. |
| T14.1800 | Prior trials lost offline preconditions or were skipped. Repeat with uninterrupted network evidence and separate peer discovery from ticket rejection. |
| T10 native absolute coordinates | Require a documented setter and repeatable targeting from different starting positions. Relative feedback alone is insufficient. |
| EXT_SD | Power down and inspect a card read-only for actual layout, diagnostic logs and recording metadata. Network MP4 delivery does not establish on-card layout. |
| EXT_ISOLATION | Test a second hotspot client against both cameras and the host before choosing direct desktop or TV access. |
| EXT_PCB | Physical evidence is required for SoC, flash, Wi-Fi IC, security chip, bootloader and UART claims. No invasive work is needed for this plan. |
| EXT_RDT and feature parity | Remote seek, event schema, native speed controls, lens correction, event subscription, cross-client interoperability and sustained power cost remain open. Treat patrol, detection zones and additional analytics as future host-side features. |

### C. Confirmed camera, firmware and platform boundaries

- Local miIO set_motor timed out with object and array payloads both idle and streaming. No mapped motor actions were returned. Use MISS only on this firmware. Timeouts cannot rule out a different undocumented command.
- miIO.info omitted mcu_version. SIID 7 offered no readable AI properties. Represent missing fields as unknown.
- RDT 11 was rejected. Unmapped commands remain permanently disabled by client policy. Their effects are unknown. Six fetch_plugin variants (10070, 10100, 10120 with and without IN) produced no download_url. The three validated reads need no JS plugin.
- OS_SMB remains a deployment boundary. Do not depend on hosting legacy SMBv1 on privileged TCP 445 from the unrooted Android app. No successful bind or NAS service was demonstrated. Use RDT instead. This is not a universal claim about every Android kernel configuration.

## Later regression evidence · v0.1.6

The independent follow-up reproduced both full MP4 downloads and three visual JPEG matches. One oldest camera 2 entry returned zero length with status zero. The cause is unknown. Both recent comparisons agreed with local frames. Five local trials per camera yielded median extraction-plus-compression times of 326 and 301 ms. Native heap change was about 58 MiB per series. Measure retained memory before diagnosing a leak.

Both subtype 3 probes and eight extended variants missed CS2 ACKs. Immediate hard reconnect also failed once. T13 stalled earlier, T14.1800 received no CS2 discovery reply and T15 rejoin timed out. These failures justify retries and explicit degraded states. They do not establish a fixed recycle lock or a ticket expiry. The microphone issue persisted. Do not replace the baseline with an assumption of universal success.

## Standalone MiCam target architecture and build plan

| Owner | Responsibilities |
| --- | --- |
| `:core-protocol` | Reusable pure Go with thin gomobile bindings. Own signed i2 requests, ticket handling, miIO, CS2, MISS, RDT allowlist, packet pacing, media parsing and session recovery. Keep UI and Android APIs outside the core. Preserve upstream notices. |
| `:core-network` | Android SoftAP enumeration, validated upstream observation, binding inputs, route invalidation and network-change events. Keep local operation independent of internet validation. |
| `:app` | Kotlin and Compose, Keystore, scoped storage, lifecycle, MediaCodec, AudioRecord/AudioTrack, per-camera state, gallery and diagnostics. Start connected-device foreground work from visible UI. Scope wake locks to active work and microphone access to explicit talk. |

| MiCam milestone | Deliverable and acceptance gate |
| --- | --- |
| v0.1.0 · Live Monitor | Dual TCP-first views, keyframe cache, hardware startup fix and automatic software fallback. Recover from observed ~240 s interruptions without manual intervention. Measure first decoded frame and run repeated offline cycles. |
| v0.2.0 · Control and audio | Relative PTZ and bounded software presets, clean microphone calls, push-to-talk and confirmed burglar siren. Verify stop, interruption and volume recovery. |
| v0.3.0 · Gallery and export | RDT 6 timeline, lazy RDT 5 thumbnails, RDT 1 playback and original-file export. Exercise empty responses, SD rotation, interrupted transfers, local frame fallback and offline cache eviction. |
| v0.4.0 · Local Hub | Add an opt-in authenticated LAN hub, Windows Tauri v2, Chrome WebApp and Android TV. Share camera sessions. Test isolation, browser codec support and a compatible gateway path before promising direct HEVC playback. Keep camera credentials on the host. |

### Implementation evidence

Trace [i2 exchange](../core-protocol/bridge/cloud.go), [LAN binding](../core-protocol/bridge/lan.go), [CS2 queues](../core-protocol/cs2/conn.go), [MISS and RDT framing](../core-protocol/bridge/session.go), [bounded transfers](../core-protocol/bridge/clip.go) and [index selection](../core-protocol/bridge/rdt_samples.go). Android references are [media](../app/src/main/java/dev/micam/bench/Media.kt), [voice](../app/src/main/java/dev/micam/bench/Voice.kt), [stream tests](../app/src/main/java/dev/micam/bench/StreamTests.kt), [offline trials](../app/src/main/java/dev/micam/bench/Offline.kt) and [thumbnail review](../app/src/main/java/dev/micam/bench/RdtReview.kt). These are bench implementations. The roadmap defines the intended production behavior.
