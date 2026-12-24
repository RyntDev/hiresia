<div align="center">

# Hiresia

**Standalone Bit-Perfect Hi-Res Audio Player for Android**

Powered by a custom **C++20 NDK native audio engine** (`libusbaudioengine.so`) with direct **UAC1/UAC2 USB DAC** output, **AAudio Exclusive HAL**, native lossless & **DSD/DoP 1.1** decoders, and **64-bit DSP**.

<p>
  <img src="https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Engine-C%2B%2B20%20NDK-00599C?style=flat-square&logo=cplusplus&logoColor=white" alt="C++20 NDK" />
  <img src="https://img.shields.io/badge/Audio-Bit--Perfect%20UAC1%2FUAC2-F3EAC3?style=flat-square&labelColor=161617" alt="Bit-Perfect UAC1/UAC2" />
  <img src="https://img.shields.io/badge/License-MIT-blue?style=flat-square" alt="MIT License" />
</p>

<br />

<img src="docs/screenshots/hero-showcase.png" alt="Hiresia Obsidian Gold UI Showcase" width="100%" />

<p align="center">
  <a href="https://sociabuzz.com/rynodev/tribe" target="_blank" rel="noopener noreferrer">
    <img src="docs/support-banner.svg" alt="Buy Me a Coffee — Support Hiresia Development on SociaBuzz" width="100%" />
  </a>
</p>

</div>

---

## What it does

