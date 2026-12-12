# Maintainer-operated hardware regression

Do not configure camera credentials in GitHub Actions. Use an isolated local
Android device and a maintainer-reviewed APK. No hardware test was run by this
implementation session. Keep sanitized measurements locally; do not upload video,
addresses, credentials, session keys or authentication captures automatically.

Record APK commit, phone/build, Android version, device model, firmware, channel,
codec/resolution, audio format, recording mode, segment length, LAN conditions.
Include Motorola Razr 60 Ultra / Android 16, an older supported Android version,
IPC_NT98566_IPG-N2-WE2 S38 / V5.00.R02.000639LE.10010 .140017.0000000, and
NBD88X16S-KL-V3 / V4.03.R11 where available. These are required test targets,
not claims of verified compatibility.

For each camera/channel/codec (single-channel and multi-channel, AVC and HEVC):

- [ ] Enter recordings: selected/latest relevant day appears without full-history
  scanning; navigate old dates and midnight boundaries. Confirm partial errors
  are visible, including a day containing over 64 entries.
- [ ] Observe first rendered frame, not just an acknowledgement. Record initial
  playback latency and bytes received. Target ≤3 s on a responsive LAN device.
- [ ] Hour segment: seek near beginning, middle, end, and several arbitrary
  seconds. Record requested versus visible camera-overlay timestamp, keyframe
  deviation, bytes and seek latency. Target 2–3 s with supported time addressing.
- [ ] Confirm actual StartTime behavior separately for native and compatibility
  playback. An ignored StartTime must stop with a useful limitation, not retrieve
  preceding hours or show a precise but incorrect timestamp.
- [ ] Scrub rapidly 20 times, switch NVR channels, switch cameras, navigate away:
  obsolete media never appears and old sockets close. Target cancellation ~1 s.
  Watch device login counters: no new authentication per seek.
- [ ] Confirm the 24-hour strip, seconds zoom, pinch anchor, tap/drag seek, playhead,
  jump time and latest jump. Seek into gaps and use Next available footage.
- [ ] Compare scheduled versus triggered recording catalogs with official iCSee.
  If precise event metadata is absent, verify that no 16-second event is invented
  from an hourly filename. Provide sanitized protocol evidence for future indexing.
- [ ] Test adjacent segments and a codec/resolution change. Decoder reinitializes
  and preserves logical time. Gaps are not stretched into continuous footage.
- [ ] Pause for 10 minutes, resume, change local speed and mute/volume. Confirm
  bounded memory and no accumulated audio lag.
- [ ] Run an hour of playback; record process memory, decoder memory if available,
  received bytes and reconnect/cancel counts. Confirm no hour-sized raw cache.
- [ ] Export 16 seconds within an hour, a custom interval, the current 30 seconds,
  a whole segment and a range spanning segments/midnight. Confirm the review
  dialog interval/duration/size estimate, actual interval and alignment disclosure.
- [ ] Verify both honored and ignored EndTime, missing terminators and reliable
  terminators. The 16-second export must stop by coverage instead of fetching the
  remaining hour. Record bytes, startup, export duration and output duration.
- [ ] Interrupt before coverage: no partial output is published as complete.
  Cancel during Claim, Start and export finalization; no abandoned gallery entry.
- [ ] Test audio-less cameras, G.711 A-law, unsupported audio and long audio export.
  Check lip-sync/clap timing near beginning/middle/end. Verify disclosed errors
  for late audio or encoder failure.
- [ ] Open every exported format in Saved media, Android external player, VLC,
  and ffprobe/desktop decoder. Verify tracks, duration, keyframes, audio and
  requested content, not just a nonempty file. Check separate boundary exports.
- [ ] Disable Wi-Fi during startup, playback, seek and export; restore Wi-Fi and
  use Retry/Reconnect. No permanent spinner, black player or login storm.
- [ ] Rotate repeatedly, toggle fullscreen, lock/unlock, background/foreground,
  return from camera settings and switch playback → live. Check PTZ, live audio,
  camera configuration and Saved media for regressions.
- [ ] Test low storage, denied MediaStore access, a deleted saved URI, malformed
  catalog entries and identical filenames/timestamps on different NVR channels.
  Failed pending outputs are removed; user-saved media is never cache-evicted.

Measurement row template:

| APK | phone/Android | model/firmware/channel | codec/audio | request | actual first/last | first frame ms | seek ms | bytes | peak memory | export ms | result |
|---|---|---|---|---|---|---:|---:|---:|---:|---:|---|

Use adb logcat filtered to sanitized app diagnostics and `adb shell dumpsys
meminfo <package>` only on the maintainer-selected device. For exports:
`ffprobe -v error -show_streams -show_format file.mp4` and
`ffmpeg -v error -i file.mp4 -fps_mode:v passthrough -enc_time_base:v 1:1000000 -f null -` check container/decode health; visually
compare overlay/content to the requested interval. Preserve variable presentation timestamps
in the decoder check; a constant-rate null output can introduce its own timestamp rounding. Neither command alone proves
that the camera honored StartTime. Retain any unresolved firmware limitation in
the compatibility matrix before considering hardware acceptance.
