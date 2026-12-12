# Recording security and resource review

Review scope: recording code and its integration, with historical live/config
behavior retained. No hardware penetration test or cloud security scan was run.

- Media message IDs are explicit; arbitrary Annex-B-looking control/live traffic
  is not accepted. Claim and Start responses are confined to the operation's
  owned socket and authenticated session. Closure invalidates obsolete traffic.
- Playback/export reuse registry authentication, crypto and monotonic sequence;
  there are no extra credential logins per seek and no background retry service.
- Network playback frames are capped at 256 KiB; two-frame transport/bridge
  queues and two-MiB XM picture limits provide backpressure. UI diagnostics are
  atomic snapshots polled on Main, not an unbounded job queue per media packet.
- Codec configuration uses Media3's established SPS parser. Parameter sets are
  capped at 64 KiB; actual coded/displayed dimensions are limited to 16 megapixels
  and 8192 pixels per axis. Wrapper dimensions cannot override the SPS. Required
  parameter sets, key pictures, complete slices and HEVC RASL handling precede
  decoder submission. Malformed/oversized configurations fail visibly.
- Catalog responses are bounded before JSON decoding; query page count, metadata
  size and metadata-cache size are bounded. Duplicate/nonadvancing/saturated
  cursors remain explicitly partial. FileLength uses checked Long arithmetic.
- Camera-local timestamps use strict calendar parsing; only documented 24:00:00
  endpoints normalize to the next midnight. No phone-zone conversion or clock
  write occurs. Byte position never establishes elapsed time or completeness.
- Export success requires media coverage, valid finalized MP4 tracks, meaningful
  samples/timestamps and an actually decoded first video frame. Decoder attempts
  and input sizes are bounded. No empty MP4 or estimated-byte threshold passes.
- Audio tracks are written incrementally and merged by explicit MIME/track
  identity and original timestamps. Audio failure preserves independently valid
  video with an explicit degradation. Unvalidated concatenation is removed.
- Publication checks cancellation during bounded copies. MediaStore pending rows
  are deleted on failure/cancellation; legacy output is renamed atomically and
  does not overwrite an existing saved file. Temporary audio/interleave files
  are cleaned on failure. Old abandoned exports are cleaned only in a dedicated
  private directory, never by clearing a shared cache directory.
- Cache filenames are hashes of camera/channel/source/interval identity, never
  camera-supplied paths. Protected file leases are reference counted. Unknown
  legacy channel identities are not attached to current NVR channels. Cache
  eviction cannot address MediaStore or user-saved media.
- Diagnostics contain timing, counters, formats and capability status, not
  credentials, authentication keys or footage. No telemetry/cloud upload exists.
  CI fixtures/outputs are generated test patterns on an isolated emulator; the
  workflow never receives camera credentials or contacts maintainer hardware.
- No runtime third-party dependency was introduced. Existing AndroidX Media3 is
  reused. AndroidX Test dependencies are Apache-2.0 test-only. FFmpeg runs only on
  the CI host to generate/check synthetic media and is not packaged in the app.

Residual limits: platform MediaCodec setup/teardown and its native allocations
are outside the application's bounded queues. Physical decoder, firmware socket
ownership, timing/cadence, low-storage and cancellation behavior still require
maintainer regression testing. Unsupported/encrypted recording layouts fail;
security controls and credential handling are not weakened to accept them.
