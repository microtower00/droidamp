# DroidAmp — Motion Language & Kinetic Roadmap

> **Motion Identity**: *"1999 Solid-State Hi-Fi Mechanism"* — brushed gunmetal/aluminum hardware panels, sharp 3D pixel bevels, leaf-spring micro-switches, and pitch-black vacuum fluorescent display (VFD) wells. Motion reinforces physical hardware mass and electrical excitation rather than modern elastic OS rubberiness.

---

## 1. Three Physical Material Laws & Anti-Patterns

| Material | Surfaces in DroidAmp | Physical Behavior | Compose Tuning Rule |
| :--- | :--- | :--- | :--- |
| **Machined Aluminum & Rail Detents** | Stereo-Tower pan, EQ fader bank, `VOL`/`BAL` sliders, Queue slot reordering | Heavy, grease-damped rail travel; stops dead at mechanical stops with zero wobble. | **Critically damped / near-critical springs** (`dampingRatio = 0.88f–1.0f`, `stiffness = 520f–1350f`). |
| **Leaf-Spring Micro-Switches** | `BeveledIconButton`, `BeveledLedToggleButton`, `BeveledButton`, `SettingsGearButton` | Crisp snap-down actuation (`≤20ms`), instant mechanical rebound (`65–90ms`), paired with dry haptic click. | `tween(20ms)` depress → `SwitchReturnSpring(0.92f, 1600f)` release via `graphicsLayer`. |
| **VFD Phosphor & Discrete LEDs** | `PhosphorLedIndicator`, `MONO`/`STEREO`, `EqResponseSplineCanvas`, `VfdVisualizerCanvas`, marquee & banners | **Asymmetric excitation**: electrical phosphor strike is near-instant (`25–40ms`), while phosphor cooling leaves a crisp afterglow (`180–280ms`). | `LinearOutSlowInEasing` (`35ms`) ignite; `VfdPhosphorDecayEasing(0.22f, 1f, 0.36f, 1f)` (`220–260ms`) decay. |

### Non-Negotiable Anti-Patterns
- **Zero bubbly Material bounce**: No `DampingRatioMediumBouncy`, no `DampingRatioLowBouncy` on panels, and `indication = null` ripples stay suppressed.
- **Zero layout-shift animations**: Fixed heights mandated by `ADR-023` (`42.dp` Queue rows in [PlaylistEditorView.kt](app/src/main/java/com/droidamp/player/ui/sheet/PlaylistEditorView.kt), `32.dp` Library breadcrumb/feedback well in [LibraryBrowserView.kt](app/src/main/java/com/droidamp/player/ui/sheet/LibraryBrowserView.kt)) stay immutable.
- **Zero sprite sub-pixel shimmer**: Never animate fractional `scaleX`/`scaleY` on nearest-neighbor `.wsz` `ImageBitmap` slots (`FilterQuality.None`).

---

## 2. Shared Motion Token Set (`DroidAmpMotion`)

Defined in [DroidAmpMotion.kt](app/src/main/java/com/droidamp/player/ui/components/DroidAmpMotion.kt):

- **Springs**: `RackPanSpring (0.94f, 520f)`, `DetentSnapSpring (0.88f, 1100f)`, `EqBankMorphSpring (0.95f, 680f)`, `EqSolenoidResetSpring (0.88f, 1050f)`, `SwitchReturnSpring (0.92f, 1600f)`, `QueueReflowSpring (0.92f, 780f)`, `EqShutterSpring (0.96f, 620f)`, `MicroBarShowSpring (0.95f, 820f)`, `MicroBarHideSpring (0.95f, 900f)`, `SettingsOverlaySpring (0.94f, 700f)`.
- **Easings & Phosphor Specs**: `VfdPhosphorDecayEasing`, `MechanicalShutterEasing`, `LedIgniteSpec (35ms)`, `LedAfterglowSpec (260ms)`, `VfdBannerInSpec (120ms)`, `VfdBannerOutSpec (100ms)`, `EqStaggerMsPerBand = 12L`.

---

## 3. Phase 1 — Motion Lab Quick Wins (`[M1]`–`[M5]`)

