# MiCamTestBench

Personal Android test bench for two stock Xiaomi MJSXJ18CM cameras paired to Xiaomi Home in India. The target is an arm64 handset running Android 16 and hosting the cameras on its own 2.4 GHz hotspot. The minimum Android version is 13 (API 33).

[Download the latest signed release](https://github.com/shbhmprdhi/MiCamTestBench/releases/latest) · [Build history](https://github.com/shbhmprdhi/MiCamTestBench/actions/workflows/build-release.yml) · [Test specification](docs/TESTBENCH_SPEC.md) · [Architecture reference](docs/Xiaomi%20MJSXJ18CM%20Local%20Camera%20Architecture.md)

## Building the standalone MiCam app later

Start with the [hardware verdict and protocol tables](docs/Xiaomi%20MJSXJ18CM%20Local%20Camera%20Architecture.md), then use the [implementation handoff](docs/MICAM_HANDOFF.md) for the first live view, failure recovery and acceptance checks. The [offline test vectors](docs/MICAM_TEST_VECTORS.md) contain synthetic data for the new repository. The test specification describes the diagnostic app. Its exploratory probes and release workflow belong here.

A green build verifies software, packaging and signing. Only an on-device report can establish which firmware, transport, 2K subtype, speaker codec or offline behavior these particular cameras support.

## Upgrade from earlier versions

Install v0.1.6 over the original APK without uninstalling or clearing storage. The application ID, signing certificate, database schema, encryption alias and saved run identifiers stay unchanged. Use **Resume remaining & failed tests** on the home screen to include new measurements as well as incomplete ones. The narrower results filter repeats only recorded failures, partial results and skips. Select a single test from the gear sheet. Review the original ZIP separately for evidence from before the update.

The top badges show the hotspot address and validated cellular or Wi-Fi upstream independently. Offline steps advance automatically when the hotspot remains available without validated upstream. A manual override always records the observed networks and advances. Conflicting evidence keeps the result partial. No external connectivity probe runs during offline timings.

### Timing and evidence in v0.1.6

T02 overlaps the recycle period with account and local discovery checks. T07 extended variants may finish after 4.5 seconds when a complete GOP, at least 60 frames and three consecutive stable intervals are present. FPS and bitrate tolerance are 3% and 5%. Other variants keep the 6.5 second window. Shorter windows can change averages. T11 dual decode, T13 warm soak and T14 ticket checkpoints retain their configured durations.

New journal entries record the build and revision. Older measurements are marked legacy_unknown when the originating build is unavailable. Use the RDT shortcut on a saved run with the original selection. It defers pending LED and volume restoration until a normal resume. The new comparison needs one approved MP4 per camera and two thumbnail checks even if an earlier version passed. The source file is temporary.

The local benchmark reports five extraction and compression trials, process CPU time and native heap change. Cache hits count in-run source reuse. RDT 5 timings cover two distinct timestamps. With small samples nearest-rank P95 is the observed maximum. The comparison uses mean absolute difference on a 32 × 18 luma grid. Values at or below 1 between historical samples flag possible duplicates. Values above 25 against the local frame flag possible mismatches. Lighting changes, static scenes and sync-frame timing can confound these heuristics. Operator confirmation remains necessary.

### Safe RDT review in v0.1.6

**Settings → RDT 1, 5, 6, 11 · Read-only checks** runs only the fixed, allowlisted operations on the selected cameras. The full suite also includes these checks. No UI, saved setting or runner can send a custom RDT command or body. IDs 2–4 and 7–10 are disabled because their meanings and side effects remain unknown.

| ID | Operation |
| --- | --- |
| 1 | Download one selected historical MP4 after operator approval. Verify byte count and SHA-256 readback, inspect tracks, and review playback and seeking. |
| 5 | Fetch two JPEGs for distinct older and recent index timestamps per camera. Validate JPEG boundaries, decode and require 640 × 360. Log size, first-chunk and total transfer time. |
| 6 | Read the recording index. Eight-byte records and their timestamps are interpreted as candidates until the operator verifies them. |
| 11 | Send only the fixed empty-object event-status query. Empty or rejected replies do not establish its semantics. |

For each RDT 5 image, compare the displayed timestamp with the corresponding historical recording and choose **Matches historical clip**, **Stale or live frame**, **Corrupted** or **Cannot verify**. The recent clip is playable locally when available. For the older sample, compare against Xiaomi Home and force-stop it again before continuing to avoid a camera session conflict. Use **Cannot verify** if the exact recording cannot be checked. Missing samples and unconfirmed matches remain flagged.

The local fallback uses the same RDT 1 MP4 and Android `MediaMetadataRetriever.getScaledFrameAtTime` with `OPTION_CLOSEST_SYNC` at time zero, requesting 640 × 360. It compresses a JPEG at quality 85 and logs extraction time, compression time, dimensions and temporary cache size. The RDT 5 image and local frame are shown together when available. A closest sync frame can differ from the camera thumbnail. No additional camera download or FFmpeg is used.

The clip and JPEG are kept only in private temporary cache and deleted when the run ends. If the process is killed, the next run removes abandoned bench temporary files. Recordings and images are excluded from exported ZIPs. The clip requires at least 80 MiB of free cache space and is capped at 64 MiB. Resuming the new fallback may require one new, explicitly approved RDT 1 download because earlier releases deleted their temporary files.

[Protocol inventory and camera settings](docs/PROTOCOL_INVENTORY.md)

- T09 includes a local three-second PCM recording and replay, independent echo and noise controls, and 8/16 kHz A-law comparisons. Open Microphone tests & effects during a call. The recording stays in memory.
- T10 checks bounded relative return to a sampled PTZ position. Native absolute commands are still unknown. T11 offers single and dual SurfaceView previews and reports codec failures and software fallback separately from hardware success.
- Local only runs cached recovery and cold boot from a saved selection and tickets. Keep cellular and upstream Wi-Fi off. T15 requires lower, recent camera uptime after power cycling. Earlier unverified T15 passes are scheduled for revalidation. Network snapshots accompany offline measurements. A failed soak remains flagged even when cached recovery succeeds.
- Prior successful or partial measurements remain in best_previous_evidence if superseded. The latest result determines readiness.

### Session controls in v0.1.3

- The test screen stays awake during the run and guided prompts. Pause or finish to return to normal screen timeout. Background work still uses a partial CPU wake lock. Manual locking remains available.
- **Skip test** leaves the current numbered test at a safe boundary and skips its remaining scheduled steps for both cameras. In-flight network calls and restoration can take a few seconds. **Skip step** skips the current prompt's measurement only. Skipped checks can be retried.
- **Add feedback** opens a note for the last guided measurement without holding up the run. Results lets you choose a measurement and edit feedback. The latest notes appear in summary.json under operator_feedback. Earlier edits remain in events.jsonl. Avoid private details.
- The phone plays short cues at start, when input is required, and on completion. Use **Settings → Preview action chime** to check media volume and the current output route before testing.
- **Settings → Two-way talk** defaults to Camera 1. Select Camera 2 or Both before starting or resuming. This scopes T09 tone and microphone checks only. The alarm has its own confirmation per camera. Existing historical events remain available.

### New measurements in v0.1.2

- **T07 resolutions.** Allow several minutes per camera. The sweep opens a fresh session for each subtype 6–10 and each alternative key at 0–5. It checkpoints stable samples individually. Compare the observed profile table with the saved baseline. A returned default profile alone does not prove the firmware recognizes a key. FPS and bitrate vary with lighting, movement and sample length.
- **T09 voice.** Open the call to hear the camera. Grant microphone permission on first use, then press and hold to speak. Release to listen. For a live two-way conversation, use headphones, turn off Hold to talk and unmute. End the call to rate it. The app stores counters and effect status, never microphone recordings. A successful earlier duplex tone remains credited separately.
- **T09 siren.** A separate confirmation starts a loud three-second sweep at maximum camera volume. Keep people and pets away. Skip when unsafe. The app checks the original volume and retains a recovery record until restoration is verified. If interrupted, reconnect and resume or verify the volume manually in Xiaomi Home.
- **T10 and T11.** The hardware decoder uses byte-buffer output and samples the Y plane. Check image counts, decoder attempts and motion results on the target phone.
- **T13.** The report contains per-camera frame deltas, last frame times, stalls, elapsed time and camera uptime comparisons. Stop acknowledgements are logged separately.

[Engineering observations and open questions](docs/FIELD_NOTES.md)

## Run on the phone

1. Install the APK from Releases. Compare its SHA-256 with the entry in `SHA256SUMS.txt`. Leave both cameras powered, paired and connected to the phone hotspot. Start with mobile internet available.
2. Grant notifications and Nearby devices in **Prepare the phone**. Check the system battery exemption and any PixelOS background restriction. The foreground service starts from the visible activity and runs as `connectedDevice` with a progress notification and partial wake lock. Only the optional T09 voice check requests microphone access.
3. Choose **Sign in with Xiaomi**. Enter the account credentials and complete verification on Xiaomi's page. The app exchanges the resulting cookies for a session. If the page or challenge cannot complete in WebView, use **Paste or import JSON**. Choose the two matching cameras. Identifiers appear with the last digits visible.
4. Keep the lenses unobstructed. T05 briefly changes the indicator light, T09 plays a low-amplitude 1 kHz tone from the camera, and T10 and T15 move the motors. Paired nudges may not return to the original angle. Use **Timing options** before starting a new session. The options are frozen for that run.
5. Tap **Start Tests & Benchmarks**. Follow the prompts to force-stop Xiaomi Home, assess speaker quality, change mobile data and power-cycle camera 1. Keep the hotspot on. T14 needs internet again for a fresh ticket after T13. Restore internet for T16. The app can detect phone network changes, but it cannot switch mobile data or force-stop Xiaomi Home.
6. **Pause** requests a safe stop. After a process kill, open the app, reselect the same cameras if necessary and tap **Resume failed or remaining tests**. Completed measurements remain in the report. An interrupted measurement repeats from its safe boundary. Live sockets cannot survive process death. Ticket timing restarts with a fresh online session for pending checkpoints. **Re-run one test** also repeats its completed steps. Repeat dependent tests when changing cameras, firmware or network conditions.
7. Review **Evidence**, expand telemetry and save or share the ZIP. Export before starting a new run. The UI shows the latest run only. No report is uploaded automatically.

The default dual decode is five minutes, warm offline soak is fifteen minutes, recycle wait is 65 seconds, and offline reconnect attempts are scheduled 10, 70, 300 and 1800 seconds after closing the online session. Early soak termination is recorded. A cooldown override can affect later results. A failed offline reconnect by itself does not establish ticket expiry.

### Private import format

Use a JSON object with a `session`, a `devices` array, or both. A single device, array or top-level session is also accepted. Use only credentials for your own cameras. The following values are illustrative.

```json
{
  "session": {
    "userId": "<account id>",
    "passToken": "<login cookie>",
    "serviceToken": "<xiaomiio session>",
    "ssecurity": "<base64 session secret>"
  },
  "devices": [
    {
      "did": "123456789",
      "token": "<32 hexadecimal characters>",
      "model": "chuangmi.camera.029b06",
      "mac": "<optional>",
      "localip": "<optional last address>"
    }
  ]
}
```

A user ID plus pass token can obtain service credentials. A user ID plus service token and ssecurity can be used directly. On HTTP 401/421, refresh the account or import a new session. Device-only imports enable local discovery and token-based controls. Cloud identity and new streaming tickets still need authorized online access. The app never substitutes an assumed property number for a missing model specification.

## What gets measured

| Tests | Evidence |
| --- | --- |
| T01–T02 | Host capabilities, SoftAP route, HEVC decoder limits, noise suppression and echo cancellation, session handoff |
| T03–T05 | i2 identity, MIoT property map, ticket shape, unicast vs broadcast discovery, miIO.info, property reads and LED toggle/readback/restore |
| T06–T09 | UDP/TCP peer and timing, HEVC subtype 0–5 SPS, profile, level, GOP, FPS, bitrate, TTFF, observed audio vs 0x10B, PCMA 8/16 kHz and 20 ms Opus speaker trials |
| T10–T12 | Paired MISS and miIO nudges, image-based timing and relative shift, simultaneous hardware decode, application packet counters, graceful vs abrupt reconnect and competing sessions |
| T13–T15 | Warm continuity, local cached-ticket attempts, offline boot, local controls and rediscovery |
| T16 | Device information and a bounded, serialized channel-1 RDT read experiment |

The motion estimator uses grayscale samples at 24-pixel spacing on confirmed 2K frames. Moving subjects, low contrast, missing decoder output or a large shift can invalidate it. Decode latency measures queue-to-output on the phone. Sequence gaps and reorder counters are application observations. The phone cannot independently measure camera-side radio loss, cloud reachability or watchdog causes.

T16 tests the fixed RDT allowlist described above. Exact calendar, seek and variable-speed schemas remain unresolved. No arbitrary RDT payloads are accepted.

## Data handling and reports

Session data, device tokens, private ticket material and pending LED restoration values are stored in Android Keystore-backed AES-GCM files. The LED probe records its restoration plan before sending a write. If restoration fails, reconnect the camera and resume. Verify the indicator manually if the phone or app data becomes unavailable.

Room stores redacted checkpoint rows. The app syncs the matching JSONL record to disk after each event. On reopening it removes an incomplete final line and replays missing committed rows. A failed probe cannot turn a missing measurement into a pass. The log stores packet metadata, limited headers and structured replies. It does not save video frames, microphone recordings or SD recording bodies.

`MiCamTestBench_Report_YYYYMMDD_HHMMSS.zip` contains five entries.

| File | Contents |
| --- | --- |
| `summary.json` | Evidence keyed by test and camera, status per requirement, `unresolved_gaps_and_limitations` and `main_project_readiness` |
| `GAPS_AND_LIMITATIONS.md` | The same unresolved and partially resolved requirements grouped by cause, with evidence, design impact and follow-up |
| `rdt_plugin_findings.txt` | Redacted, bounded text matches or the plugin diagnostic status. The archive is never executed. |
| `events.jsonl` | Timestamped event sequence, waits, transitions, replies, errors and stack information |
| `device_env.json` | Device and build identity, interface addresses, codec capabilities and app revision |

Every report includes five outstanding checks for the SD filesystem, exact RDT schema, client isolation, privileged SMBv1 hosting and physical board identification. **Review before sharing.** Hardware DIDs, peer IDs, local IPs, firmware, timestamps and diagnostics can identify a home network even after credential redaction. Never commit an import file, keystore or a raw camera capture.

## Development

| Module | Responsibility |
| --- | --- |
| `:core-protocol` | Local Go module, Android arm64 binding, Xiaomi i2 signing, X25519 tickets, miIO, CS2/MISS, RDT and in-memory media analytics |
| `:core-network` | Android library for SoftAP enumeration, network observation and live CIDR selection |
| `:app` | Kotlin UI, account and camera selection, service, probes, MediaCodec, encrypted state, Room journal, export and updates |

The native dialers bind a local IPv4 address and reject off-subnet destinations. Unconnected discovery sockets learn the response port. Cloud and update HTTPS use the default internet route. No process-wide network binding or ARP access is used. The embedded CS2 code is adapted from [go2rtc v1.9.14](https://github.com/AlexxIT/go2rtc/tree/v1.9.14/pkg/xiaomi/miss/cs2) under [its MIT license](core-protocol/cs2/LICENSE). Changes cover the speaker payload copy (#2679), 256-slot queues and command drain (#2057), directed broadcast (#2854), ephemeral port handling (#2393 and #2424), bounded parsing and sequence-aware ACKs. No remote Go `internal` package is imported.

Use Linux with Bash, Git, JDK 17.0.17+10, Go 1.25.5, Android command-line tools 11076708, Android SDK 36, Build Tools 35.0.0 and NDK 28.2.13676358. Set `ANDROID_HOME` and `JAVA_HOME`. Gradle 8.13 and its wrapper JAR are checksum-pinned. AGP 8.11.1, Kotlin/kapt 2.0.21, Room 2.7.2 and gomobile/gobind `v0.0.0-20250911085028-6912353760cf` are pinned in the project.

```bash
sdkmanager "platforms;android-36" "build-tools;35.0.0" "ndk;28.2.13676358"
(cd core-protocol && go mod download all && go test -race ./... && go vet ./...)
./gradlew :core-protocol:bindGo :app:testReleaseUnitTest :app:assembleDebug
```

The debug APK is in `app/build/outputs/apk/debug/`. Debug and release builds use different certificates. Use signed Actions artifacts for upgrade testing. A local `:app:assembleRelease` produces an unsigned APK for the isolated signing step.

## Signing and releases

Configure these four **Actions repository secrets**. Keep an offline backup of the original key. Do not regenerate it for subsequent versions.

| Secret | Value |
| --- | --- |
| `KEYSTORE_BASE64` | Base64 of the original binary release keystore, e.g. output of `base64 -w 0 release.jks` on Linux |
| `KEYSTORE_PASSWORD` | Keystore password |
| `KEY_ALIAS` | Release key entry alias |
| `KEY_PASSWORD` | Password for that private key |

[The workflow](.github/workflows/build-release.yml) fetches the triggering commit, verifies its ID, caches Go and Gradle dependencies, runs tests and assembles for `arm64-v8a`. Only the signing step receives key material. It decodes into the runner's private temporary directory and removes the key on exit. The workflow verifies the signature, ZIP alignment, ABI, package ID, version and checksum. Ordinary pushes to `main` upload `signed-arm64-<run number>`. The publishing job alone requests `contents: write`.

After a successful main build, publish the next unused semantic version from the reviewed commit.

```bash
git switch main
git pull --ff-only
git tag vX.Y.Z
git push origin vX.Y.Z
```

Version tags must match `vMAJOR.MINOR.PATCH`. The maintenance `Release v0.1.6` commit on main bootstraps that single tag in the publishing job. Future tags trigger the same signing and publishing checks. The job publishes `MiCamTestBench-v<version>.apk` and `SHA256SUMS.txt`, downloads both again and compares the published bytes with the signed artifact.

`GITHUB_RUN_NUMBER` supplies `BuildConfig.VERSION_CODE`. Keep this workflow's run history continuous. A rerun retains the same code. `GITHUB_REPOSITORY` and `GITHUB_SHA` supply the repository and revision at build time. The app queries the public latest release without a PAT, presents the notes and checks the version code, asset size, published digest when present, package name, version and installed signer before opening Android's installer. Allow installs from this app only when prompted during an update.
