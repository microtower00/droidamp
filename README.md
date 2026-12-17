# DroidAmp

A strictly offline, mobile-first Android local music player inspired by late-1990s Winamp hardware skeuomorphism, architected for Winamp file interoperability and future `.wsz` skin support.

## Core Principles

- **Strictly Offline**: Zero `INTERNET`, `ACCESS_NETWORK_STATE`, or `RECORD_AUDIO` permissions. No analytics, no telemetry, no cloud services.
- **Pure In-App Winamp Aesthetic**: Late-1990s beveled gunmetal chassis, pitch-black recessed VFD wells, phosphor green readouts, yellow→orange→red spectrum & EQ bars, and 7-segment clock. Zero album art inside the app — embedded/folder artwork is exposed only to Android system media surfaces (lockscreen, notification shade, Bluetooth/Android Auto).
- **Skin-Ready Architecture (`DroidAmpSkin`)**: Every UI element consumes abstract `DroidAmpSkin` tokens and optional sprite slots so future `.wsz` Winamp 2.x skins plug in cleanly.

## Implemented Features (Milestones 1–7)

### Hardware Rack & UX (Milestone 1)
- **Main Deck**: Recessed VFD visualizer (60fps spectrum analyzer / oscilloscope / off), 7-segment elapsed/remaining clock, scrolling marquee, bitrate/sample-rate/channel telemetry, independent Volume (`0..255`) and Balance (`-127..+127`) sliders, transport deck, Shuffle, and Repeat.
- **10-Band Graphic EQ (`60Hz`–`16kHz`)**: Horizontal curve drawing across bands, isolated `PREAMP` column, live VFD dB readout on drag, `ON` / `AUTO` toggles, scrollable 18-preset `PRESETS` menu, and a non-interactive bezel buffer above the peeking Playlist sheet.
- **Full-Screen Playlist & Library Sheet**: Remembers last active mode (`PLAYLIST` vs. `LIBRARY`), `⏏` Eject jumps straight to `LIBRARY`, select-first track safety in `LIBRARY → FOLDERS`, drag-to-reorder, Jump-to-Track, and gesture-bar clearance (`navigationBarsPadding()` + bottom lip).

### Media3 Audio Service & Custom DSP (Milestone 2)
- AndroidX Media3 `ExoPlayer` + foreground `MediaSessionService` (`DroidAmpPlaybackService`) with lockscreen/notification artwork and Bluetooth AVRCP metadata.
- Custom in-process PCM `AudioProcessor` pipeline:
  - **ReplayGain** (ID3 `TXXX`/`TXX`, Vorbis, MP4, LAME, RFC 7845 `R128_*` + peak clipping protection)
  - **10-Band RBJ Biquad Peaking EQ + Preamp** (±12 dB)
  - **Independent Logarithmic Volume (`0..255`)** resetting to `204` (~80%) only on fresh cold launch when stopped + **Stereo Balance (`-127..+127`)**
  - **Gapless Playback** (on by default) & **Crossfade** (`0..12s`, off by default)
  - **Lock-Free SPSC Ring Buffer & Radix-2 FFT** feeding the 60fps VFD visualizer without `RECORD_AUDIO`

### Local Storage Backends (Milestone 3)
- Storage-agnostic `MusicSourceRepository` defaulting to **SAF** (`ACTION_OPEN_DOCUMENT_TREE` + `DocumentFile` + persisted URI permissions) with an optional **MediaStore** backend (`SwitchingMusicSourceRepository`).
- Offline metadata extraction (`AudioMetadataExtractor`) and first-run retro VFD onboarding flow.

### Winamp Interoperability Engines (Milestone 4)
- Pure Kotlin parsers and serializers with round-trip tests for:
  - `.eqf` (299-byte preset) & `winamp.q1` (preset library)
  - `winamp.q2` (auto-load EQ rules) & 4-tier `AutoEqMatcher` wired to EQ `AUTO`
  - `winamp.ini` configuration snapshots
  - `.m3u`, `.m3u8`, and `.pls` playlists (with relative/Windows path normalization and live `[LIST] → SAVE .M3U8` export)
- 18 classic built-in Winamp EQ presets.

