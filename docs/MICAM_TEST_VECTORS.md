# Offline test vectors for MiCam

These synthetic examples are for in-memory unit tests. They contain no captured footage, device credentials or network requests. Keep the transport disconnected. Follow the [architecture](Xiaomi%20MJSXJ18CM%20Local%20Camera%20Architecture.md) for empirical results and the [handoff](MICAM_HANDOFF.md) for device acceptance checks.

## Recording index and response assembly

Feed the following **already decrypted** chunks to a fake RDT 6 response reader. Whitespace separates hexadecimal bytes. Each line is one chunk. The split deliberately crosses both the response header and an index record.

```text
06 00 00 00 10 00
00 00 00 00 00 00 00 f1 53
65 00 00 00 00 3c f1 53 65 00 00 00 00
```

Expect a 12-byte little-endian header with command 6, body length 16 and status 0. The two records begin at UTC seconds 1700000000 and 1700000060. The second word of each record is opaque. With the fake clock at 1700000600, both starts meet the bench's five-minute age and one-minute separation rules. Those selection rules apply to historical comparison only. They must not hide recent gallery entries.

| Mutation or condition | Expected result |
| --- | --- |
| Split at every possible single byte boundary | Same two records, no premature success |
| End one byte early or append one byte | Reject truncated or oversized body |
| Change body length to 15 and remove the last byte | Reject incomplete eight-byte record |
| Change response command to 5 while expecting 6 | Reject the mismatched reply before interpreting the body |
| Set all four length bytes to FF | Reject before allocating the announced size |
| Reverse record order, duplicate one start | Preserve chronological browsing and deduplicate selection candidates |
| Replace the opaque words with arbitrary bytes | Start times remain unchanged |
| Only one eligible start remains | No historical pair. Preserve the available gallery item. |
| Ask the production facade for any operation outside 1, 5 and 6 | Reject locally with zero transport writes, including the old diagnostic command 11 |

## Media boundaries

- **Empty thumbnail.** A decrypted response of `05 00 00 00 00 00 00 00 00 00 00 00` has zero status and zero image bytes. Classify the image as unavailable. Show a placeholder, refresh the index and use a matching cached clip if present.
- **False JPEG.** `ff d8 ff d9` passes an outer-marker check alone. Require successful decoding and check the dimensions independently. Flag a changed size separately from corruption.
- **False MP4 success.** Simulate a file-type box followed by a short read. Never mark an item complete based on its header. Compare received length and disk readback, inspect the tracks and test seek before reporting playable media.
- **Same scene.** Identical luma grids imply zero mean absolute error. A uniform change from 80 to 110 yields 30. Both are similarity signals only. A static room can produce identical frames and a lighting change can produce a large error without any timestamp defect.
- **HEVC restart.** Supply a dependent frame before parameter sets, then VPS, SPS, PPS and an IDR. Start decode only with usable configuration and a keyframe. Simulate a resolution switch and reject frames from the previous decoder generation.

## Audio boundary and encoder parity

The [Go bridge](../core-protocol/bridge/session.go) prepends the incoming codec number. A synthetic prefix `08 04 00 00` decodes as 1032. Strip exactly four bytes before Opus decode. Reject a truncated prefix or empty payload. The separate format response `67 37 31 31 61 00` is a NUL-terminated label, never an audio packet.

Use these signed PCM16 samples as individual parity cases for the [bench A-law mapping](../app/src/main/java/dev/micam/bench/Media.kt). The middle row shows little-endian input bytes. The final row is one encoded byte per sample.

```text
PCM16   -32768 -1024  -256   -17    -1     0      16     255    256    1024   32767
bytes   00 80  00 fc  00 ff  ef ff  ff ff  00 00  10 00  ff 00  00 01  00 04  ff 7f
A-law   2a     7a     5a     54     55     d5     d4     da     c5     e5     aa
```

At 8 kHz mono, combine short reads of 63 and 97 samples into one 160-sample frame. All-zero input produces 160 copies of D5. A fake clock with no stalls should schedule 50 frames in the half-open interval from 0 to 1,000 ms, starting at 0 and ending at 980 ms. Simulate a delayed wake-up and check that old frames are discarded rather than sent in a burst. Releasing talk cancels pending audio. Byte parity does not certify acoustic quality.

## Timing and isolation assertions

| Scenario | Expected result |
| --- | --- |
| Five elapsed samples of 371, 340, 326, 293 and 261 ms | Median 326 ms and nearest-rank P95 371 ms. These are illustrative values from the later benchmark. |
| Cached reopen starts at 0 ms, authentication completes at 120 ms, first video arrives at 420 ms and first presentation occurs at 760 ms | Report recovery as 760 ms and authentication completion separately |
| New camera slot uses the same recording time as another camera | No cache collision or cross-camera preview |
| Old session returns a frame after replacement | Drop it. Do not advance the replacement session's first-frame timer. |
| Ticket is cached but discovery times out | Report discovery failure. Keep ticket validity unknown. |
| Application stops during a retry delay | Advancing the fake clock must produce no further opens, speaker writes or motor actions |
