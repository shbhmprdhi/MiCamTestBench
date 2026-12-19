# MiCamTestBench — Engineering Specification & Build Prompt

## 1. Objective & Scope
Build **`MiCamTestBench.apk`**, a fresh, personal-use Android research and benchmarking application (hosted in a **public** GitHub repository, for personal validation rather than public app-store distribution) to empirically resolve every remaining hardware, protocol, codec, PTZ, audio, and offline-hotspot unknown for **two Xiaomi 360° Home Security Camera 2K (`MJSXJ18CM`)** units.

* **Purpose:** Produce a verified, machine-readable + human-readable telemetry bundle that completes the engineering architecture document before building the final multi-platform `MiCam` application—and **explicitly flags any missing information, failed probes, or app/OS/camera architecture limitations** in a dedicated section of the report so nothing is silently dropped or guessed when building the main project.
* **Reusable Core Architecture:** Design the codebase as a clean multi-module repository so the networking, auth, and camera protocol layers live in dedicated, reusable library modules (`:core-protocol`, `:core-network`) beneath the test-bench app shell (`:app`). The core modules must be clean enough to drop directly into the future production app.
* **Creative & Exploratory Mandate:** Treat the test matrix below as the **baseline**, not a ceiling. Choose the best language/libraries for the core (e.g., Go via `gomobile` or Rust via JNI—Go is strongly suited if leveraging/patching `AlexxIT/go2rtc`'s `xiaomi`/`miss`/`cs2` stack), build whatever verification views help the user visually or audibly confirm test results (e.g., live telemetry console, optional frame/snapshot sanity check, interactive probes), and add any extra diagnostic tests you discover that expose useful device capabilities, undocumented MIoT properties, or firmware quirks.

---

## 2. Target Hardware & Network Environment
* **Host Phone:** Xiaomi Mi 11 Lite NE 5G (`arm64-v8a`, Snapdragon 778G) running **PixelOS (Android 16, unrooted)**.
* **Network Topology:** The phone itself acts as the **Wi-Fi Hotspot (SoftAP)**. Both `MJSXJ18CM` cameras are already paired to the Xiaomi Home app and connected directly to this phone's hotspot.
* **Target Cameras (2 units):**
  * **Retail Model:** Xiaomi 360° Home Security Camera 2K (`MJSXJ18CM`), India launch Jan 2024, SKU/SN prefix `50478`, EAN `6941812748275`, OEM Dongguan Sharetronic Data Technology Co., Ltd. (IEEE OUIs `68:EE:4B`, `00:25:09`).
  * **Expected MIoT Identity (verify empirically):** `chuangmi.camera.029b06` (`029a02` India edition, PID `#78392`, URN `urn:miot-spec-v2:device:camera:0000A01C:chuangmi-029b06:1`, firmware branch `5.1.6_xxxx`, cloud region **`i2`**).
  * **Hardware Profile:** 3MP `2304 × 1296` H.265 (~20 fps), F/1.6 lens, 940 nm IR, 360° H / 108° V PTZ, 2.4 GHz 802.11 b/g/n, microSD ≤256 GB, NAS (SMBv1), two-way audio.

---

## 3. Protocol Baseline & Known Quirks to Engineer Around

### 3.1 Four-Stage Camera Protocol Stack
1. **Stage 1 — Cloud Auth & Key Exchange (Region `i2` ONLY):**
   * Use `i2.api.io.mi.com` and `i2.business.smartcamera.api.io.mi.com`. **Never** use `in.*` (`in.business.smartcamera.api.io.mi.com` returns `NXDOMAIN`).
   * `passToken` expires after ~72 hours (`421 Unauthorized`); persist session securely and detect expiry cleanly.
   * Per streaming session: generate an ephemeral **X25519** keypair (`client_private`, `client_public`) and call `POST /v2/device/miss_get_vendor` (`did`, `client_public`, `support_vendors=TUTK_CS2_MTP`) using Xiaomi's RFC 6229 RC4-drop request signing chain.
   * Response returns `vendor=cs2`, `p2p_id`, `device_public`, and cloud-signed ticket `sign`. **Expose a capture hook** to persist `(client_private, client_public, device_public, sign, p2p_id)` locally (encrypted) for offline ticket-reuse TTL testing.
2. **Stage 2 — Local CS2 Discovery & Asymmetric UDP Punching:**
   * Send 4-byte CS2 `msgLanSearch` (`f1 30 00 00`) on local **UDP port `32108`**.
   * **Broadcast-only quirk (`go2rtc#2854`):** Predecessor `029a02` silently ignores unicast `msgLanSearch` and only answers subnet broadcasts. Test **both** unicast and directed subnet broadcast and log which succeeds.
   * **Ephemeral reply port quirk (`go2rtc#2393`, `#2424`):** Cameras reply with a 24-byte `msgPunchPkt` (`f1 41 00 14 ...`) from a **random high UDP source port** (not `32108`). Keep UDP sockets **unconnected** and read sender IP/port dynamically.
3. **Stage 3 — Encrypted Local MISS Session (`cs2+udp` & `cs2+tcp`):**
   * Derive X25519 ECDH shared secret (`client_private` + `device_public`) → RFC 8439 **ChaCha20** encryption; authenticate locally with `client_public` + `sign`.
   * Key opcodes: `0x110` (`cmdDevInfoReq`), `0x10B` (`cmdGetAudioFormatReq`), `0x102` (`cmdVideoStart` with `videoquality`/`subtype` `0`–`5`), `0x112` (`cmdMotorReq`, JSON `{"operation": N}` where `1=Left, 2=Right, 3=Up, 4=Down`; reply `0x113`), `MISS_CMD_SPEAKER_START_REQ` / `RESP` / stop.
   * **Reference Protocol Fixes to Include/Verify:**
     1. `dcff5f0` (`#2679`): Fix `WritePacket` payload copy bug that causes garbled/crackling speaker talkback.
     2. `#2057`: Background `ReadCommand()` drain loop + adequate `popBuf` (`250`/`256`) to prevent 1–3 minute stream freezes.
     3. `#2854`: Directed subnet broadcast `msgLanSearch`.
     4. `#2006`: Handle 16 kHz PCMA alongside 8 kHz PCMA and 20 ms Opus frames (newer 5.1.x units sometimes stream 20 ms Opus even when `0x10B` reports `"g711a"`).
     5. MISS `0x112` PTZ support.
     6. Optional in-memory 2-second GOP/IDR ring-buffer measurement (`#1887`/`#2794`).
   * **Go `internal/` Import Guardrail:** If reusing code from `AlexxIT/go2rtc`, remember Go prohibits external modules from importing any `internal/` package. Copy/vendor the required `xiaomi`, `miss`, `cs2`, and crypto packages directly inside `/core-protocol/` rather than importing them as a remote Go module.
4. **Stage 4 — Offline Local `miIO` UDP `54321` Client:**
   * Implement a lightweight native `miIO` UDP `54321` client (32-byte header + MD5 key/IV derivation + AES-128-CBC encryption using the 32-char device `token`) so offline control runs completely without cloud or external tools.
   * Support `miIO.info`, `set_motor` (`{"operation": N}`), and MIoT `get_properties` / `set_properties`.
5. **RDT Sub-Protocol (Allowlisted Read Checks):**
   * Xiaomi SD metadata/thumbnails use RDT over CS2 (`sendRDTJSONCommandToDevice` / `sendRDTCommandToDevice`): max **1024-byte** outbound request, inbound payloads >**2048 bytes** split into 2048-byte chunks requiring reassembly, **strictly serialized** (one in-flight command at a time).

### 3.2 Android 16 (Unrooted) SoftAP Networking & Runtime Rules
* **Dynamic Subnet Enumeration:** Android 11+ randomises `192.168.<x>.1/24` across hotspot restarts. Never hardcode camera IPs; enumerate active SoftAP interfaces (`ap0`, `swlan0`, `wlan1`, `wlan2`) via `NetworkInterface.getNetworkInterfaces()` to get live gateway IP + directed broadcast address, and re-scan automatically after any network toggle.
* **No `/proc/net/arp`:** Blocked on unrooted Android 10+. Discover cameras purely at Layer 7 via UDP `32108` (`msgLanSearch`) and UDP `54321` (`miIO` hello broadcast), matching `did` / `p2p_id` to live IPs.
* **Multi-Homed Socket Binding:** When Mobile Data and Hotspot are both active, unbound sockets route over cellular (`rmnet`). Explicitly bind local CS2 and `miIO` sockets to the SoftAP interface IP while allowing Xiaomi Cloud HTTPS requests to use the default internet network.
* **Single-Session Ceiling & 60 s Recycle Lock:** Stock Xiaomi cameras typically allow one active P2P session and impose a ~60-second camera-side recycle penalty after hard disconnects. Include a pre-flight reminder to **Force Stop the Xiaomi Home app** and honour a configurable **65-second cooldown** (with countdown + manual override) after hard drops so tests do not cross-contaminate.
* **Android 16 Foreground Service & Network Security Guardrails:**
  * Use `foregroundServiceType="specialUse"` or `"connectedDevice"` (avoid `dataSync`, which hits OS runtime limits during long offline soak tests).
  * If using `foregroundServiceType="specialUse"`, you **MUST** declare `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="..." />` inside the `<service>` element in `AndroidManifest.xml`, plus `FOREGROUND_SERVICE_SPECIAL_USE`, otherwise Android 14–16 throws an immediate crash on `startForeground()`.
  * Include a `network_security_config.xml` allowing cleartext traffic strictly for `127.0.0.1`/local LAN ranges if any local probe uses HTTP, while keeping HTTPS enforced for external endpoints.

---

## 4. Application Flow, UX & Functional Requirements

### 4.1 Permissions & Background Stability (On Startup)
Prompt cleanly with clear rationale and live grant-status indicators for:
* `POST_NOTIFICATIONS` (for persistent Foreground Service & progress updates).
* Battery optimisation exemption (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) + OEM background restriction check.
* Android 16 Local Network permission (LAN UDP unicast/broadcast).
* `PARTIAL_WAKE_LOCK` + long-running Foreground Service.
* `REQUEST_INSTALL_PACKAGES` (requested when invoking the in-app updater).

### 4.2 Xiaomi `i2` Authentication Flow
Run after permissions are granted. Because Xiaomi's password flow frequently triggers captcha/slider/2FA loops, support resilient login with fallbacks:
* **Email/Phone + Password** with embedded **Android `WebView`** handling Xiaomi captcha, slider, and SMS/email OTP seamlessly.
* **Fallback A — Token / Credential JSON Import:** Paste or import extracted session/device JSON (`userId`, `passToken`/`ssecurity`/`serviceToken`, or per-camera `did`, `token`, `model`, `mac`) so testing is never blocked by Xiaomi anti-bot changes.
* **Fallback B — QR-Code Login** (optional if clean to include, scannable from a second device).
* Once authenticated, fetch and display the discovered `i2` camera list (selecting both `MJSXJ18CM` units automatically).

### 4.3 Test Runner, Handholding & Fault Tolerance
* **Primary Controls:** Clean, straightforward entry after login with a prominent **Start Tests & Benchmarks** button, **Resume / Re-run Failed or Remaining Tests**, and **Export Results**.
* **Live Visibility:** Overall progress bar, completed/failed/skipped/remaining test counts (`e.g., 7 / 16`), elapsed timer, current step name, live human-readable status line, an expandable live telemetry log viewer, and a post-run **Resolved vs. Flagged Gaps & Limitations** summary before exporting.
* **Manual Action Handholding:**
  * Every automated test explicitly shows **"No user action required"** so the user knows the app is working autonomously.
  * When a test requires manual intervention (e.g., *Force Stop Xiaomi Home*, *Disable Mobile Data while keeping Hotspot ON*, *Power-cycle Camera 1*, *Confirm 1 kHz speaker test tone clarity*), pause cleanly, display **what the test measures**, **exact step-by-step instructions**, live auto-detection where possible (e.g., detecting cellular internet drop or camera reappearance on SoftAP), and explicit **Done / Retry / Skip** controls.
* **Crash-Safe, Resumable State Machine:**
  * Persist test state, cached auth/tickets, and raw telemetry to disk (SQLite/Room + append-only `events.jsonl`) after **every single sub-step**.
  * If any test fails, times out, or cannot gather data, record the exact error/stack/raw payload, **flag the corresponding knowledge gap**, and **automatically proceed** to the next independent test.
  * Survive app closures, screen locks, and network-toggle process kills; allow resuming from the last unfinished step or selectively re-running failed/skipped tests.

### 4.4 In-App GitHub Release Updater (Public Repo)
* Inject `GITHUB_REPOSITORY` (e.g., `owner/repo`) and monotonically increasing `versionCode` (derived from `github.run_number` in CI) into `BuildConfig` at build time—never leave hardcoded placeholders.
* Query the public GitHub Releases API (`/repos/{owner}/{repo}/releases/latest`) with no PAT required; compare published release version/code against `BuildConfig.VERSION_CODE` / `VERSION_NAME`.
* Display release notes, download the signed `.apk` asset with a live progress bar, verify SHA-256 against `SHA256SUMS.txt` if present, and launch Android's `PackageInstaller` / `FileProvider` upgrade flow.
* **Keystore Continuity:** All GitHub Actions builds must sign APKs with the **exact same release keystore** stored in GitHub Secrets so in-place upgrades succeed without uninstalling or wiping saved test state.

---

## 5. Required Test & Benchmark Suite
Design all packet and media inspection **natively inside the app** (no laptop, ADB, Wireshark, or `ffprobe` required) by instrumenting the protocol core's `PacketConn` (`ReadFrom`/`WriteTo` metadata + hex headers) and parsing raw HEVC Annex-B NALUs & audio frames directly in memory.

| Phase | Test ID & Name | Mode | Key Measurements & Unknowns Resolved |
| :--- | :--- | :--- | :--- |
| **0. Pre-Flight** | `T01_DeviceEnv` | Auto | Enumerate SoftAP interfaces (`ap0`/`swlan0`/etc.), gateway IP, subnet mask, broadcast IP; query Android `MediaCodecList` for `video/hevc` HW decoders, `FEATURE_LowLatency` (`KEY_LOW_LATENCY`), and `getMaxSupportedInstances()`; check `AcousticEchoCanceler.isAvailable()` and `NoiseSuppressor.isAvailable()`. |
| **0. Pre-Flight** | `T02_SessionClear` | Guided | Handhold user to Force Stop Xiaomi Home app + optional 65 s cooldown countdown to clear any existing P2P session lock. |
| **1. Identity** | `T03_CloudIdentity` | Auto | Query Xiaomi `i2` device list & MIoT specs for both cameras: verify exact `model` (`chuangmi.camera.029b06`?), `fw_version` (`5.1.6_xxxx`?), `did`, `mac`, `localip`, `p2p_id`, `vendor`, and raw `miss_get_vendor` JSON structure. |
| **1. Identity** | `T04_LanDiscovery` | Auto | Compare **unicast vs. directed subnet broadcast** `msgLanSearch` (`f1 30 00 00` on UDP `32108`) and `miIO` UDP `54321` hello; log exact camera IPs, `msgPunchPkt` hex header, **random ephemeral UDP reply ports**, and RTT. |
| **2. Local miIO** | `T05_MiioReadWrite` | Auto | Over local UDP `54321`: (a) run `miIO.info` (capture hardware/MCU/firmware/Wi-Fi RSSI fields); (b) read key MIoT properties (`camera-control.on`, `night-shot`, `wdr-mode`, `glimmer-full-color`, `image-rollover`, `indicator-light`, `speaker.volume`, `ai-detection`, `human-tracking`, `p2p-stream`); (c) execute a **reversible local `set_properties` write test** (read `indicator-light.on` → toggle → verify via `get_properties` → restore original state) to prove whether local MIoT writes work without cloud auth. |
| **3. Media & CS2** | `T06_TransportMatrix` | Auto | Test both **`cs2+udp`** and **`cs2+tcp`** handshakes; measure handshake latency, relay vs. direct LAN peer IP verification, and stability. |
| **3. Media & CS2** | `T07_SubtypeProbe` | Auto | Iterate `cmdVideoStart` (`0x102`) across `subtype` / `videoquality` = **`0, 1, 2, 3, 4, 5`**; parse raw HEVC VPS/SPS/PPS/IDR NALUs in-memory to log actual resolution (confirming which subtype yields `2304×1296`), profile/level, FPS, **GOP/IDR interval (ms & frames)**, bitrate (kbps), and Time-To-First-Frame (TTFF). |
| **3. Media & CS2** | `T08_AudioInspect` | Auto | Log raw `0x10B` (`cmdGetAudioFormatReq`) response AND inspect actual incoming audio packets (codec ID, frame byte length, packet interval ms) to determine whether live audio is **PCMA 8 kHz**, **PCMA 16 kHz**, or **20 ms Opus** (catching any mismatch with `0x10B`). |
| **3. Media & CS2** | `T09_TwoWayAudio` | Guided | **Full-duplex verification + codec sweep:** Keep live incoming video + audio active throughout the test. Execute `MISS_CMD_SPEAKER_START_REQ` → wait for `RESP` → send a 1.5 s 1 kHz tone using the codec detected in `T08` → prompt user (**Clean / Crackling / Distorted / Silent**). If not Clean, offer an interactive **codec-sweep fallback** cycling through **PCMA 8 kHz → PCMA 16 kHz → 20 ms Opus** (logging each result). Send `STOP` and confirm incoming audio resumes cleanly and the speaker does not stay latched. |
| **4. PTZ** | `T10_PtzMissAndMiio` | Auto + Optional Visual Confirm | Run safe paired nudges (`Left` → pause → `Right`, `Up` → pause → `Down`) over both **MISS `0x112`** and **local miIO `set_motor`**. Log raw JSON replies (checking if `angle`/`elevation` coordinates are returned) and ACK RTT. Use lightweight `MediaCodec` decoding to a headless grayscale `ImageReader` to compute real **frame-diff motion start/stop latency** (measuring real motor dead-time vs. ~1.4 s baseline) and relative pixel displacement asymmetry (with a manual-observation fallback if decode is unavailable). |
| **5. Concurrency & Decode** | `T11_DualCamAndDecode` | Auto | Open **both `MJSXJ18CM` units simultaneously** at verified 2K subtype for 5 minutes (configurable) while running a **real dual-2K hardware `MediaCodec` decode pass** (`KEY_LOW_LATENCY=1` into headless `Surface`/`ImageReader`). Log `ReadCommand()` drain counts, `popBuf` watermarks, packet loss, stalls (>2 s frame gap), hardware decode latency, dropped frames, and phone CPU/RAM/thermal deltas. |
| **5. Concurrency & Decode** | `T12_SessionLimits` | Auto | (a) **Graceful close vs. abrupt drop reconnect timing:** Measure reconnect latency after a clean `cmdVideoStop` + socket close vs. an abrupt socket kill (determining whether the ~60 s P2P recycle lock triggers on clean closes or only hard drops). (b) **2nd-session ceiling test:** While Session 1 is streaming on Camera 1, attempt to open a 2nd independent CS2 session for 10 s to verify whether `029b06` strictly enforces a 1-session cap or allows 2 concurrent clients. |
| **6. Offline Suite** | `T13_OfflineWarmSurvival` | Guided | Start both 2K local streams online → prompt user to **turn Mobile Data OFF (keep Hotspot ON)** → auto-detect internet loss → track stream continuity for 15 minutes (configurable, with early-stop option) to verify whether streams remain local and whether `miio_client` triggers any offline camera reboot. |
| **6. Offline Suite** | `T14_OfflineTicketTTL` | Guided | Capture fresh `(client_private, client_public, device_public, sign, p2p_id)` while online → prompt user to turn **Mobile Data OFF** → close session → attempt pure-local CS2+MISS reconnect using cached ticket at **10 s, 70 s (post-recycle), 5 min, and 30 min** (configurable checkpoints) to measure offline ticket reuse TTL. |
| **6. Offline Suite** | `T15_OfflineColdBoot` | Guided | With **Mobile Data OFF**, prompt user to power-cycle Camera 1 → poll for 3 minutes: (a) does camera rejoin SoftAP, (b) do local `miIO` UDP `54321` calls (`miIO.info`, `set_motor`, reversible `set_properties`) respond, (c) does UDP `32108` `msgLanSearch` respond, (d) does cached-ticket CS2 dial work or fail after cold boot? |
| **7. Exploratory** | `T16_RdtAndExtras` | Auto / Interactive | Probe `0x110` (`cmdDevInfoReq`) full JSON, verify allowlisted RDT 1, 5, 6 and fixed 11 queries, compare historical thumbnails, and benchmark the local Android sync-frame fallback. Unmapped IDs and custom payloads are disabled (e.g., warm-session keep-alive idle timeout, hotspot reconnect recovery time). |

---

## 6. Single-File Exportable Report, Gap Flagging & Secret Redaction
Provide a one-tap **Export Report** action (using Android's native Share Sheet and `ACTION_CREATE_DOCUMENT`) that generates a single self-contained archive:
* **Filename:** `MiCamTestBench_Report_<YYYYMMDD_HHMMSS>.zip`
* **Contents inside the `.zip`:**
  1. `summary.json` — Clean, structured roll-up mapped directly to every test ID and architecture unknown (device identity, verified 2K subtype, exact GOP/FPS/bitrate, true audio codec vs. `0x10B`, talkback codec-sweep verdict, local `set_properties` write verdict, PTZ coordinate/dead-time/asymmetry metrics, dual-cam stability + real HW decode metrics, graceful-vs-hard reconnect & 2nd-session ceiling results, offline warm/ticket-TTL/cold-boot verdicts, phone `MediaCodec`/AEC capabilities) **plus a mandatory top-level `unresolved_gaps_and_limitations` array and `main_project_readiness` summary**.
  2. `GAPS_AND_LIMITATIONS.md` — Auto-generated, human-readable report dedicated strictly to **anything still missing, unverified, failed, skipped, or unobtainable via the APK**, grouped by root cause so it can be pasted directly into the main `MiCam` architecture review.
  3. `events.jsonl` — Crash-safe, append-only raw event timeline written live during execution (timestamped state transitions, socket metadata, hex headers, raw JSON replies, latencies, exceptions).
  4. `device_env.json` — Host phone OS/build info, SoftAP interface snapshots, codec capability matrix, and app version/commit SHA.

### 6.1 Mandatory Unresolved Gaps & Limitations Schema
Every knowledge requirement needed to build the final `MiCam` project must be assigned an explicit status (`RESOLVED`, `PARTIALLY_RESOLVED`, or `UNRESOLVED`). Any item not `RESOLVED` must appear in `summary.json` (`unresolved_gaps_and_limitations[]`) and `GAPS_AND_LIMITATIONS.md` with:
* `gap_id` & `related_test_id`
* `classification`: one of:
  * `ANDROID_OS_LIMITATION` (e.g., unrooted Android 16 sandbox blocks `/proc/net/arp`, raw packet capture/`tcpdump`, privileged SMB port `445`, or direct microSD block access)
  * `APP_TESTBENCH_LIMITATION` (e.g., probe not implemented, missing parser, RDT schema unknown without plugin extraction)
  * `CAMERA_OR_FIRMWARE_LIMITATION` (e.g., firmware omits `angle`/`elevation` in `set_motor`, rejects local `set_properties` offline, rejects cached `sign` tickets offline, enforces 60 s P2P recycle lock, or reboots when cloud-isolated)
  * `TEST_FAILED_OR_TIMED_OUT` (runtime failure, auth error, or unexpected camera response—include exact error code/snippet)
  * `USER_SKIPPED_OR_INCOMPLETE` (test skipped or interrupted)
  * `EXTERNAL_MANUAL_CHECK_REQUIRED` (inherently outside an Android APK's reach)
* `missing_information`: exact fact or parameter still unknown.
* `reason_and_evidence`: why the app could not determine it (OS constraint, firmware behaviour, or error log reference).
* `main_project_impact`: which design decision in the final `MiCam` build doc depends on this gap.
* `recommended_resolution_path`: exact alternative way to collect it (or architectural workaround).

**Pre-Seeded External / Non-APK Gaps to Auto-Flag in Every Report** (unless resolved via an optional user-imported note/file in the app):
1. **MicroSD Card Offline Filesystem Audit (`EXTERNAL_MANUAL_CHECK_REQUIRED`):** Reading `/log/diagnosis.txt` (for exact SoC/kernel/board ID), verifying whether `/MIJIA_RECORD_VIDEO/YYYYMMDDHH/` stores 1-minute `.mp4` files or pre-allocated 128 MiB `.bin` chunks, and checking native recorded clip codec/bitrate require physically reading the SD card on a PC or USB-OTG reader.
2. **Exact `029b06` RDT SD-Playback JSON Schema (`APP_TESTBENCH_LIMITATION` / `EXTERNAL_MANUAL_CHECK_REQUIRED`):** Extracting calendar-day, thumbnail, seek, and `1x`/`4x`/`16x` playback JSON command keys requires downloading and inspecting the `chuangmi.camera.029b06` MiHome React Native JS plugin bundle from `home.miot-spec.com` on a PC.
3. **Hotspot Client-to-Client Isolation Check (`EXTERNAL_MANUAL_CHECK_REQUIRED`):** Confirming whether a second client (Windows laptop / Android TV) connected to the PixelOS hotspot can reach camera IPs directly or must route exclusively through the phone's SoftAP gateway IP (`192.168.x.1`) requires testing from a second device.
4. **SMBv1 Port 445 Hosting on Unrooted Phone (`ANDROID_OS_LIMITATION`):** Flag explicitly that unrooted Android cannot bind TCP port `445` for stock Xiaomi SMBv1 NAS archiving.
5. **Physical PCB & Hardware Internals (`EXTERNAL_MANUAL_CHECK_REQUIRED`):** SoC (`T31x` vs. `SSC3xx`), SPI NOR, Wi-Fi IC, MJA1 absence, and UART pad layout cannot be proven purely over network protocols (only needed if custom firmware is ever pursued).

### 6.2 Mandatory Automatic Secret Redaction
Before writing any exported file, deterministically redact all sensitive credentials (`passToken`, `ssecurity`, `serviceToken`, `userId`, email/phone, 32-char camera `token`, `client_private`, full `sign` blob, and real MAC/BSSID if desired) with consistent placeholders (e.g., `<CAM1_TOKEN_REDACTED>`, `<SIGN_LEN_128B_REDACTED>`) while preserving byte lengths, key names, and structural validity so the exported `.zip` can be safely shared with AI tools or committed to GitHub.

---

## 7. Repository Layout & GitHub Actions CI/CD
* **Suggested Module Structure:**
  * `/core-protocol/` — Go (`gomobile` `.aar`) or Rust (JNI) library: Xiaomi `i2` auth, vendored/patched CS2/MISS engine (no remote `internal/` imports), packet sniffer wrapper, in-memory HEVC/audio inspector, `miIO` UDP `54321` client.
  * `/core-network/` — Android SoftAP interface enumeration, multi-homed socket binding helpers, network state observer.
  * `/app/` — Kotlin Android UI, Room/SQLite resumable test orchestrator, Android 16-compliant Foreground Service, `MediaCodec` + `ImageReader` decode/frame-diff helper, gap/limitation analyzer, secret redactor, `.zip` exporter, public GitHub Releases self-updater.
  * `/.github/workflows/build-release.yml` — Automated CI/CD pipeline.
* **GitHub Actions Build Optimization & Signing:**
  * Target **`arm64-v8a` ONLY** (skip `armeabi-v7a`, `x86`, `x86_64`) to keep builds fast and APK lightweight.
  * Pin exact versions of Go, `gomobile`, Android NDK, JDK, and Gradle; enable GitHub Actions caching for Go modules (`~/go/pkg/mod`, `~/.cache/go-build`) and Gradle (`~/.gradle/caches`).
  * Auto-derive monotonically increasing `versionCode` from `github.run_number` and inject `GITHUB_REPOSITORY` into Gradle `BuildConfig` fields at build time.
  * Sign every CI build with a deterministic release keystore injected via GitHub Secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) so in-app updates always succeed without signature mismatches.
  * Auto-publish signed `MiCamTestBench-v<version>.apk` + `SHA256SUMS.txt` to GitHub Releases on version tags (and attach signed APKs as workflow artifacts on pushes to `main`), and document the exact required GitHub Secrets in `README.md`.