### Augmented `.wsz` Skin Engine (Milestone 5)
- Universal `.wsz` archive parser (`WszArchiveParser`, `WszSkinLoader`, `ViscolorParser`, `PleditParser`) supporting Legacy 1999 Winamp 2.x `.wsz` skins (Smart Vector-Chrome default + optional Classic BMP Sprites mode) and Augmented `.wsz` containers (`droidamp.json` + alpha-PNG `sprites/` + dual-state drawer header), plus `tools/wsz-augment/` CLI converter.
- `WszContrastGuard` legibility protection, safe-boot skin recovery dialogs, `DroidAmpFileSniffer` format detection, and 2 built-in Augmented showcase skins (`amber_hifi_rack.wsz`, `cyber_ice_99.wsz`) alongside `DroidAmp Classic`.

### Settings UI, Winamp Migration & UX Polish (Milestone 6)
- Skin-aware beveled Settings rack (`SettingsScreen`, 2-column `SkinBrowserScreen`, `ManageFoldersScreen`, `EqPresetsSettingsScreen`, `WinampMigrationScreen`, `AboutDroidAmpScreen`) with `[OG]` badges and dual entry points.
- Full `.ini`, `.q1`, `.q2`, and `.eqf` import/export migration with preview dialogs, Music Source switching (`All Device Music` vs. `Selected Folders`) backed by `LibraryMetadataCache`, Hardware Volume Key sync (`SystemAudioBridge`), 3-way Track Transition (`Standard` / `Gapless` / `Crossfade`), and portrait orientation lock.
- 1-click on-deck EQ `PRESETS` menu with inline preset naming, double-tap resets (`0 dB` EQ bands/preamp, `CTR` balance), deterministic queue-order shuffle, revertible `Low Latency` Audio Buffer toggle, and multi-select queue reorder grip.

### Audiophile DSP Engine, Hardware Motion & Performance Suite (Milestone 7)
- **32-Bit Float Audiophile DSP Pipeline**: `FloatPipelineNormalizerProcessor` float headroom, 24-band DF2T Parametric EQ (`ParametricEqProcessor`) with Vicanek Nyquist de-cramping and AutoEQ `.txt` import/export, BS2B headphone crossfeed (`Subtle` / `Chu Moy` / `Jan Meier` / `Custom`), EBU R128 loudness scanner (`EbuR128TrackScanner`), 2.5 ms soft-knee lookahead limiter (`SoftKneeLimiterProcessor`), TPDF / noise-shaped dither (`OutputDitherProcessor`), 4× polyphase True-Peak VU + sticky `CLIP` indicator (`TruePeakDetector`), Android 14+ USB DAC native/bit-perfect routing (`UsbDacAudioRouter`), and live Signal Path Inspector (`SignalPathInspectorPopup`).
- **Solid-State Motion, Haptics & Multi-Touch Deck**: Critically damped `DroidAmpMotion` springs, leaf-spring micro-switches, phosphor LED ignite/afterglow, tactile haptics (`DroidAmpHaptics`), `PointerEventPass.Initial` 2-finger deck `FWD`/`BWD` swipe & double-tap Play/Pause gestures (`DeckMultiTouchGesture`), and zero-stretch scroll stops.
- **UX Polish & Performance Suite**: Accordion Settings with inline `.wsz` skin picker, restored continuous VFD marquee/visualizer animations, stabilized queue drag anchor & drop settle, and whole-app performance/power gains tracked in [BENCHMARKS.md](BENCHMARKS.md).

## Roadmap

- [x] **Milestone 1**: `DroidAmpSkin` contract, shared domain contracts, skeuomorphic hardware rack UI
- [x] **Milestone 2**: Media3 `MediaSessionService`, inline PCM DSP pipeline, lock-free FFT
- [x] **Milestone 3**: SAF (default) & MediaStore storage backends, live library/playlist wiring
- [x] **Milestone 4**: Pure Kotlin Winamp format codecs (`.eqf`, `winamp.q1`/`q2`, `winamp.ini`, `.m3u`/`.m3u8`/`.pls`) & `AUTO` EQ
- [x] **Milestone 5**: `.wsz` Winamp 2.x skin archive parser, sprite slicer & Augmented `.wsz` skin engine
- [x] **Milestone 6**: Dedicated Settings UI (folder management, Music Source & Volume Sync, DSP controls, Winamp import/export migration, `.wsz` skin browser & UX polish)
- [x] **Milestone 7**: Audiophile 32-bit float DSP engine, USB DAC native/bit-perfect routing, Signal Path Inspector, solid-state motion/haptics, 2-finger deck gestures & whole-app performance optimizations

