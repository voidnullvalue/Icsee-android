# ADB regression — 2026-12-11

Maintainer-authorized USB testing used a Pixel 6, Android 16 / API 36,
BP4A.251205.006. The camera reported firmware
`V5.11.R02.000809V1.10010.346837.0000010`. This is a different profile from
the two devices reported in issue #21. No hardware runner or camera access was
added to CI. Credentials stayed in the Android application.

## Reproduced failures and fixes

- Recording bootstrap rejected a successful bare `OPTimeQuery` response. Accept
  the time value only on the expected response ID and authenticated session,
  with validated camera-local date syntax.
- Empty catalog responses used `Name:""`, `Ret:119`. Accept this narrowly scoped
  no-files response without poisoning subsequent catalog queries.
- Time-positioned media began inside a media unit. Startup now searches for a
  valid FC header/configuration with a 4 MiB discard limit and at most 15 bytes
  retained while scanning. Once synchronized, lengths and framing remain strict.
  Complete parameter sets and a random-access picture remain prerequisites.
- Returning from Full timeline recreated the live screen on Controls. Preserve
  the live screen's selected tab across this navigation handoff.
- Preserve selected date, catalog and position when a same-camera foreground
  refresh fails. A different camera/channel starts with an empty catalog.
- Overlapping catalog entries produced duplicate exports. Plan nonoverlapping
  windows, sharing the same interval planning with export size estimates. Reject
  requests spanning missing footage before publication.
- Cancelled authentication was caught as a connection failure and could publish
  an illegal/stale Failed state. Propagate cancellation, check activity after
  connection/login, and ignore old transport keepalive failures.
- Espresso 3.6.1 failed input initialization on the phone. The test-only 3.7.0
  dependency fixes its removed reflective InputManager API usage.

## Observations

Real progressive DownloadStart playback rendered HEVC 2304×2592 and G.711
A-law audio. Observed first-frame diagnostics included 809 ms, 672 ms and
779 ms. A foreground resume rendered in 400 ms. These are individual observations,
not percentile measurements or acceptance of the three-second target on all
firmware. A short complete playback reported 97 pictures received and rendered,
zero decoder errors, 1,736,704 bytes and 131,072 bytes in the Media3 allocator.
Allocator figures exclude codec/platform memory.

Pause released the active player and retained its camera-local position. Paused
background/foreground preserved that position; playing background/foreground
resumed from the previous position. Playback survived a fullscreen round trip.
Live video remained available on return. Further repeated tests are recorded
below as they complete.

A requested 16-second export, 13:50:05–13:50:21, completed with declared
keyframe preroll: actual 13:50:00–13:50:21, 3,080,192 bytes received per output.
Before overlap planning was fixed, two equivalent outputs were published. Desktop
ffprobe found HEVC 2304×2592 (21.083333 seconds), mono 8 kHz AAC (21.376 seconds),
2,879,656 bytes. Full ffmpeg decode completed without errors. No physical camera
footage is committed or uploaded as test evidence.

The newest six-second segment returned an incomplete tail on a resumed request;
whole-segment export did not establish requested coverage and correctly failed
without publication. This firmware behavior remains a limitation to investigate;
it is not treated as a successful complete export. Older footage played and the
bounded export above completed.

## Scope remaining

Native playback was subsequently verified: a request at 13:50:05 rendered in
784 ms. A seek to 13:52:30 in a five-minute segment (44,293,120 catalog bytes)
rendered in 1,882 ms; the diagnostic snapshot had received 589,824 bytes.
After fullscreen, rendered frames advanced from 1 to 92 without a new seek or
decoder error. Returning to the live Recordings tab retained Playing at 13:52:48.

Multi-channel
NVRs, the reported Razr, hour-long sources, network interruption, low storage,
long audio synchronization and every hardware-checklist case remain provisional.
Synthetic tests cannot establish those physical behaviors.

The final local JVM suite passed 232 tests; the phone instrumentation suite passed
all 11 recording tests, including real AVC/HEVC decoding and AAC export from
generated media. These generated-media tests are distinct from the camera results.
