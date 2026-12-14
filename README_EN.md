<div align="center">

<img src="docs/assets/icon.png" width="118" height="118" alt="Fola Voice Bridge Icon" />

# Fola Voice Bridge

**Bring macOS Google Antigravity Voice Mode (Fola / Gemini Live) to Your Mobile & Bluetooth Headset**  
**31 ms** 5G IPv6 P2P · **0%** Mac Speaker Crosstalk · **Non-Root** Single-VPN Coexistence · **Liquid Aurora** Native Android UI

<p>
  <a href="https://github.com/airesearchjishengyin/fola-voice-bridge/blob/main/LICENSE"><img src="https://img.shields.io/badge/License-MIT-38bdf8?style=flat-square" alt="MIT License" /></a>
  <img src="https://img.shields.io/badge/Version-v0.7.0-818cf8?style=flat-square" alt="Version v0.7.0" />
  <img src="https://img.shields.io/badge/macOS-13%2B-0f172a?style=flat-square&logo=apple&logoColor=white" alt="macOS 13+" />
  <img src="https://img.shields.io/badge/Android-8.0%E2%80%9315-10b981?style=flat-square&logo=android&logoColor=white" alt="Android 8-15" />
  <img src="https://img.shields.io/badge/iOS-Safari%20PWA%20(Beta)-38bdf8?style=flat-square&logo=apple&logoColor=white" alt="iOS Safari PWA Beta" />
  <img src="https://img.shields.io/badge/5G%20IPv6%20P2P-31ms-22d3ee?style=flat-square" alt="31ms IPv6 P2P" />
  <img src="https://img.shields.io/badge/sing--box-SFA%201.14%2B-6366f1?style=flat-square" alt="sing-box 1.14+" />
</p>

<p>
  <a href="README.md">简体中文</a> &nbsp;|&nbsp; <b>English</b>
</p>

<br />

<img src="docs/assets/hero-banner.svg" width="100%" alt="Fola Voice Bridge Hero Banner" />

</div>

---

> [!NOTE]
> **Why this exists**: Google Antigravity's real-time Voice Mode (**Fola**) currently runs locally only and is not yet available in Remote Control web or mobile clients. Without modifying any official binaries, this project bridges the official `agy` CLI (`ANTIGRAVITY_MIC` protocol) to your phone and Bluetooth headset over WAN with ~30 ms P2P latency.

## Highlights

- **Process-Isolated Audio (`0%` macOS Crosstalk)**: Connects directly to `agy` via `ANTIGRAVITY_MIC` (`JETSKI-AUDIO/1` TCP framing in [direct_audio_hub.py](direct_audio_hub.py)). No BlackHole or system audio switching required — watch videos or take calls on your Mac while talking to Fola on your phone.
- **Native Android App (`v0.6.1` Liquid Aurora UI)**: Zero-Gradle, hardware-accelerated `LiquidAuroraView` fluid plasma orb that reacts live to your mic & Fola speech, paired with hardware `AcousticEchoCanceler`, Android 12+ `setCommunicationDevice` Bluetooth hot-switching, hold-to-talk (PTT), and `MediaSession` earbud button toggle.
- **Offline Pocket Wake-Word**: Client-side standby silence suppression (`0 KB/s` idle) + Mac-side offline `faster-whisper-base` detection for `"Hey Google"` / custom wake phrases with repetition-loop suppression and 15 s auto-sleep.
- **Non-Root Android Single-VPN + 31 ms 5G IPv6 P2P**: [sfa/generate_sfa_config.py](sfa/generate_sfa_config.py) merges your proxy subscription (Clash YAML / V2Ray Base64 / sing-box JSON) with `sing-box 1.14+`'s native embedded `tailscale` endpoint and MagicDNS (`ts-dns`) inside one Android `VpnService`. Enabling IPv6 on your home router bypasses dual IPv4 CGNAT and drops cellular RTT from ~388–1044 ms down to **31 ms**.

## Architecture & Benchmark

<div align="center">
  <img src="docs/assets/architecture.svg" width="100%" alt="Architecture" />
  <br /><br />
  <img src="docs/assets/latency-comparison.svg" width="100%" alt="5G Latency Comparison" />
  <br /><br />
  <img src="docs/assets/ui-showcase.svg" width="100%" alt="Liquid Aurora Android UI Showcase" />
</div>

## Quick Start

1. **Prerequisites (macOS)**: Install and authenticate the official Antigravity CLI (`agy`) and [Tailscale](https://tailscale.com/).
2. **Start the Mac bridge**:
   ```bash
   git clone https://github.com/airesearchjishengyin/fola-voice-bridge.git
   cd fola-voice-bridge
   python3 -m venv .venv
   .venv/bin/pip install -e .
   ./start.sh
   ```
   A `0600` auth token is generated automatically in `.bridge_token`.
3. **Expose `/voice` via Tailscale**:
   ```bash
   tailscale serve --bg --set-path /voice http://127.0.0.1:8765
   tailscale funnel --bg --set-path /voice http://127.0.0.1:8765
   ```
4. **Connect from mobile**:
   - **Android (verified)**: Build & install the native client (see [android-app/README.md](android-app/README.md)).
   - **iPhone / iPad (iOS Safari PWA — Beta, untested on physical iPhone)**: Open `https://<your-mac>.<your-tailnet>.ts.net/voice/` in Safari → **Share** → **Add to Home Screen** for the full-screen Liquid Aurora PWA. Works alongside the official App Store **sing-box (SFI)** single-VPN client (note: iOS Safari suspends web mic capture when locked/backgrounded, so foreground PTT is recommended).
5. **Optional 31 ms 5G P2P Single-VPN setup**: See [sfa/README.md](sfa/README.md).

## License

Released under the [MIT License](LICENSE).