Implemented on branch `feat/motion-design-lab` and individually switchable at runtime via **`Settings → [DEV] Motion Lab`** ([MotionLabScreen.kt](app/src/main/java/com/droidamp/player/ui/settings/MotionLabScreen.kt), persisted in [AppPreferencesStore.kt](app/src/main/java/com/droidamp/player/storage/AppPreferencesStore.kt)):

| ID | Quick Win | Target Files | Behavior Summary | Status |
| :--- | :--- | :--- | :--- | :--- |
| **`M1`** | **Queue Reorder Reflow & Pickup Lift** | [PlaylistEditorView.kt](app/src/main/java/com/droidamp/player/ui/sheet/PlaylistEditorView.kt) | `Modifier.animateItem` reflow (`placementSpec = null` while dragging/settling), pickup scale/elevation + `1.dp` `phosphorPrimary` rails, drop settle `Animatable`, `90ms` LCD selection fade, `expandHorizontally` `▲`/`▼` reveal inside `42.dp` rows. | **In Motion Lab** |
| **`M2`** | **Velocity Rack Pan & Shutter Sync** | [DroidAmpRackScreen.kt](app/src/main/java/com/droidamp/player/ui/rack/DroidAmpRackScreen.kt), [PlaylistLibrarySheet.kt](app/src/main/java/com/droidamp/player/ui/sheet/PlaylistLibrarySheet.kt) | Screen-space drag `VelocityTracker` + `onPostFling` carryover into `RackPanSpring`, coordinated `EqShutterSpring`, pinned `snapTo(maxPanPx)` when expanded, synced micro-transport bar expand/shrink. | **In Motion Lab** |
| **`M3`** | **Settings `160.dp` Exit Detent Visuals & Recoil** | [DroidAmpRackScreen.kt](app/src/main/java/com/droidamp/player/ui/rack/DroidAmpRackScreen.kt), [PlaylistLibrarySheet.kt](app/src/main/java/com/droidamp/player/ui/sheet/PlaylistLibrarySheet.kt), [BevelPrimitives.kt](app/src/main/java/com/droidamp/player/ui/components/BevelPrimitives.kt) | Center-outward `2.dp` `ledAmber` tension hairline under drawer titlebar, crossing `160.dp` triggers `bumpFlash` + `1.5.dp` bezel flash + `3.dp` mechanical latch impulse + `90ms` title flip, plus `DetentSnapSpring` recoil on early cancel. | **In Motion Lab** |
| **`M4`** | **Library & Settings Spatial Transitions** | [LibraryBrowserView.kt](app/src/main/java/com/droidamp/player/ui/sheet/LibraryBrowserView.kt), [SettingsHostScreen.kt](app/src/main/java/com/droidamp/player/ui/settings/SettingsHostScreen.kt), [SettingsScreen.kt](app/src/main/java/com/droidamp/player/ui/settings/SettingsScreen.kt), [PlaylistLibrarySheet.kt](app/src/main/java/com/droidamp/player/ui/sheet/PlaylistLibrarySheet.kt) | Directional iPod-depth horizontal slide (`AnimatedContent`) + contextual selection bar reveal, Settings sub-route push/pop slide, `-12%` `HorizontalPager` parallax under Settings overlay, animated conditional Settings slots. | **In Motion Lab** |
| **`M5`** | **Tactile Leaf Keys & Phosphor LED Afterglow** | [BevelPrimitives.kt](app/src/main/java/com/droidamp/player/ui/components/BevelPrimitives.kt), [MainDeckPanel.kt](app/src/main/java/com/droidamp/player/ui/deck/MainDeckPanel.kt), [PlaylistMicroTransportBar.kt](app/src/main/java/com/droidamp/player/ui/sheet/PlaylistMicroTransportBar.kt), [EqualizerPanel.kt](app/src/main/java/com/droidamp/player/ui/eq/EqualizerPanel.kt), [SkinBrowserScreen.kt](app/src/main/java/com/droidamp/player/ui/settings/SkinBrowserScreen.kt) | Shared `PhosphorLedIndicator` (`35ms` ignite / `260ms` cooling tail), draw-phase `graphicsLayer` `20ms` key sink + `SwitchReturnSpring` rebound replacing layout `offset`, `MONO`/`STEREO` phosphor glow, crisp press haptics on transport & toggles. | **In Motion Lab** |

