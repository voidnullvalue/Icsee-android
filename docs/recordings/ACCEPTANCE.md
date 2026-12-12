# Acceptance and available measurements

This report distinguishes code, synthetic verification and physical acceptance.
The overhaul is **not finally hardware accepted**. Maintainer-authorized USB
regression now covers one Pixel 6 / Android 16 and firmware V5.11.R02.000809V1.10010.346837.0000010.
See [ADB observations and remaining limitations](ADB_REGRESSION.md). Other profiles
and the remaining hardware checklist stay provisional.

## Section 23 architectural criteria

| Requirement | Implementation / verification | Remaining qualification |
|---|---|---|
| No complete download/MP4 prerequisite | DVRIP → extractor → Media3; old streamForPlayback/playTimeRange export paths removed | Native and download sockets verified on one profile; others pending |
| Incremental media readiness | Real rendered-first-frame callback; watchdog | Observed first frames 400–809 ms on one profile; not a percentile target |
| Timestamp timeline seeking | Timestamp callbacks and coalesced requests, not physical-file clicks | Two gesture tests passed on Pixel 6; wider phone coverage pending |
| Supported firmware avoids preceding footage | New StartTime with immutable channel/file/session context; reject grossly earlier media | Native middle seek observed at 1,882 ms; broader profiles pending |
| Short confirmed activity targets its interval | Independent event model and coverage gate; synthetic 60-min/16-s scenario | No verified device event index; UI honestly shows availability |
| Bounded exports enforce boundaries | Anchored cadence/coverage stops transfer; keyframe deviation disclosed | Clock quantization/cadence must be validated on hardware |
| Missing terminators safe | Coverage can succeed; stalls/budgets cannot establish success | Whole-file media end still needs validated coverage/EOS |
| Lazy discovery | Selected date, both catalog labels, partial results, bounded LRU | Equal-timestamp saturation cannot be solved without a secondary device cursor; remains explicitly partial |
| Bounded memory | 2 MiB media units, bounded queues, 12 MiB Media3 target, 2 MiB interleave samples, 8 MiB metadata LRU | Whole-process/decoder memory unmeasured |
| Long supported audio retained | Incremental G.711 playback and AAC export, no duration/size drop rule | Late G.711 is supported; AAC failures retain video with explicit degradation |
| Channel isolation | Strong identity, channel selection, owned operation socket, legacy ambiguity retained | Physical NVR switching pending |
| No indefinite black/loading state | First-frame and command/data deadlines, visible errors/retry | Device-specific decoder failure paths pending |
| Saved media preserved | Existing Saved library/player retained, atomic publication | Physical/external-player regression pending |
| Live/PTZ/config/session not regressed | Configuration remains separate, registry/crypto/sequence reused, no seek logins | Full hardware checklist pending |
| Automated tests/lint | Local JVM suites and new loopback tests; Android instrumentation build/CI validation tracked in PR | See final CI results rather than infer success from this document |
| CI-built APK | Existing CI workflow uploads debug APK on successful PR check | Link/run recorded in PR after completion |

## Available measurements

Initial local run: 22 new JVM recording tests passed. The recorded test-suite
wall times were 0.056 s (core, 8 tests), 0.464 s (catalog/safety, 9 tests), and
0.563 s (loopback transfer, 5 tests). These are test-suite times on the build host,
**not Android first-frame, seek, export, network or memory measurements**. Later
runs may differ. The loopback critical scenario transfers only the selected
synthetic interval and closes instead of consuming the remaining simulated hour.
The premature-stall scenario rejects completion. No throughput estimate is used
as a completeness assertion.

A local installable debug APK was produced during verification. The final
review artifact must come from the PR's successful GitHub Actions run. Generated
AVC/HEVC + A-law instrumentation scenarios exercise Android MediaMuxer/AAC and
extractor validation in an isolated emulator. Instrumentation metrics are logged
under `RecordingSyntheticTest`; they do not establish physical firmware behavior.

Individual first-frame and seek observations are recorded in ADB_REGRESSION.md.
Statistical targets remain unverified: first frame ≤3 s, seeks 2–3 s, cancellation
~1 s subject to platform cleanup, ≤32 MiB non-platform media buffering. The
runtime diagnostics expose requested/actual position, timing confidence, bytes,
codec/resolution/audio, pictures/rendered frames, Media3 allocator bytes and
buffer duration, first-frame/seek latency, seek/cancel/reconnect counts and errors.
Export results report completion reason and actual interval. No footage or
credentials are included.

## Requirement groups 1–25

1–3: Baseline and symptoms documented in AUDIT; baseline was latest main and
unchanged from the supplied review SHA. Contributor and maintainer ancestry kept.
4: Dedicated recording package; old device-management implementation removed.
5–6: Native and download paths, session reuse, independent operation sockets,
coalescing and cancellation implemented. Unknown actions are not guessed.
7–8: Incremental documented framing, codec-specific pictures, media timing and
confidence implemented. Unsupported layouts and ambiguous timing fail visibly.
9–10: Selected-day catalog and shared time browser implemented. Detailed event
indexing remains unavailable; filename boundaries are not fabricated.
11–13: Bounded buffering and media-coverage exports implemented; synthetic tests
cover critical missing-terminator/ignored-EndTime behavior. Hardware performance
remains provisional.
14–15: Incremental audio/muxing and validated separate segment outputs implemented;
late audio is preserved and audio-failure degradation is explicit.
16–18: Channel cache identities and conservative index matching, explicit playback
states/deadlines/retry implemented. Remote thumbnails are disabled rather than
allowed to compete with playback; no automatic full-file fallback is offered.
19–20: Sanitized local diagnostics, limits and atomic pending publication reviewed.
No runtime dependency was added. AndroidX instrumentation dependencies are
Apache-2.0 test-only; generated test patterns contain no captured footage.
21: JVM and isolated Android regression tests added. Not every requested UI race,
codec/device combination or firmware quirk is exhaustively automated.
22: Maintainer checklist supplied; authorized ADB subset executed on one phone/camera. No self-hosted runner.
23: Criterion details and qualifications above; no claim of final acceptance.
24: Audit, core, transport, export, UI migration, cache, tests and documentation
are separate commits. Correctness fixes are follow-up commits as needed.
25: Branch, review PR, CI artifact and reports are the intended review deliverables;
no merge, issue closure or production release is authorized or performed.

Latest local verification: 232 JVM tests and all 11 recording instrumentation
tests on the Pixel 6 passed. Desktop ffprobe/ffmpeg validated a camera export
with HEVC and AAC. Final CI status and artifact are tracked in the PR.
