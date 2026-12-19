# Protocol inventory and safe investigation

This describes the current bench implementation for the two 029b06 cameras. A working response demonstrates the observed operation on the tested firmware only. Review the latest device report for actual results.

## Protocol layers

| Layer | Use in this bench |
| --- | --- |
| miIO over local UDP 54321 | Discovery and encrypted local requests. Methods include `miIO.info`, `get_properties`, `set_properties`, `set_motor` and model-derived `action` probes where available. Writes can change device state. |
| CS2 over UDP or TCP | Local peer transport for MISS control, video, audio and RDT. Discovery also uses UDP 32108. TCP and UDP are transport choices. |
| MISS over CS2 | Eight outbound command IDs are used for auth (0x100), video start (0x102) and stop (0x103), speaker start (0x106) and stop (0x108), audio format query (0x10B), device info (0x110) and PTZ (0x112). Responses have their own IDs, such as 0x10C for audio. |
| RDT over CS2 | Four allowlisted commands, 1 for MP4, 5 for JPEG, 6 for index and 11 for a fixed event-status query. Requests are serialized. Interpretations and safety remain firmware-specific. |
| Xiaomi i2 over HTTPS | Account identity, tickets and optional official plugin lookup. The model specification is fetched separately over HTTPS. |

There are four local protocol layers and one cloud service family. CS2 can run over two transports. MIoT describes service/property/action identifiers used by miIO. HEVC, Opus and PCMA are media codecs. They do not add independent network protocols.

## Xiaomi Home settings

The [029b06 MIoT specification](https://home.miot-spec.com/en/spec/chuangmi.camera.029b06) lists these candidate properties. The live model specification and camera readback take precedence.

| Setting | Published property | Bench coverage |
| --- | --- | --- |
| Status light | Indicator light, SIID 3 PIID 1 | T05 reads, toggles and restores the original value. |
| Timestamp | Camera control `time-watermark`, SIID 2 PIID 9 | Available in the model map when published. T05 does not currently write or verify it. |
| Wide dynamic range | `wdr-mode`, SIID 2 PIID 5 | T05 reads where exposed. No write test. |
| Rotate image | `image-rollover`, SIID 2 PIID 2 | T05 reads where exposed. No write test. |
| Night vision | `night-shot`, SIID 2 PIID 3 | T05 reads where exposed. Published values are 0 on, 1 off and 2 auto. No write test. |
| Lens distortion correction | No verified writable setting in the published model map | Unmapped. Read-only distortion-related OSD coordinates do not establish a correction toggle. |

The storage service exposes status and capacity properties in the published specification. The bench uses RDT 1, 5 and 6 for recordings and thumbnails, plus the fixed 11 query. Storage format and eject actions are never invoked by the RDT suite. Do not assume the official UI uses these exact paths for every toggle.

## Investigating unknown RDT commands

An empty payload, successful reply or timeout cannot establish that an unknown command is harmless. Some operations may depend on session state or arguments. The bench deliberately blocks IDs 2–4 and 7–10 and provides no custom-command field. IDs beyond 11 are also blocked.

Start with matching official plugin call sites or firmware documentation, then correlate normal read-only actions in the official app with observed traffic on a device you own. Record firmware and request structure. Any active investigation of an unverified command requires a disposable, backed-up SD card and preferably a spare camera. Isolation and backups reduce consequences but cannot guarantee safety. Leave unknown commands disabled until their semantics and effects are independently established.
