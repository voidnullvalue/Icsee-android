# Recording overhaul audit

Starting commit: `9f68fc0b7b1b845ff6a3088f7221f0e82c3b3a20` (latest main when cloned).
There are **no changes since the reviewed baseline** in any requested component.
PR #22 and the maintainer fixes in #23 are ancestors; their history is retained.

Issue #21 and all four comments read before implementation. PR #22 discussion
also reviewed. Saved clips work according to the reporter; remote playback is
black after downloading, and a purported 16-second event transfers over 100 MB.
The reporter's hourly storage configuration does not establish event boundaries.

## Baseline component inventory

- `video/RecordedClipExporter.kt`: 485 lines; unchanged since baseline.
- `video/StreamingClipRemuxer.kt`: 300 lines; unchanged since baseline.
- `video/RecordingWindow.kt`: 22 lines; unchanged since baseline.
- `video/XmClipParser.kt`: 481 lines; unchanged since baseline.
- `video/XmClipAudio.kt`: 255 lines; unchanged since baseline.
- `video/RobustClipPlayer.kt`: 97 lines; unchanged since baseline.
- `video/RecordedVideoStore.kt`: 66 lines; unchanged since baseline.
- `video/MediaStreamReassembler.kt`: 55 lines; unchanged since baseline.
- `video/HardwareVideoDecoder.kt`: 77 lines; unchanged since baseline.
- `video/VideoStreamController.kt`: 120 lines; unchanged since baseline.
- `video/RtspStreamManager.kt`: 515 lines; unchanged since baseline.
- `ui/devicemanagement/DeviceManagementViewModel.kt`: 1532 lines; unchanged since baseline.
- `ui/devicemanagement/PlaybackBrowserScreen.kt`: 585 lines; unchanged since baseline.
- `ui/devicemanagement/RecordingDayTimeline.kt`: 320 lines; unchanged since baseline.
- `ui/live/LiveControlScreen.kt`: 1751 lines; unchanged since baseline.
- `storage/RecordingDownloadIndex.kt`: 78 lines; unchanged since baseline.
- `storage/LocalMediaLibrary.kt`: 143 lines; unchanged since baseline.
- `dvrip/DvripTransport.kt`: 191 lines; unchanged since baseline.
- `session/DvripCommandChannel.kt`: 45 lines; unchanged since baseline.
- `session/CameraSessionManager.kt`: 210 lines; unchanged since baseline.
- `session/CameraSessionRegistry.kt`: 113 lines; unchanged since baseline.
- `ui/MainActivity.kt`: 240 lines; unchanged since baseline.

`PROTOCOL_NOTES.md`, `PROTOCOL_STATUS.md` and existing video, transport and
session tests are also unchanged since the baseline.

## Findings

- Playback calls full export; range playback downloads and blindly concatenates.
- Export requests the entire file and estimates time from byte offset. Its
  fail-closed terminator policy is safe but incompatible with reported firmware.
- Long or unknown-sized recordings use a raw temporary file and discard audio.
- Catalog queries every StorageInfo day before displaying results; HEVC is only
  queried when the H.264 query is empty. Pagination assumes response ordering.
- Timeline selects files and filename trigger markers stand in for event indexes.
- DeviceManagementViewModel owns discovery, playback, exports and thumbnails.
- Thumbnail paths and saved index identities omit NVR channel and source filename.
- Annex-B streaming muxing counts slices as pictures and guesses codec per NAL.
- Control media accepts Annex-B-looking payloads from arbitrary message IDs.
- Stop cleanup has no bound; delayed shared-connection media has no operation ID.

## Protocol evidence ledger

| Evidence | Status | Consequence |
|---|---|---|
| Repository PROTOCOL_STATUS, July 9 capture findings: Claim 1424, DownloadStart 1420, media 1426, DownloadStop 1420 | Previously observed on repository hardware | Preserve this compatibility transport |
| Issue #21 contributor, NBD88X16S-KL-V3 V4.03.R11: StartTime honored, EndTime ignored, missing terminators | Contributor reported, not independently reproduced | Never rely only on EndTime or idle completion |
| Same comment: hex-KB FileLength | Contributor reported | Parse with checked Long arithmetic |
| Byte-proportional timing | Approximation | Cannot certify wall-clock coverage |
| OpenIPC/python-dvr `dvrip.py`, commit ab1791098ae7ec0a6663e78c7440bf885fac528e, download_file | Open-source implementation | Claim; Start/Stop or DownloadStart/DownloadStop, ByName |
| Same implementation, reassemble_bin_payload | Documented implementation, recording applicability requires hardware validation | FC 16-byte header: codec, fps, width/height in eights, packed local date, LE payload length; FD 8-byte header with LE length; FA audio length |
| Native Pause, Resume, Seek, speed actions | Not established by the inspected implementation | Do not send guessed action strings; restart at selected time for seeking |
| Separate playback socket reusing authenticated session | Live-monitor connection separation observed; playback application unverified | Must retain explicit hardware-validation limitation |
| Actual event subinterval query | Not established | Do not manufacture events from segment filename |

Sources: https://github.com/OpenIPC/python-dvr/blob/ab1791098ae7ec0a6663e78c7440bf885fac528e/dvrip.py
and https://github.com/voidnullvalue/Icsee-android/issues/21 .
No physical camera, Android device or home-network probe has been performed.
