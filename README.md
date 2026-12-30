# MirrorCast for Samsung Tizen 2.3 TV

**English** | [繁體中文](README.zh-TW.md)

A complete low-latency wireless screen-mirroring ecosystem built for **2015 Samsung 4K Smart TVs (`UA48JU6000` / Tizen 2.3)**, supporting one-tap casting from both **macOS (Apple Silicon / Intel)** and **Android (Galaxy S24)** with **zero-touch LAN auto-discovery** (no manual IP entry or source switching) and a **zero-TV-app DLNA fallback** supporting up to 4K/3K.

> [!NOTE]
> If your Samsung TV's built-in **Smart View / Miracast / AirPlay** already works reliably, using the native feature is usually a simpler and better option (lower latency and zero sideloading). This project specifically exists for older TVs like the 2015 `UA48JU6000` where Smart View / Wi-Fi Direct discovery is broken or unstable, and for casting from macOS without AirPlay support.

---

## Architecture Overview

```text
┌──────────────────────────────┐        ┌─────────────────────────────────────────┐
│ Mac (MirrorCast.app v2.1.2)  │        │  2015 Samsung UA48JU6000 (Tizen 2.3)    │
│ ScreenCaptureKit (sRGB/709)  │        │                                         │
│ VideoToolbox H.264 + AAC     ├─ WS ──▶│  MirrorCast Receiver v2.1.3 (.wgt)      │
│ /mc-ping + :8790/ws-fmp4-av  │ ~0.9s  │  Pure-ES5 ISO BMFF split + dual SB MSE  │
└──────────────────────────────┘        │  Auto-discovery / 0.75s sync / recovery │
                                        └─────────────────────────────────────────┘
┌──────────────────────────────┐                        ▲
│ Galaxy S24 (APK v2.1.3)      │                        │
│ MediaProjection + GL 16:9    ├─ WS ───────────────────┘
│ MediaCodec 16M CBR + AAC     │ ~0.9s  (Or switch to DLNA HTTP M2TS 25M/35M CBR)
│ /mc-ping + :8790/ws-fmp4-av  │        (No TV app needed, ~2.5–3s, up to 4K/3K)
└──────────────────────────────┘
```

---

## Versions & Features

| Component | Version | Directory | Highlights |
| --- | --- | --- | --- |
| **macOS Sender** | `v2.1.2` | [`macos/`](macos/) | Native `ScreenCaptureKit` video + system audio, `sRGB + BT.709` color accuracy, shimmer-free constant-quality `h264_videotoolbox -q:v 72 -g 6`, auto-start on launch, display sleep prevention, DLNA 4K/3K fallback intact |
| **Android Sender (Galaxy S24)** | `v2.1.3` | [`android/`](android/) | `MediaProjection` + OpenGL 16:9 crop, internal AAC 48kHz audio, burst-free `16M CBR` + `KEY_I_FRAME_INTERVAL=0.2f`, explicit `BT.709 / Limited Range / SDR` metadata, fixed Wi-Fi LAN IP detection, `SCREEN_DIM_WAKE_LOCK` + `WIFI_MODE_FULL_LOW_LATENCY` |
| **Tizen 2.3 TV Receiver** | `v2.1.3` | [`tizen/`](tizen/) | Strict ES5 ISO BMFF splitter feeding independent H.264 & AAC `SourceBuffer`s (fixes silent muxed audio on Tizen 2.3), `tfdt` zero-rebase, LAN auto-discovery, fixed-rate `playbackRate` detection, `0.75s` fast auto-sync, underrun / 1-fps auto-recovery |

---

## Everyday Usage (Zero-Touch Auto-Connect)

1. **TV**: Open **MirrorCast Receiver**. It immediately starts scanning your LAN for active senders. *(Press **OK** for manual settings; while casting, press **Right** for instant live-edge sync, or **OK / 0** to toggle the HUD.)*
2. **Mac**: Open **MirrorCast**. *(First launch only: click "Start Mirroring" in the menu bar and grant Screen Recording permission. Subsequent launches auto-start with zero clicks and connect in ~1s.)*
3. **Galaxy S24**: Open **MirrorCast** and tap **Start now** on the auto-prompted capture dialog. The TV connects automatically within ~1–2s.
4. **Switching Devices**: Stop the active sender and start the other — the TV automatically returns to discovery and switches over in ~1–2s.

### Recommended Settings & Power-Saving Tips

- **Remove white halos around black text**: On the Samsung TV, set **MENU → Picture → Sharpness (`清晰度`) to `0`** and turn off Digital Clean View / MPEG Noise Filter.
- **Save battery while casting**: You can turn MacBook Air screen brightness all the way down to **0 (backlight off)**; Galaxy S24 automatically dims the OLED while preventing screen lock. The TV stream stays at **100% full brightness**.
- **Need native 2K / 4K sharpness?**: Use the **📺 Built-in DLNA mode (~2.5–3s)** — 2015 Tizen 2.3 WebKit MSE hardware-caps at `1080p 30fps`, whereas the native DLNA player handles up to 4K/3K (H.264 Level 5.1).

---

## Downloads & Building

Prebuilt binaries are available on the **[GitHub Releases (`v2.1.3`)](https://github.com/amais23/mirrorcast-samsung-tv/releases/tag/v2.1.3)** page:

- `MirrorCast-2.1.2.dmg` — macOS Universal Binary (`arm64` + `x86_64`, requires Homebrew `ffmpeg`)
- `MirrorCast-S24.apk` — Android 10+ (API 29+)
- `MirrorCastReceiver.wgt` — Sideload via **Apps2Samsung** to a Samsung Tizen 2.3 TV with Developer Mode enabled

Build from source:

```bash
# macOS (Swift + Universal Binary)
cd macos && ./build.sh

# Android (requires Android SDK 34 + OpenJDK 17; no Gradle / Android Studio needed)
cd android && ./build.sh

# Tizen 2.3 TV Receiver (requires node for strict ES5 verification)
cd tizen && chmod +x build.sh && ./build.sh
```

---

## Technical Notes

For full empirical findings, Tizen 2.3 WebKit MSE quirks, bitrate/PSNR benchmarks, P3→sRGB color fixes, Qualcomm I-frame tuning, and the `/mc-ping` discovery protocol, see:
👉 [`docs/TECHNICAL_NOTES.md`](docs/TECHNICAL_NOTES.md) *(Traditional Chinese)*

---

## License & Credits

- `android/`, `tizen/`, `docs/`, and root files are licensed under the **MIT License** (see [`LICENSE.md`](LICENSE.md)).
- `macos/` is derived from [`greensteindesign/mirrorcast-macos`](https://github.com/greensteindesign/mirrorcast-macos) and remains licensed under the **PolyForm Noncommercial License 1.0.0** (see [`macos/LICENSE.md`](macos/LICENSE.md)).
- **Disclaimer**: This is an independent, unofficial open-source project and is not affiliated with, endorsed by, or sponsored by Samsung Electronics, Apple, or Google. *Samsung*, *Tizen*, *Smart View*, and *Galaxy* are trademarks of Samsung Electronics Co., Ltd.; *macOS* and *AirPlay* are trademarks of Apple Inc.; *Android* is a trademark of Google LLC.