---

## 4. Phase 2 — Deeper Craft Motion Roadmap (`[D1]`–`[D4]`)

Once Motion Lab quick wins are tested and locked in, the following `P2` capabilities remain prioritized for subsequent milestones:

### `D1` — Equalizer Band Morphing, Phosphor Spline Trace & Shutter Chrome ([EqualizerPanel.kt](app/src/main/java/com/droidamp/player/ui/eq/EqualizerPanel.kt), [BevelPrimitives.kt](app/src/main/java/com/droidamp/player/ui/components/BevelPrimitives.kt))
1. **Motorized EQ Bank Morph (`EqBankMorphSpring` / `EqSolenoidResetSpring`)**:
   - Maintain draw-phase `visualBands: List<Animatable<Float, ...>>` and `visualPreamp: Animatable<Float, ...>` read **only inside `Canvas`** (zero recompositions during 120Hz motion).
   - **1:1 Direct Touch Guarantee**: `isDirectTouch == true` uses `snapTo` for `0ms` finger curve-drawing latency.
   - **Preset Switch / `AUTO` Match**: Cascade bands sequentially (`12ms * bandIndex`, `108ms` sweep across `60Hz..16kHz`) via `EqBankMorphSpring`.
   - **Flat Reset (`all bands == 0f && preamp == 0f`)**: Simultaneous `0ms`-stagger `EqSolenoidResetSpring` solenoid snap.
2. **Spline Area Fill & Bypass Decay (`EqResponseSplineCanvas`)**:
   - Pre-allocate `strokePath` and `fillPath` once (`remember { Path() }`, `.reset()` per frame); render `skin.vfd.eqCurveFill` (`alpha = 0.34f * activeFactor`) plus a `4.5f` phosphor aura under the `2f` primary trace, animating `activeFactor` asymmetrically (`35ms` on / `240ms` off).
3. **Double-Tap `0 dB` Spring & Phosphor Spark**:
   - Keep DSP update instant (`0ms`), glide the visual slider thumb to `0f` with `DetentSnapSpring (~115ms)`, fire `TextHandleMove`, and decay a `2.dp` `phosphorBright` tick across the `0 dB` hairline (`220ms`).
4. **`PREAMP` Bulkhead Edge-Stop Resonance & Headroom Tint**:
   - When a continuous leftward EQ curve draw clamps at `bandIdx == 0`, flash the `2.dp × 14.dp` divider bars (`divider → ledAmber`, `180ms`) with a single `TextHandleMove` tick; dynamically shift `+12` / `0 dB` scale marks toward `ledAmber` when `preampDb > +6.0 dB`.
5. **Inline Preset VFD Strip & Popup Shutters**:
   - Animate inline `PRESET NAME` / `OVERWRITE` prompt swaps inside the fixed `28.dp` row via `AnimatedContent` + `SizeTransform(clip = true)`.
   - Add a `100ms` vertical aperture shutter (`scaleY = 0.86f..1f`, `spring(0.94f, 1200f)`) anchored to the opening control on `EqPresetsContextualPopup` (top-end) and `RetroMicroMenuPopup` (bottom-center).

### `D2` — Coordinated 3-Stage Enqueue `+N` Rack Shockwave ([PlaylistLibrarySheet.kt](app/src/main/java/com/droidamp/player/ui/sheet/PlaylistLibrarySheet.kt), [LibraryBrowserView.kt](app/src/main/java/com/droidamp/player/ui/sheet/LibraryBrowserView.kt))
1. **Row `[Q×N]` Badge Pop**: `badgeScale = Animatable(1.24f) → 1f` (`spring(0.84f, 1100f)`) in `graphicsLayer` when `inQueueCount` increments.
2. **Fixed `32.dp` Breadcrumb VFD Wipe**: `AnimatedContent` vertical slide on `isFeedback to breadcrumbText` inside `32.dp` well height (`ADR-023`).
3. **`[QUEUE (N)]` Bottom Tab Horizontal Shockwave & Odometer Tick**: On `queueFeedbackPulseCount` increment, sweep a `3.dp` `phosphorBright` beam left-to-right across the tab (`480ms`, `drawWithContent`, `.wsz`-safe), flash the tab LED, and tick `(N)` via `AnimatedContent`.

