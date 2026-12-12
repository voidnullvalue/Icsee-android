# Firmware and fallback matrix

| Profile | Evidence | Preferred path | Compatibility / limitation |
|---|---|---|---|
| IPC_NT98566_IPG-N2-WE2 S38, V5.00.R02.000639LE.10010 .140017.0000000 | Issue #21: live and Saved work, remote black; no new hardware test | Try documented native Claim/Start on owned socket | Manual compatibility playback; validate socket ownership, wrapper/timing and StartTime |
| NBD88X16S-KL-V3, V4.03.R11 | Contributor reports StartTime honored, EndTime ignored, missing terminators, hex-KB lengths | Native path unverified | Incremental DownloadStart with media-coverage stop; validate against actual firmware |
| Earlier repository July camera | Prior capture-backed download and remux behavior | Native path unverified | Length-framed progressive download applicability requires confirmation |
| V5.11.R02.000809V1.10010.346837.0000010 | USB ADB / Pixel 6 Android 16, 2026-12-11 | Native Claim/Start and incremental DownloadStart both rendered HEVC + G.711 | Partial-unit starts require bounded FC synchronization; bare time/empty-name no-files replies; latest partial file can fail coverage. See [device observations](ADB_REGRESSION.md). |
| Synthetic FC/FD/FA loopback | Automated deterministic scenarios | Explicit native/download protocol tests | No evidence of any physical firmware's compliance |
| Explicit native Ret 102/103/605/607 | Rejection response on operation socket | Cache download preference by camera + firmware | No repeated native probe in ordinary use; local app data reset clears preference |
| Native acknowledged but no rendered video | Startup watchdog | Actionable error | User can explicitly try compatibility playback; no automatic reconnect/login loop |
| StartTime ignored or no useful timed framing | Timestamp/layout validation fails | Stop visibly | No automatic complete-file retrieval; efficient seek/export cannot be claimed |
| Unsupported audio or encoding failure | Explicit pipeline indication | Validated video remains available with degradation | Supported late G.711 uses fixed PCM playback and independent AAC export tracks |

Native Start/Stop, playback media 1422, EOF 1423, Claim 1424/1425 and download
media 1426 are documented in OpenIPC/python-dvr's bundled interface protocol.
The bundled configuration format lists Pause, Locate, Fast, Slow and Download
Continue, but listing an action does not establish its parameters or behavior on
supported firmware. They are not sent speculatively. ByTime's channel/time
semantics and shared-control playback demultiplexing need separate evidence.
