# MiCam implementation handoff

Use the [hardware decision record](Xiaomi%20MJSXJ18CM%20Local%20Camera%20Architecture.md) for measured behavior. The source references below describe [MiCamTestBench v0.1.6](https://github.com/shbhmprdhi/MiCamTestBench/tree/v0.1.6). The lifecycle, failure policy and acceptance checks are design proposals for the new app. Keep this repository available as a diagnostic reference.

## First working build

Implement one vertical slice first. From a paired account, select one camera, start a local TCP stream, display a decoded picture, turn off upstream internet while keeping the hotspot active, then recover a lost stream using the cached ticket. Record the first displayed frame after recovery. Repeat with both cameras before adding controls or the gallery.

1. Start a separate MiCam project with its own package, storage and release identity. Reuse reviewed protocol code and its license notices. Keep bench imports, private reports, app storage, signing files and CI publishing rules out of the new repository.
2. Run the [synthetic cases](MICAM_TEST_VECTORS.md) against the port before connecting hardware. Provide a fake clock, network observer, session, decoder and in-memory clip source so recovery tests are deterministic.
3. Build the live view with separate video and audio subscriptions. Default to silent viewing. One camera owns one active stream, even if both a grid tile and a full-screen view subscribe.
4. Add a second camera with independent recovery. Surface last-frame age and connection state per camera. Never leave a frozen frame labeled live.

## What to reuse and what to change

| Source | Contract to preserve | Production change |
| --- | --- | --- |
| [cloud.go](../core-protocol/bridge/cloud.go) and [Cameras.kt](../app/src/main/java/dev/micam/bench/Cameras.kt) | Exchange, device list and fresh ticket are distinct operations. Opening from cache does not renew a ticket. | Keep account and camera scope explicit. Collapse concurrent renewals per camera. Return typed results rather than exposing raw cloud replies to UI. |
| [Hotspot.kt](../core-network/src/main/java/dev/micam/network/Hotspot.kt) and [lan.go](../core-protocol/bridge/lan.go) | Local route and validated upstream are independent. Discovery may return a different peer port. | Revalidate the selected camera after a route change. Discard old peers on subnet change. Never use an IP address as durable identity. |
| [conn.go](../core-protocol/cs2/conn.go) and [license](../core-protocol/cs2/LICENSE) | Bounded channel queues, ordered delivery and acknowledgement handling. | Keep draining even when a consumer pauses. Separate queue drops from packet loss. |
| [session.go](../core-protocol/bridge/session.go) | Open authenticates. Start with decode enabled creates a 12-item video queue. Android performs decode. Video returns decrypted HEVC payloads. | Give each stream a single reader and fan out decoded output. Start again only through the session owner because Start resets the queue and metrics. |
| [Media.kt](../app/src/main/java/dev/micam/bench/Media.kt) | Codec configuration requires parameter sets and a keyframe. Headless image output and visible rendering measure different things. | Tie surfaces to view lifecycle. Keep decoder fallback independent of network reconnect. |
| [Voice.kt](../app/src/main/java/dev/micam/bench/Voice.kt) and [Extended.kt](../app/src/main/java/dev/micam/bench/Extended.kt) | Listen enables a 10-item queue. Each audio packet starts with a four-byte little-endian codec number. SendAudio takes encoded payload only. | Strip the incoming prefix before decoding. Use a single paced outgoing path. Never resume a microphone, siren or motor action automatically after reconnect. |
| [clip.go](../core-protocol/bridge/clip.go) and [RdtReview.kt](../app/src/main/java/dev/micam/bench/RdtReview.kt) | Stream bounded chunks to a sink. The bench chooses two samples for review. | Implement paged browsing over the index. Expose only list, thumbnail and recording operations. Do not expose the generic command bridge or diagnostic status probe to clients. |

Both media readers can return no data after a 120 ms poll. A single empty poll is insufficient evidence of disconnection. The current bridge queues payloads without their original timestamps or sequence numbers. If the new player needs A/V synchronization, preserve that metadata before enqueueing and validate time units and wraparound on hardware. Arrival time alone cannot establish capture time.

## Per-camera recovery contract

Use one owner for each camera. Increment a generation number whenever a new connection replaces the current one. Bind callbacks and timers to that number. Ignore stale callbacks and close any late session they return. An explicit stop cancels retries, pending opens and subscriptions.

| Signal | Next action | Evidence of success |
| --- | --- | --- |
| No hotspot route | Wait for a usable interface. Avoid repeated cloud calls. | A scoped LAN route is available. |
| Discovery timeout | Check the route, then retry the verified peer or directed broadcast with bounded backoff. | The intended peer replies. Do not classify this as ticket expiry. |
| Explicit authentication rejection | With upstream, renew once and retry. Offline, retain the failure reason and offer reconnection when online. | Session authentication succeeds. |
| Missing start ACK | Check for actual incoming media before retrying. Allow only bounded, idempotent startup recovery. | A new decodable frame arrives. |
| Frames arriving but no render | Verify surface, codec state and fresh parameter sets. Release failed codec instances before selecting fallback. | A new frame reaches the active surface. |
| TCP reset or sustained frame silence | Cancel the old reader. Reopen locally with cached credentials, then rediscover or try UDP if needed. | A new-generation frame is displayed. |
| Stop, sign-out or permission loss | Stop capture and speaker output, cancel queued actions and release affected resources. Purge account-scoped data on sign-out. | No late callback can reopen a stopped stream. |

Use capped exponential backoff with jitter and a visible manual retry after the budget is exhausted. Reset the budget on stable playback. Determine the stall threshold from frame cadence, observed gaps and socket errors. The four-minute observation is a test scenario, never a periodic disconnect timer.

## Data ownership and diagnostics

- Scope tickets to account, camera and key pair. A fresh sign-in must never pick up another account's cache. Keep credentials and raw cloud responses out of UI state, logs, crash reports and companion clients.
- Index clips by account, camera and original start in UTC seconds. Treat card replacement, reused timestamps and changed index entries as invalidation events. Convert to local dates only for display. Never substitute a neighboring image under the requested timestamp.
- Write to private temporary files, verify the complete transfer and container, then publish an explicitly requested export. Cancellation, low storage or a changed recording must leave no completed-looking partial file. A transfer digest checks consistency only.
- Use monotonic time for elapsed durations. Record build, firmware, anonymous camera slot, generation, transport, decoder, failure stage, retry count and time to first displayed frame. Keep discovery, authentication, first media, first decoded output and first presentation separate. Measure recovery from detected loss to new presentation.
- Report sample count, median, P95, failures and cache state together. Separate cold and warm cache trials. A five-trial nearest-rank P95 is the maximum. A native heap delta alone cannot establish a leak.

## Acceptance checklist for the new repository

These are proposed release checks. Record pass, fail or unverified with build and firmware for each. A missing device or manually skipped step stays unverified.

| Milestone | Exercise | Required observation |
| --- | --- | --- |
| 0.1 · monitor | Open both views for five minutes, switch grid and full screen, rotate, background and restore. Force the hardware decoder to fail in a test double. | Each feed renders, fallback is identified correctly, and one feed can restart without replacing the other. Count render drops independently of transport gaps. |
| 0.1 · offline | Disable upstream with both streams active for 15 minutes. Exercise at least two resets in the simulator if hardware stays connected. | Cached recovery reaches visible video without cloud renewal. Record outages, retries and uptime deltas. Do not infer offline boot support. |
| 0.1 · lifecycle | Change subnet during open. Stop during backoff. Deliver an old callback after a new connection succeeds. | No duplicate session, wrong-camera frame, stale live indicator or retry after stop. |
| 0.2 · controls | Test voice separately from tones with headphones, push-to-talk and duplex. Interrupt a temporary volume change. Lose an ACK after a motor step. | Verify both listening directions, stop behavior and restoration. Never replay an uncertain movement. Confirm before any loud test. |
| 0.3 · storage | Exercise empty and stale entries, canceled transfers, interrupted exports and two cameras sharing a timestamp. | No wrong-camera cache hit, no partial export and no extra recording request for a local fallback. |
| 0.4 · hub | Test isolated hotspot clients, denied pairing, revoked access and unsupported browser codecs. | Denied clients receive no media. Revocation ends active access. The phone remains usable without a hub. |

Before advertising fully offline startup, separately prove a real power cycle with an uptime reset and a successful first displayed frame while upstream remains absent. Test 30-minute ticket reuse independently. Keep these claims out of release notes until demonstrated.
