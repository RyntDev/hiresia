# Changelog

All notable changes to **Hiresia** are documented in this file.

## [1.1.5]

### Added
- **Dedicated `Stream` Navigation Tab** (`Beranda | Stream | Antrean | Cari | Pustaka`) combining 100% legal, open, and self-hosted audiophile sources:
  - **Internet Archive Lossless FLAC (`FLAC Archive`)** — official `archive.org` public API prioritizing 16-bit & 24-bit Lossless FLAC albums with automatic MP3/OGG fallback.
  - **Global Open Radio (`Radio Browser` CC0 + Curated Hi-Res FLAC)** — 45,000+ Public Domain stations worldwide alongside curated Hi-Res Ogg-FLAC streams (Radio Calico 24/48, Radio Paradise, Czech Radio, RadioMast).
  - **Multi-Field Google Drive & Open Folder URL Streaming (`Server` Tab)** — dynamic numbered link fields (`1`, `2`, `3`...) with per-row `Paste`, remove `✕`, `+ Add Field`, and `+ From Clipboard` to merge & deduplicate multiple public Google Drive folders/files or open HTTP/WebDAV directories in parallel without filling phone storage.
  - **Native Jellyfin & OpenSubsonic / Navidrome Server Support** (`static=true` / `format=raw` untouched FLAC/WAV/ALAC/DSD streaming), plus **Custom Hi-Res URL** bookmarks.
  - **Full Online Stream Queue Support** — enqueue or "Play Next" any streaming track or album directly into the Queue (`Antrean`).
- **100% Honest Roon/UAPP-Style Real-Time Signal Path Telemetry:**
  - Exposed live C++ engine state getters (`isActuallyBitPerfect`, `isDspProcessingActive`, `isResamplingActive`, `isDownQuantizing`, `getActualOutputBitDepth`, `getActualOutputFormatCode`) so `Bit-Perfect` only illuminates when truly running bit-exact USB Direct (`usbdevfs`) with bypassed DSP and native sample-rate lock (honestly reporting `AAudio Float`, `64-Bit DSP`, `64-Bit Sinc`, or `64-Bit Dither` otherwise).

### Improved
- **Borderless Flagship UI/UX Overhaul (All Screens):**
  - **Track List & Search:** Replaced stroked/boxed `FLAC` format pills and redundant `"Lokal"` tags with clean inline typographic metadata (`Artist · FLAC 96/24` in subtle burnished gold for Hi-Res/DSD, neutral `· FLAC` for CD lossless), crisp `ic_more_vert` overflow icons, tabular monospace durations, and ~35% wider song titles.
  - **Now Playing:** Borderless artwork-first layout with responsive 1:1 cover + Apple Music-style Play/Pause spring scale motion, inline Roon-style signal path indicator dot + tappable strip, monochrome high-contrast controls & scrubber, borderless frosted lyrics overlay, and a unified 4-column borderless bottom utility bar (`Volume | EQ | Repeat | Queue`).
  - **Home, Queue & Docked Bottom Bar:** Compact 2-column Obsidian Gold quick tiles (`Liked Songs` with live count + `Stream`), bottom-scrim Hero Card, borderless empty Playlists state, gear Settings icons, `+ Add to queue` moved into the Queue header, tonal dark Queue Now Playing row, flat Queue groups with rounded thumbnails, slim borderless Mini Player, and a stable 5-tab docked Bottom Navigation bar.
  - **Stream Tab & Settings:** Borderless search bar, station cards, server status card, clean unobstructed album artwork tiles, grouped borderless tonal cards across `SettingsActivity` and `VolumeSettingsActivity` with trimmed concise copy and full Indonesian/English parity, plus borderless Audio Output Signal Path bottom sheet.
- **Zero-Quality-Loss Streaming Data Saver & Fast Progressive Playback:**
  - Upgraded `ChunkedHttpMediaDataSource` with 32 KB instant startup probe, 0-KB disk-mirror read-back on seeks/replays, pause-aware lazy prefetch, metered-aware chunk sizing, 90 MB complete-file cache cap (inside the 300 MB LRU cache), Gzip compression, 5-minute in-memory folder listing cache, and `<15 ms` abort on track switch.
  - Upgraded `NativeLosslessDecoder::openStreamFd` with a 128 KB seekable header probe buffer so progressive FLAC, WAV, and MP3 streams start Bit-Perfect playback in `<1s` while tee-caching to disk.

### Fixed
- **Full USB DAC Driver Overhaul (UAC 1.0 & UAC 2.0) & AAudio Crackle Fix:**
  - Fixed silent DACs (`KT02H20`), robotic distortion, and intermittent crackling (`Realtek` / MediaTek `AudioOut_D`) via active USB configuration filtering, full UAC1/UAC2 topology parsing & Feature Unit unmuting, 2-stage UAC2 `RANGE` queries, `QUIRK_FLAG_SET_IFACE_FIRST` clock ordering + `GET_CUR` verification, generation-stamped URB ring with monotonic wall-clock reap deadline & full drain, flat-0dB EQ bypass, and full-write `writeAllToAAudioLocked()` with `AAUDIO_FORMAT_PCM_FLOAT` + `>= 200 ms` buffer capacity.
- **Google Drive & Open Folder Timeline Seeking + Server Vertical Scrolling:**
  - Fixed `AudioEngine::seek()` clamping seeks to `0 ms` when stream metadata starts with `durationMs == 0`, added `AudioServer_updateDuration()`, routed seekable remote files through HTTP Range `ChunkedHttpMediaDataSource`, and wrapped `layoutStreamServerPanel` in a `NestedScrollView`.
