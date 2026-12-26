<div align="center">

<img src="docs/logo.svg" width="120" alt="iCSee Local Control logo" />

# iCSee Local Control

**Local-only Android control for iCSee / Xiongmai / XMEye cameras over their native DVRIP protocol — no cloud account, no cloud SDK, no analytics.**

[![CI](https://github.com/voidnullvalue/Icsee-android/actions/workflows/ci.yml/badge.svg)](https://github.com/voidnullvalue/Icsee-android/actions/workflows/ci.yml)
[![Latest release](https://img.shields.io/github/v/release/voidnullvalue/Icsee-android?sort=semver&color=22d3ee)](https://github.com/voidnullvalue/Icsee-android/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/voidnullvalue/Icsee-android/total?color=34d399&label=downloads)](https://github.com/voidnullvalue/Icsee-android/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3ddc84?logo=android&logoColor=white)
![Kotlin + Compose](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)

</div>

---

A greenfield Android app that talks **directly** to an iCSee/Xiongmai/XMEye-family
camera on your LAN over its native DVRIP protocol (TCP 34567) and RTSP — with
**no** iCSee/XMEye/JFTech cloud account, cloud SDK, Firebase, or analytics. Built
and verified against a real camera; every protocol decision is backed by captured
or live-probed bytes documented in [`PROTOCOL_NOTES.md`](PROTOCOL_NOTES.md).


Special thanks goes to my wife for hitting the reset button on the camera lots of times at odd hours.

**AVTalk credit:** major thanks to [@jericjan](https://github.com/jericjan) for reverse-engineering the AVTalk protocol, providing the working `main.py` reference implementation, testing the Android port on real AVTalk-capable hardware, and reporting the client-preview rotation bug that led to the final fix.

## Contents

- [Download](#download)
- [Status](#status)
- [Features](#features)
- [Build from source](#build-from-source)
- [Architecture](#architecture)
- [Documentation](#documentation)
- [What's deliberately not here](#whats-deliberately-not-here)
- [License](#license)

## Download

Grab the latest APK from the [**Releases**](https://github.com/voidnullvalue/Icsee-android/releases/latest)
page and install it directly (enable *install unknown apps* for your browser or
file manager). Builds are produced by CI on every tagged release.

> Release builds are signed with the standard Android **debug** key — fine for
> sideloading, not for Play distribution.

## Status

A real, building, testable application. Verified live against the target camera:

| Capability | Status | Notes |
|---|---|---|
| DVRIP-Web login | ✅ Verified live | Plaintext login; password via the Sofia mod-62 MD5 hash. Real `SessionID`, `Ret: 100`. No RSA/AES needed on this path. |
| PTZ pan / tilt | ✅ Verified live | 8-direction movement and stop confirmed via `Ret` codes (and visible motion on-device). |
| Live video | ✅ Verified live | RTSP (H.265 + PCMA) via `androidx.media3`. DVRIP's own media channel claims OK but delivered no bytes on this camera, so RTSP is the real path. |
| Push-to-talk | ✅ Verified **audible** | Non-obvious: OPTalk *Claim* (1434) returns `Ret: 100` but leaves the speaker shut — a plaintext OPTalk **`Start`** (1430) opens it, then G.711 A-law frames play out loud. |
| AVTalk phone → camera | ✅ Verified on hardware | Sends the Android phone camera as H.265/HEVC and microphone as G.711 A-law to compatible cameras with a built-in display/speaker. Three DVRIP sockets share one session: control, OPMonitor, and AVTalk media. Hardware-tested by `@jericjan`; see [`AVTALK.md`](AVTALK.md). |
| BLE Wi-Fi provisioning | ✅ Verified on hardware | App scans, connects, sends Wi-Fi credentials over BLE, and the **camera joins the router**. It drops BLE before reporting its own login, so the app falls back to `admin`/no-password to reach it over LAN, then independently recovers and displays the **real** provisioned account (username + plaintext password) via `GetRandomUser` + AES decryption — see `SECURITY.md`. |
| Keepalive / reconnect | ✅ Verified live | `1006` keepalive `Ret: 100`; bounded-backoff reconnect. |
| PTZ presets | ✅ Verified live | `OPPTZControl` Set/Goto/Clear preset — `Ret: 100`. |
| Device management | ✅ Verified live | SystemInfo, device time, reboot, and generic get/set of ~any named config (msg 1020/1042/1040). |
| Username change | ✅ Verified live | `ModifyUser` (msg 1484) renames the account; re-login under the new name confirmed. |
| Password change | ✅ Verified live | Uses `ChangeRandomUser` (msg 1660, session-less) — verified 2026-07-07 against the real `xkfu` account on an already-provisioned camera: old password rejected afterward, new password authenticates. Two other candidate mechanisms (`ModifyPassword` alone; `ModifyPassword` + `System.ExUserMap`) were tried first and confirmed NOT to work despite ACKing `Ret:100` — see [`PASSWORD_CHANGE_RE.md`](PASSWORD_CHANGE_RE.md). Doesn't touch the unremovable blank-`admin` backdoor — see [`SECURITY.md`](SECURITY.md). |
| SD storage & recordings | ✅ Verified live | Storage status, format (confirm-gated), and clip listing (`OPFileQuery` — needs `"Event":"*"` or it returns `Ret:119`). |
| Recorded-video download & playback | ✅ Verified live | Clips are XM-private-framed **HEVC** (not H.264 — that was the old "media-byte gap"); pulled via `OPPlayBack` (Claim 1424 → DownloadStart 1420, data on 1426), wrapper NALs stripped, remuxed to MP4, saved to the gallery and opened in the system player. |
| Recording schedule & clock | ✅ Verified live | Visual weekly schedule editor (`Record` config `TimeSection`, TimeSection-only edits honored), and one-tap camera **clock sync** (`OPTimeSetting`, msg 1450). |
| LAN discovery | ✅ Verified live | UDP client probe and beacon-response parsing verified end-to-end on hardware; camera discovery confirmed. |

Full evidence and the honest caveats live in [`PROTOCOL_STATUS.md`](PROTOCOL_STATUS.md).

> **Device security note:** this camera exposes an `admin` account with a blank
> password that always authenticates over DVRIP on the LAN and cannot be
> secured — configured passwords are ignored for it. Worse, that backdoor
> login is also enough to recover the "real" provisioned account's plaintext
> password on demand (no secret beyond the device's own serial number is
> involved). This is a firmware defect (classic Xiongmai default account),
> documented with evidence in [`SECURITY.md`](SECURITY.md). The app therefore
> does not pretend to "secure" the device — it does, however, surface the real
> credentials to the user so they at least know what they are.

## Features

- 📡 **LAN discovery** — UDP beacon probe + parsing, bounded window, multicast lock
- 🌐 **VPN discovery** — unicast subnet sweep that validates DVRIP, for cameras reached over WireGuard/routed tunnels
- 🔐 **Confirmed plaintext DVRIP-Web login** — Sofia hash, verified end-to-end
- ♻️ **Session state machine** — keepalive + bounded-backoff reconnect
- 📼 **Multi-channel NVR/PVR** — one entry per device, channels expanded into the live swipe pager; device-side channel names ("CAM-01", "D05", ...) fetched via the CONFIG_GET_EX (1048) "ChannelTitle" catalog and used as page titles. Press **Detect** in the camera settings to (re-)fetch the channel count and names, then Save
- 🎮 **PTZ** — 8-direction press-and-hold pad, stop-on-release, adjustable speed, **presets** (tap-recall / hold-save)
- 🎥 **Live video** — RTSP (H.265 + PCMA) via `androidx.media3` / `PlayerView`; **full-screen drag-to-steer** PTZ
- 🎙️ **Push-to-talk** — dedicated talk connection, OPTalk Claim + Start handshake, G.711 A-law upstream
- 📲 **AVTalk phone → camera broadcasting** — sends the phone camera as H.265/HEVC plus microphone audio as G.711 A-law to compatible camera screens/speakers; hardware-verified, with front/back lens switching and corrected local preview orientation
- 📶 **BLE pairing / Wi-Fi provisioning** — scanner + GATT choreography matched to the factory app; recovers and displays the real provisioned account (not just the factory backdoor) via `GetRandomUser` + AES decryption, independent of BLE ACK capture
- 🛠️ **Device management** — device info, time, reboot, **username / password change**, and a generic get/set editor for any named DVRIP config
- 📖 **Typed setting controls** — protocol keys shown with friendly labels + descriptions, and edited with the right control for the type: switches for on/off flags, dropdowns for enums, sliders for numeric ranges (no raw hex)
- 🖼️ **Friendly Image settings** — flip / mirror / gain / day-night as real controls
- 💾 **SD card & recordings** — storage status, format (confirm-gated), a recorded-clip grid, and **download + in-gallery playback** (private-framed HEVC pulled over DVRIP and remuxed to MP4)
- 🗓️ **Recording schedule** — a visual weekly editor (per-day windows: off / continuous / on-motion / on-alarm)
- 🕑 **Camera clock sync** — set the camera's time from the phone in one tap
- 🔓 **Reveal-password** toggles on every password field
- 🎨 **Modern, dark, touch-first** Jetpack Compose UI — one cohesive design system, camera-lens app icon
- 🩺 **Sanitized diagnostics** screen — never shows credentials or keys

## Using over a VPN (WireGuard)

The app works against a camera reached through a routed VPN (e.g. WireGuard,
phone → home router), with two things to know:

- **Discovery** — the normal LAN discovery uses a UDP **broadcast**, which does
  not cross a routed tunnel. Use **"Scan subnet (VPN)"** on the camera list
  instead: enter the camera's subnet (e.g. `192.168.88`) and it sweeps the
  `/24` by unicast, keeping only hosts that return a valid DVRIP response. (A
  plain port scan is unreliable here — some routers/VPN endpoints ACK
  connections for the whole subnet, so the sweep validates the DVRIP protocol,
  not just an open port.) Adding a camera **by IP** always works too.
- **Reliability** — if the tunnel connects then goes idle, set
  `PersistentKeepalive = 25` on the peer and exclude both the WireGuard app and
  iCSee from Android battery optimization. For smooth RTSP video, lower the
  client `MTU` to ~`1280` (WireGuard's overhead otherwise silently drops large
  video packets). Make sure the peer's `AllowedIPs` includes the camera subnet.

## Build from source

```bash
./gradlew testDebugUnitTest assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

Requirements: JDK 17, Android SDK 36. CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml))
runs the unit tests, lint, and a debug assemble on every push and PR.

Developing on ARM64 (Termux/proot)? See [`BUILDING_IN_PROOT.md`](BUILDING_IN_PROOT.md)
for the aapt2-under-QEMU toolchain. Live-probe credentials go in the gitignored
`local-test.properties` (see `local-test.properties.example`).

## Architecture

```
app/src/main/kotlin/com/voidnullvalue/icseelocal/
  ui/          Compose screens + ViewModels (camera list, settings, live, diagnostics, BLE,
               device management, generic config editor, image settings, recordings) + theme
  model/       CameraDescriptor, ConnectionState state machine
  discovery/   UDP beacon probe/parsing, multicast lock
  dvrip/       20-byte header framing, frame assembler, TCP transport, message-id catalog
  crypto/      Sofia password hash, RSA public-key parsing, AES SessionCrypto
  config/      Generic named-config get/set channel, field constraint metadata, field docs
  session/     Login negotiator, session manager, keepalive, reconnect backoff, command channel
  ptz/         OPPTZControl JSON builder, press-and-hold controller
  video/       RTSP player, media stream reassembly, snapshot capture, recorded-clip download + HEVC→MP4 remux
  audio/       G.711 A-law codec, talk-frame wrapping, microphone capture, talk controller
  avtalk/      Phone-camera HEVC source, AVTalk control/media client, frame wrappers, live broadcaster
  ble/         BLE scanner (manufacturer-data beacon match), pairing/Wi-Fi provisioning client + codec
  storage/     Keystore-backed credential storage, DataStore for non-sensitive prefs
```

## Documentation

| Doc | What's in it |
|---|---|
| [`PROTOCOL_NOTES.md`](PROTOCOL_NOTES.md) | The evidence — pcap + live findings, with exact bytes |
| [`PROTOCOL_STATUS.md`](PROTOCOL_STATUS.md) | Feature-by-feature verified/blocked status |
| [`AVTALK.md`](AVTALK.md) | Verified phone-to-camera AVTalk flow, media framing, orientation behavior, and contributor credit |
| [`PASSWORD_CHANGE_RE.md`](PASSWORD_CHANGE_RE.md) | How credential change works on this firmware (via `ChangeRandomUser`, msg 1660 — the `ModifyPassword` variants that only ACK `Ret:100` don't stick) and why the backdoor makes it moot |
| [`BUILDING_IN_PROOT.md`](BUILDING_IN_PROOT.md) | ARM64 toolchain setup details |
| [`TESTING.md`](TESTING.md) | Unit tests + opt-in live hardware tests |
| [`SECURITY.md`](SECURITY.md) | Threat model, the blank-`admin` backdoor finding, crypto/credential-storage choices |

## What's deliberately not here

No iCSee/XMEye/JFTech cloud SDK, no Firebase, no analytics/ads SDKs, no
Flutter/React Native/WebView wrapper, no custom crypto primitives, and no
hardcoded credentials.

Earlier versions had an easter egg, the Konami code on PTZ would connect to archive.org to play "funkytown" over the speaker and make the camera "dance" to it. The trigger has been removed. As this project is now being actively used by others, I no longer felt the code was appropriate. 

## License

[MIT](LICENSE) © 2026 |VOID|

For use with cameras you own or are authorized to control on your own network.
DVRIP protocol details here were determined by observing traffic to/from a
camera under the author's control.
