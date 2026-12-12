# Recording subsystem

Recordings are camera-local intervals. `RecordingSegment` describes a physical
file; `RecordingEvent` requires independently confirmed interval metadata. A
filename trigger tag is not an event. Camera-local LocalDateTime values never
pass through the phone timezone, and no recording operation sets a camera clock.

## Ownership and paths

- `RecordingRepository`: serialized selected-day queries for both catalog labels,
  inclusive timestamp pagination, deduplication, 14-entry metadata LRU. Selected
  results are emitted before the previous-day cross-midnight query completes.
  A saturated timestamp, rejected query or exhausted page limit remains partial.
- `RecordingViewModel`: screen focus, registry acquire/release, catalog and export
  state. General camera configuration remains in DeviceManagementViewModel.
- `RecordingPlaybackController`: coalesced time seeks, immutable generations,
  Media3 ownership, rendered-first-frame readiness, watchdog and user retries.
  A short focus handoff reuses the owner between the live tab and full browser;
  channel changes still invalidate immediately and create a fresh video surface.
- `DvripPlaybackSession`: one owned socket per operation, reusing authenticated
  session crypto and sequence. No secondary login. Only 1422 native or 1426
  download media is accepted. Closing the socket invalidates delayed data.
- `XmMediaDemuxer`: incremental FC/FD/FA/F9 length framing across arbitrary reads;
  nested Annex-B picture payloads; audio lengths protect embedded start codes.
- `RecordingVideoAssembler`: explicit codec from FC, required parameter sets,
  whole-picture samples with all slices, random-access gating and RASL dropping.
- `RecordingTimeMapper`: device whole-second anchors plus header frame cadence;
  this is explicitly labelled, not represented as frame-exact timing. It rejects
  substantial backwards timestamps; no byte-proportional wall-clock mapping.
- `RecordingExportManager`: a separate explicit request, keyframe preroll,
  coverage gating, incremental AAC and MP4 muxing, output validation. Incompatible
  or unvalidated segment configurations are never concatenated; outputs remain
  separate files. Failures remove temporary outputs. Publication uses pending
  MediaStore entries or a legacy temporary file followed by rename.
- `RecordingCache`: independent media/thumbnail budgets and reference-counted
  protection. Ordinary playback has no disk cache or persistent MP4 dependency.
  Saved index records with unknown legacy channel remain ambiguous and are not
  matched to a current channel. Saved media is outside cache eviction.
- `RecordingBrowser`: shared live tab/full browser, embedded video, arbitrary
  timestamp navigation, camera-local date and channel selection, 24h-to-30s zoom,
  scrubbing, jumps, volume, speed, retry and explicit interval export.

Pipeline: owned DVRIP socket → XM demuxer → whole codec pictures / G.711 →
Media3 extractor/sample queues → Android decoders. Playback does not publish a
file. Export uses the same framing/timing core with MediaMuxer and streaming AAC.
An unfinished MP4 is never passed to a player.

## Resource and scheduling policy

Network payloads on playback sockets are capped at 256 KiB; transport and bridge
queues each hold two frames/chunks. XM units are capped at 2 MiB, with bounded
fragment carry. Media3 targets 12 MiB and at most 2.5 s buffered media. The export
muxer writes video and AAC to independent temporary tracks, then interleaves them
with a 2 MiB sample buffer. This supports late audio without buffering a whole
track and preserves its original recording-relative offset. These are code
budgets, not measured whole-process/decoder memory figures. Large malformed units
fail visibly. A responsive first rendered frame is required within 10 s; command
and data deadlines default to 5 s and 8 s, cleanup courtesy to 300 ms. Socket close
on invalidation/cancellation does not wait for a remote response.

Pause closes the media operation and retains the logical position; resume starts
at that position. Native pause/locate/speed parameter semantics are not assumed.
Speed is local Media3 forward playback; no native reverse playback is advertised.
Adjacent segments transition only when their boundaries touch. Gaps remain gaps.
A forward device-time discontinuity within a physical file ends the buffered
period and exposes NoFootage with a jump to the next actual timestamp.
Interactive playback and exports do not run competing claims in this UI: export
pauses playback; seeking cancels the current export. No remote thumbnails are
prefetched, so thumbnail work cannot steal media or delay the catalog/player.

## Known limits requiring further work or device validation

- Playback on a separate authenticated socket is documented/prototyped, but has
  not been verified on the reported camera/NVR. There is no unsafe shared-socket
  fallback and no automatic whole-file download. Unsupported layouts fail.
- Raw unwrapped Annex-B recordings are not accepted by the new timed pipeline.
  A verified wrapper/timestamp layout is required; no fabricated exact position.
- No verified event interval index has been found. Filters/events are exposed only
  when confirmed metadata exists; the current catalog provides availability only.
- Playback reserves a PCM track and inserts bounded silence only where source
  audio is absent; supported G.711 can begin later. Exports discover AAC at any
  time using an independent track and preserve the offset during final merging.
  Audio encoding/finalization failures retain validated video with an explicit
  video-only degradation. Unsupported source formats are disclosed.
- Native ByTime, Locate, Pause/resume and Fast/Slow parameter semantics remain
  unverified. ByName + StartTime is used with an explicit channel and file identity.
- Codec changes within an export require separate intervals. Export across gaps
  does not synthesize captured video; per-segment files disclose actual coverage.
- Whole-file firmware without usable timed framing/seeking is disclosed by errors;
  a potentially huge legacy full-file retrieval is not automatically offered.
- Device timestamp quantization, stale firmware catalogs, B-picture timing, DST
  ambiguity and firmware-specific keyframe preroll require hardware assessment.
- Rotation reuses the activity ViewModel and player; background release retains the selected position and restores it on foreground
  entry through the existing registry. No background reconnect loop.
- Synthetic tests establish protocol/client behavior only. They cannot establish
  physical camera performance, external-player compatibility or phone codec health.