### `D3` — Main Deck VFD Transient Banner & Balance Center Detent ([MainDeckPanel.kt](app/src/main/java/com/droidamp/player/ui/deck/MainDeckPanel.kt), [HardwareSliders.kt](app/src/main/java/com/droidamp/player/ui/components/HardwareSliders.kt))
1. **Marquee Override Transition**: Wrap `transientMarqueeOverride != null` in `AnimatedContent` using `VfdBannerInSpec (120ms)` / `VfdBannerOutSpec (100ms)` while streaming live values (`VOLUME: 84%`, `SEEK TO: ...`) at `0ms` in place.
2. **Balance Center Detent Glide & Pulse**: Trigger `TextHandleMove` when dragging enters `-8..8` center deadzone; glide thumb to `0.5f` via `DetentSnapSpring` on double-tap reset and flash the center tick (`phosphorBright`, `220ms`).

### `D4` — Proposed 2-Finger Deck Gestures: Kinetic Feedback Spec ([SETTINGS_ROADMAP.md](SETTINGS_ROADMAP.md) §5, [MainDeckPanel.kt](app/src/main/java/com/droidamp/player/ui/deck/MainDeckPanel.kt))
Attach a non-blocking 2-pointer detector (`PointerEventPass.Initial` matching `changes.count { it.pressed } == 2` so single-finger `VOL`/`BAL`/Seekbar drags never conflict):

| Gesture | Phase | Kinetic, VFD & Haptic Behavior |
| :--- | :--- | :--- |
| **2-Finger Swipe (`FWD` / `BWD`)** | Pre-Threshold (`0..48.dp`) | Resisted chassis nudge (`dx * 0.14f`, clamped `±10.dp`), `2.dp` phosphor charge bar on VFD well edge, and `">> NEXT TRACK"` / `"<< PREV TRACK"` in `transientMarqueeOverride`. |
| **2-Finger Swipe (`FWD` / `BWD`)** | Commit (`≥48.dp` / fling) | `LongPress` haptic, `90ms` virtual key press echo on `NEXT`/`PREV`, `DetentSnapSpring` return to `0f`, lateral slide-in on new `defaultMarquee`. |
| **2-Finger Double-Tap** | Actuation (Play / Pause) | `LongPress` haptic, `1.dp` `phosphorBright` VFD perimeter flash (`220ms`), `VfdStatusGlyph` pop (`1.0 → 1.28 → 1.0`), `75ms` virtual key echo on `PLAY`/`PAUSE`, and `550ms` VFD banner flash. |

---

## 5. Performance & Reduced-Motion Guardrails

1. **Draw-Phase State Isolation**: Every continuous `Animatable` (`settingsPullRawAnim`, `bumpFlash`, `detentBumpY`, `keyTravel`, and future `visualBands` / `shockwave`) is read inside `Canvas`, `drawBehind`, `drawWithContent`, or `graphicsLayer { ... }`—never forcing container recompositions at 60–120fps.
2. **Pre-Allocated Geometry**: Reuse `Path()` objects with `.reset()` inside 120Hz canvases.
3. **Drag vs. `animateItem()` Mutex**: Keep `placementSpec = null` while `isDragging || isSettling` in `PlaylistEditorView` so `LazyColumn` placement springs never fight direct thumb `translationY`.
4. **Reduced-Motion Contract (`Settings.Global.ANIMATOR_DURATION_SCALE == 0f`)**:
   - Observed live via `rememberReducedMotionEnabled()` (`LocalMotionLab.current.reducedMotion`).
   - **Keep 100% live**: 60–120fps FFT/oscilloscope telemetry (has explicit `OFF` mode), `SevenSegmentClock`, 1:1 finger tracking, EQ curve draw, Queue drag reorder, legibility hold timeouts (`850ms`, `2000ms`), and hardware haptics (governed by `hapticFeedbackEnabled`).
   - **Disable / Snap immediately**: panel slides, fade/expand transitions, continuous scrolling marquees (`ScrollingMarqueeText`, `PingPongSelectableTrackTitle` fall back to static `TextOverflow.Ellipsis`), LED afterglow tails, and spring settle tails.