- **USB DAC Live Radio White-Noise / Static Fix:** Serialized USB DAC format transitions with `usbRenderMutex`, enforced strict 2-channel stereo alignment for mono radio streams, added pre-buffering + jitter buffer, and fed clean digital silence during brief network underruns.
- **Accurate Audio Format Detection Across All Codecs (fixes `.m4a` misread as `ALAC`):**
  - Replaced raw ASCII substring matching in `MediaRepository` with an ISO BMFF / MP4 box walker (`moov → trak → mdia → minf → stbl → stsd`) + `MediaExtractor` codec MIME inspection + binary magic-byte header parsing, plus an automatic one-time SQLite format repair pass on library load.

## [1.1.0]

### Added
- **Hi-Res Lossless Bit-Perfect Streaming (`Radio FLAC`, `OpenSubsonic / Navidrome / Jellyfin`, `Custom URL`):**
  - Added native C++20 sequential pipe streaming support (`NativeLosslessDecoder::openStreamFd` using `dr_flac` / `dr_wav` / `dr_mp3`) so live **Ogg-FLAC & raw FLAC** streams decode directly into bit-exact 32-bit PCM for USB DAC Exclusive and AAudio Direct HAL with automatic sample-rate/bit-depth lock and seamless Ogg track-boundary reconnection.
  - Built-in curated, verified **Hi-Res & CD Lossless FLAC Radio** stations (Radio Calico 24-bit/48kHz FLAC, Radio Paradise Main/Mellow/Rock/Global FLAC with live metadata updates, Czech Radio Jazz/D-dur/Vltava FLAC, Sector Progressive FLAC, RadioMast Reference FLAC).
  - Added **OpenSubsonic / Navidrome / Jellyfin** server client (`format=raw` untouched Hi-Res FLAC 24-bit/192kHz, WAV, ALAC, and DSD streaming) with rotating local cache for frame-accurate seeking and zero dropouts, plus **Custom Hi-Res Stream URL** bookmarks.
  - Added **Hi-Res Streaming** quick-access banner on Home and dedicated Streaming screen with full bilingual (EN/ID) and 3-palette theme parity.

### Fixed
- **Clipped Button & Card Press Ripple Animations:** Replaced unclipped rectangular `selectableItemBackground` and unbounded `selectableItemBackgroundBorderless` touch ripples on rounded pills, circular buttons (Home Hero Play/Shuffle, Liked Songs, Mini Player, Now Playing, Settings, Equalizer, Volume, and item menu icons), and rounded cards with shape-masked `<ripple>` drawables (`ripple_pill`, `ripple_circle`, `ripple_card_*`) so press feedback stays strictly inside each button's shape.

## [1.0.1]

### Added
- **Dynamic About Section & Open-Source Licenses Dialog** in Settings, displaying the active app version automatically along with third-party audio decoder licenses.
- **First-Launch Scan Folder Popup** to guide new users to pick their music folders on initial launch.

### Changed
- Removed `keystore.properties.example` and release signing snippet from `README.md`.

## [1.0.0]

### Added
- Initial standalone C++20 NDK bit-perfect Hi-Res audio player release (`com.hiresia.audioplayer`) supporting Direct USB DAC (UAC1/UAC2), AAudio Exclusive HAL, native FLAC/WAV/ALAC/WavPack/TTA/DSD/Vorbis/MP3 decoding, 64-bit 10-band Parametric EQ + AutoEQ import, Crossfeed, ReplayGain, SQLite library, and Live Lyrics via LRCLIB.
- **Obsidian Gold (Dark) Palette** as the default first-install theme, featuring a soft luminous ambient background (`bg_obsidian_ambient`), obsidian-gold Hero Mix card, coral-pink Liked Songs banner, Champagne Gold (`#F3EAC3`) accents, mint-green format badges (`#2ED89A`), and matching default cover art (`cover_obsidian_wave`).
- **Bilingual UI (English & Bahasa Indonesia)** with **English** set as the default first-install language and instant in-app switching via *Settings → App Language*.
- **Support & Feedback section in Settings** with direct access to the *Report Bug & Feedback* form and *Support Developer* link.
- **New Hiresia Launcher Icon** across adaptive (`anydpi-v26`) and legacy (`mdpi`–`xxxhdpi`) mipmaps.

### Improved
- **UI/UX Performance Optimization (zero changes to C++ audio engine):**
  - Eliminated Play/Pause tap lag by offloading foreground notification & widget IPC updates to a background thread, removing 30 Hz JNI volume-label polling from the UI loop, and stopping idle state emissions while paused.
  - Eliminated freeze when opening the **Queue** tab during playback via smart adapter diffing, 25-track initial batch rendering with on-demand expansion, disabled redundant item animators, and 120–128 px Glide thumbnail decoding.
  - Accelerated tab switching and **Library** scrolling by preserving `RecyclerView` `LayoutManager`/adapter state, caching `onResume()` theme/language checks, and restricting marquee animation to the active track.
- **USB DAC Stability & Audio Pipeline Self-Healing:**
  - Hardened UAC1/UAC2 URB handling, kernel driver handback on close, debounced detach verification, automatic AAudio stream rebuild on disconnect, unified pipeline reload on route transitions, and playback wake lock.

### Changed
- Cleaned repository documentation, comments, and leftover local files for public GitHub readiness.

