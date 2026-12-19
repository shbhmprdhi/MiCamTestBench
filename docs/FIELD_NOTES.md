# MJSXJ18CM field observations

The first two-unit run covered chuangmi.camera.029b06, firmware 5.1.6_0500 and MISS 3.2.7.0. These observations apply to that installation. No account identifiers or camera addresses are required to reproduce the checks.

| Area | Evidence from v0.1.0 | Remaining decision |
| --- | --- | --- |
| LAN | Unicast worked on the Android wlan1 hotspot. TCP connected faster in this run. | Preserve both transports and the broadcast fallback. |
| Video | Subtypes 3, 4 and 5 produced 2304 × 1296 HEVC with a 60-frame GOP. | Measure dual hardware output after CSD configuration and codec fallback. |
| Audio | Earlier T08 events on both units show codec 1032, 40 ms Opus and five binary bytes in 0x10C. A subsequent HTTPS failure superseded those rows. PCMA8 tones were audible. | Confirm the binary format and actual microphone and listening paths. The model's 16 kHz mono declaration is a hint. |
| PTZ | MISS 0x112 relative moves returned ret=0 and changing angle/elevation. Camera 1 reported (48,63), (50,63), (47,65), (47,73). | Feedback alone establishes neither absolute coordinate commands nor physical units, bounds or preset repeatability. Test paired miIO moves with and without CS2. |
| Local control | Reversible property writes succeeded. UDP motor calls timed out with streaming active. | Compare object, array and explicitly described MIoT actions. Timeouts cannot distinguish an ignored command from lost replies. |
| Offline | Neither reconnect path demonstrated a mandatory one-minute lock. The vendor expiry field suggests a 15-day window. | Do not equate cloud expiry with offline acceptance. Repeat T13–T15 including a cold boot. |
| Storage | Command 6 returned 56,000 and 78,472 bytes. Both lengths divide by eight. | Check the preview before assuming 7,000 and 9,809 records. IDs 1 and 11 are read hypotheses from another model. IDs 2–5 and 7–10 have no confirmed safe payload here. |

Plugin inspection runs on the phone using the owner's i2 session. A positive text match is a lead for review. Confirm command IDs, parameter meanings, timestamps, seek and playback behavior separately before implementing a production client.