## Build, Test & Install

```bash
# Run JVM unit tests (272 tests across 57 suites)
./gradlew testDebugUnitTest

# Build debug APK
./gradlew assembleDebug

# Install on a connected Android device via USB
adb install -r app/build/outputs/apk/debug/app-debug.apk

# Run Android instrumented E2E suites (243 tests across Tiers 1–4)
./gradlew connectedDebugAndroidTest
```

## Versioning & Releases

DroidAmp follows **Semantic Versioning 2.0.0** (`vMAJOR.MINOR.PATCH[-alpha.N|-beta.N|-rc.N]`) paired with a strictly monotonic Android `versionCode` in [`app/build.gradle.kts`](app/build.gradle.kts) (see [ADR-025](DECISIONS.md)).

- **Current Release**: `v0.2.0` (`versionCode = 4`) — signed R8-minified APK built locally and staged for [GitHub Releases](https://github.com/microtower00/droidamp/releases) and **F-Droid Reproducible Builds** (GitHub Release push & F-Droid Merge Request pending; see [FDROID.md](FDROID.md) and [FDROID_HANDOFF.md](FDROID_HANDOFF.md)).
- **Pre-releases (`alpha` / `beta` / `rc`)**: Published under [GitHub Releases](https://github.com/microtower00/droidamp/releases) with a sideloadable APK attached.
- **v0.2.0 Highlights**: Minimal native lockscreen/notification media controls with seekbar & cold `onPlaybackResumption`, `"Open With"` (`ACTION_VIEW`) support for audio, `.m3u`/`.m3u8`/`.pls`, `.wsz`, and `.eqf`, persistent queue & playback position across process death, 5-second `[UNDO]` protection banner, selective offline backup rules, offline crash/diagnostic export, TalkBack polish, and Gunmetal Rack + Phosphor VFD custom vector app icon.
- **Verification**: 272 JVM unit tests across 57 suites passed (`testDebugUnitTest`), `./tools/run_benchmarks.sh` passed (30/30 budgets), `lintRelease` clean (0 errors), offline debug/release merged manifest audit passed, deterministic unsigned F-Droid APK payload parity verified against the signed release APK (215 ZIP entries, 0 diffs), and 243 Android instrumentation tests compiled cleanly across Tiers 1–4 (`compileDebugAndroidTestKotlin`; live Pixel/AVD run pending).

## Documentation

- [DESIGN.md](DESIGN.md) — Product, UX, visual, and technical architecture specification
- [DECISIONS.md](DECISIONS.md) — Architectural & UX Decision Log (ADR-001 through ADR-029)
- [SETTINGS_ROADMAP.md](SETTINGS_ROADMAP.md) — Milestone 6 Settings roadmap (Classic Winamp 1:1 ↔ Mobile-Optimized)
- [MOTION_ROADMAP.md](MOTION_ROADMAP.md) — Hardware motion language, Motion Lab Quick Wins & deeper craft motion roadmap
- [BENCHMARKS.md](BENCHMARKS.md) — Permanent performance & power benchmark budgets and measured optimization gains
- [WORKFLOW.md](WORKFLOW.md) — Agentic development workflow & verification playbook
- [RETROSPECTIVE_M2_M4.md](RETROSPECTIVE_M2_M4.md) — Milestones 2–4 build & verification retrospective
- [FDROID.md](FDROID.md) — F-Droid submission metadata & checklist
- [FDROID_HANDOFF.md](FDROID_HANDOFF.md) — `v0.2.0` release push, signing & F-Droid Merge Request handoff steps

## License

DroidAmp is free software licensed under the **GNU General Public License v3.0 or later** ([GPL-3.0-or-later](LICENSE)).