- **Bit-Perfect C++20 Audio Engine** — Bypasses the Android AudioFlinger mixer and software DSP when Bit-Perfect mode is enabled, sending bit-exact PCM/DSD streams straight to your DAC.
- **Direct USB Audio Class Driver (`UAC1` & `UAC2`)** — Custom userspace native USB driver over Android USB Host / Linux `usbdevfs` with isochronous transfers, automatic hotplug detection, debounced detach recovery, and hardware Feature Unit volume (`UAC_SET_CUR`).
- **Direct AAudio Exclusive HAL** — Low-latency exclusive output path for internal DACs and wired headphones with automatic stream recovery on route transitions.
- **Native Lossless & Hi-Res Decoders** — Native C/C++ decoding for **FLAC, WAV, ALAC (MP4/M4A), WavPack (PCM/Float/DSD), TTA, DSD (DSF/DFF), Ogg Vorbis, and MP3**, plus a high-precision windowed **Sinc Resampler**.
- **DSD & DoP 1.1 Engine** — Choose between **Native DSD**, **DoP 1.1** (`0x05/0xFA` markers), or high-precision FIR **DSD-to-PCM** decimation.
- **64-Bit Audiophile DSP Suite** — 10-band Orfanidis symmetrical Parametric EQ (`-15 dB` to `+15 dB`) with AutoEQ text import, dynamic **AutoGain** anti-clipping, Bauer / Chu-Moy **Binaural Crossfeed**, Channel Balance, **TPDF Dither**, and **ReplayGain**.
- **Audiophile Volume System** — Hardware DAC, Software, Auto, and Fixed line-out modes with Linear, Perceptual Cubic, and Logarithmic (`-96 dB` to `0 dB`) curves plus built-in DAC hearing safety limits.
- **Honest Real-Time Signal Path Inspector & Stereo VU Meter** — Live C++ telemetry bottom sheet (`AudioOutputBottomSheet`) and stereo VU meter (`VUMeterView`) that only display `Bit-Perfect` when truly running bit-exact USB Direct (`usbdevfs`) with bypassed DSP and native sample-rate lock (honestly reporting `AAudio Float`, `64-Bit DSP`, or `64-Bit Sinc` otherwise).
- **Legal Open & Self-Hosted Streaming (`Stream` Tab)** — Unified streaming hub supporting **Internet Archive** Lossless 16/24-bit FLAC albums, **Radio Browser (CC0)** + curated Hi-Res FLAC radio stations, **Google Drive** multi-link public folders/files, **Open HTTP/WebDAV** folders, **Jellyfin**, **OpenSubsonic / Navidrome** (`format=raw`), and **Custom Hi-Res URLs** with smart range-caching.
- **Fast SQLite Library & Live Lyrics** — Indexed SQLite library (`Folder`, `Song`, `Album`, `Artist`, `Genre`, `Composer`, `Playlist`), album-grouped Queue, Sleep Timer, Lockscreen `MediaSession`, Home Widget, and HTTPS synced lyrics via [LRCLIB](https://lrclib.net/).
- **Borderless Obsidian Gold UI & Instant Bilingual Support** — Artwork-first, zero-border design across **Obsidian Gold (Dark)**, **Zest Light**, and **Aegean Light** palettes with instant in-app **English ↔ Bahasa Indonesia** switching.

> For the complete technical breakdown of every module and setting, see **[FEATURES.md](FEATURES.md)**.

---

## Tech & Build

**Stack:** Kotlin + AndroidX / ViewBinding + Jetpack Media3 + Glide on top of a custom **C++20 NDK** engine (`libusbaudioengine.so`) targeting `arm64-v8a`, `armeabi-v7a`, and `x86_64` (`minSdk 26`, `targetSdk 34`).

### Prerequisites
- **JDK 17** (or compatible JDK for Gradle 8.7)
- **Android SDK 34** + **Android NDK** + **CMake 3.22.1**

### Build from Source

```bash
git clone https://github.com/RyntDev/hiresia.git
cd hiresia
./gradlew assembleDebug
```

*(On Windows PowerShell: `.\gradlew.bat assembleDebug`)*

---

## Documentation

- **[FEATURES.md](FEATURES.md)** — Full feature specification across engine, decoders, DSP, volume system, and UI
- **[CHANGELOG.md](CHANGELOG.md)** — Version history and release notes
- **[THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)** — Open-source attributions & license texts (ALAC, WavPack 5.7.0, `dr_libs`, `stb_vorbis`, AndroidX, Glide)
- **[SECURITY.md](SECURITY.md)** — Offline-first privacy policy and private vulnerability reporting

---

## Privacy & Network

Hiresia works **100% offline** for local audio playback with **zero accounts, analytics, or telemetry**. All public services (LRCLIB synced lyrics, Internet Archive, Radio Browser, Google Drive) connect over **HTTPS**. Cleartext HTTP is permitted via `network_security_config.xml` solely so users can connect to self-hosted LAN servers (Navidrome, Jellyfin, OpenSubsonic, WebDAV) and official Icecast FLAC radio streams they explicitly choose. When requesting online synced lyrics, `LiveLyricsManager` sends only the track **title**, **artist**, and **duration** over HTTPS to [LRCLIB](https://lrclib.net/).

---

## Feedback, Contact & Support

- **Direct Contact (Support, Legal / Takedown Requests):** [rynodev2@gmail.com](mailto:rynodev2@gmail.com)
- **Found a bug or have an idea?** Open a [GitHub Issue](../../issues) or submit a private report (with optional screenshots/audio samples up to 10 MB, no GitHub account needed) via the **[Bug Report & Feedback Form](https://docs.google.com/forms/d/e/1FAIpQLSfe809fZb4Sg_37t5HjpQ0gW2WjYzNYuhyE4QPkKRHKc0DDBw/viewform)**.
- **Support Development:** [Support RyntDev on SociaBuzz](https://sociabuzz.com/rynodev/tribe)
- **Disclaimer & Modular Streaming Providers:** Hiresia is an open-source audio player that does **not** host, redistribute, or store copyrighted media files. All online streaming integrations are strictly isolated inside `app/src/main/java/com/hiresia/audioplayer/streaming/` and registered through `StreamingModuleRegistry.kt`. If you are a rights holder or service operator requesting modification or removal of a specific integration, please email **[rynodev2@gmail.com](mailto:rynodev2@gmail.com)** and we will respond promptly.

---

## License

Licensed under the **[MIT License](LICENSE)** — Copyright (c) 2026 RyntDev (Hiresia).
