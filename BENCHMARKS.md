# DroidAmp Performance & Power Benchmarks

Permanent benchmark suite and regression budgets for tracking UI fluidity, audio render-thread headroom, background wakeups, flash I/O, and memory allocations.

---

## Measured Optimization Gains (`3d1693a` Baseline → `cf090a6` Optimized)

Measured back-to-back on the same host JVM (`OpenJDK 21.0.10`, median of 7 warmed rounds via `./tools/run_benchmarks.sh`).

### 1. Power, Wakeups & Visibility Gating

| Metric ID | Before (`3d1693a`) | After (`cf090a6`) | Improvement | Budget |
|---|---:|---:|---:|---:|
| `power.bg_idle_wakeups_10s` | `1,350` wakeups/10s | `0` wakeups/10s | **-100%** (eliminated) | `<= 0` |
| `power.bg_crossfade_wakeups_10s` | `1,350` wakeups/10s | `6` wakeups/10s | **-99.6%** (225× fewer) | `<= 10` |
| `power.deck_hidden_vis_polls_5s` | `625` polls/5s | `0` polls/5s | **-100%** (eliminated) | `<= 0` |
| `power.fg_vis_polls_1s` | `125` polls/s (`8 ms`) | `62` polls/s (`16 ms`) | **-50.4%** | `<= 65` |

### 2. Audio Render Thread DSP (1024-frame stereo buffer @ 44.1 kHz; RT deadline = `23,220 µs`)

| Metric ID | Before (`3d1693a`) | After (`cf090a6`) | Alloc/op | Improvement | Budget |
|---|---:|---:|---:|---:|---:|
| `dsp.true_peak_fast_path_us` | `89.99 µs/buf` | `3.85 µs/buf` | `0 B` | **23.4× faster** (-95.7%) | `<= 250 µs` (`0 B`) |
| `dsp.true_peak_full_4x_us` | `87.66 µs/buf` | `105.78 µs/buf` | `0 B` | Lock-free audio loop | `<= 1,500 µs` (`0 B`) |
| `dsp.geq_10band_3active_us` | `39.51 µs/buf` | `41.72 µs/buf` | `0 B` | Packed active bands | `<= 1,000 µs` (`0 B`) |
| `dsp.peq_10band_6active_us` | `55.92 µs/buf` | `61.91 µs/buf` | `0 B` | Flat primitive arrays | `<= 1,500 µs` (`0 B`) |
| `dsp.full_audiophile_chain_us` | `228.80 µs/buf` | `165.26 µs/buf` | `0 B` | **-27.8%** (`0.71%` RT) | `<= 4,644 µs` (`20%` RT) |

### 3. Visualizer Frame Readout (Main/UI Poller)

| Metric ID | Before (`3d1693a`) | After (`cf090a6`) | Alloc/frame | Improvement | Budget |
|---|---:|---:|---:|---:|---:|
| `vis.read_spectrum_us` | `35.51 µs` | `27.60 µs` | `600 B` | **-22.3%** (cached bins) | `<= 500 µs` |
| `vis.read_oscilloscope_us` | `20.36 µs` | `1.89 µs` | `600 B → 408 B` | **10.8× faster** (-90.7%) | `<= 200 µs` |
| `vis.read_vu_true_peak_us` | `20.76 µs` | `0.34 µs` | `600 B → 112 B` | **61.1× faster** (-98.4%) | `<= 100 µs` |

### 4. Background EBU R128 Flash I/O, Throughput & UI Micro-Cost

| Metric ID | Before (`3d1693a`) | After (`cf090a6`) | Alloc Delta | Improvement | Budget |
|---|---:|---:|---:|---:|---:|
| `io.loudness_scan_100tracks_writes` | `100` writes | `7` writes | — | **-93.0%** (14.3× fewer) | `<= 7` |
| `io.loudness_scan_100tracks_kb` | `295.05 KB` | `25.48 KB` | — | **-91.4%** (11.6× less write amp) | `<= 100 KB` |
| `dsp.ebu_r128_3min_track_ms` | `887.53 ms` (`60.7 MB`) | `925.80 ms` (`92.9 KB`) | **-99.85% GC allocs** (`669×` less) | Steady throughput | `<= 2,000 ms` (`<= 512 KB`) |
| `ui.format_duration_10k_us` | `50,493.10 µs` (`1,712 B/op`) | `3,381.12 µs` (`144 B/op`) | **-91.6% allocs** | **14.9× faster** (-93.3%) | `<= 15,000 µs` (`<= 256 B/op`) |

---

## Measured Whole-App Optimization Gains (`478f42a` Baseline → `2df1383` Optimized, Cycles 4–6)

Measured on the same host JVM (`./tools/run_benchmarks.sh --update-baseline`, 30 tracked metrics) and on the local `medium_phone` Android 36 emulator (`EmulatorPerformanceGateTest` + `adb` telemetry).

### 5. Cold Start, Storage Cache & MediaStore Indexing (Cycles 4–5)

| Metric ID | Before (`478f42a`) | After (`2df1383`) | Alloc Delta | Improvement | Budget |
|---|---:|---:|---:|---:|---:|
| `startup.cold_cache_loads` | `2.00` loads | `1.00` load | — | **-50.0%** (deduped cold TSV load) | `<= 1.0` |
| `storage.cache_save_10k_ms` | `12.56 ms` (`13.54 MB`) | `7.40 ms` (`6.44 MB`) | **-52.4%** | **1.70× faster** (-41.1%) | `<= 30.0 ms` |
| `storage.cache_load_10k_ms` | `12.43 ms` (`12.43 MB`) | `6.76 ms` (`5.22 MB`) | **-58.0%** | **1.84× faster** (-45.6%) | `<= 25.0 ms` |
| `storage.ms_tree_10k_ms` | `21.27 ms` (`18.66 MB`) | `10.69 ms` (`6.71 MB`) | **-64.1%** | **1.99× faster** (-49.7%) | `<= 45.0 ms` |
| `storage.ms_pl_resolve_500_ms` | `547.70 ms` (`516.90 MB`) | `46.28 ms` (`14.81 MB`) | **-97.1%** (`34.9×` less) | **11.8× faster** (-91.6%) | `<= 250.0 ms` |

### 6. Large Queue Operations (`Media3AudioEngineController`, 5,000 Tracks — Cycle 5)

| Metric ID | Before (`478f42a`) | After (`2df1383`) | Alloc Delta | Improvement | Budget |
|---|---:|---:|---:|---:|---:|
| `queue.sort_5k_ms` | `11.48 ms` (`14.51 MB`) | `6.45 ms` (`823.9 KB`) | **-94.3%** (`17.6×` less) | **1.78× faster** (-43.8%) | `<= 20.0 ms` |
| `queue.randomize_5k_ms` | `1.20 ms` (`435.8 KB`) | `0.92 ms` (`160.0 KB`) | **-63.3%** | **-23.3%** (Fisher-Yates) | `<= 5.0 ms` |
| `queue.crop_5k_ms` | `1.94 ms` (`1.58 MB`) | `0.65 ms` (`196.1 KB`) | **-87.6%** (`8.0×` less) | **2.99× faster** (-66.6%) | `<= 8.0 ms` |

### 7. Skin Parsing & Interop Codecs / AutoEQ (Cycle 6)

| Metric ID | Before (`478f42a`) | After (`2df1383`) | Alloc Delta | Improvement | Budget |
|---|---:|---:|---:|---:|---:|
| `skin.wsz_parse_full_us` | `434.26 µs` (`1,069.6 KB`) | `446.53 µs` (`649.8 KB`) | **-39.2%** | Single-pass ZIP classification + sized buffers | `<= 2,500 µs` |
| `skin.wsz_preview_header_us` | `422.25 µs` (`1,069.6 KB`) | `362.29 µs` (`140.9 KB`) | **-86.8%** (`7.6×` less) | **-14.2%** (`parseHeaderAndPreviewOnly`) | `<= 2,000 µs` |
| `interop.m3u8_5k_us` | `4,679.37 µs` (`5.38 MB`) | `3,174.87 µs` (`1.66 MB`) | **-69.2%** | **1.47× faster** (-32.2%) | `<= 16,000 µs` |
| `interop.pls_5k_us` | `8,002.50 µs` (`10.40 MB`) | `3,859.64 µs` (`1.99 MB`) | **-80.9%** (`5.2×` less) | **2.07× faster** (-51.8%) | `<= 20,000 µs` |
| `interop.autoeq_200rules_us` | `778.49 µs` (`499.5 KB`) | `242.00 µs` (`67.5 KB`) | **-86.5%** (`7.4×` less) | **3.22× faster** (-68.9%) | `<= 1,250 µs` |
| `interop.autoeq_txt_parse_us` | `348.56 µs` (`77.1 KB`) | `277.96 µs` (`44.3 KB`) | **-42.6%** | **-20.3%** (zero-regex token/sweep) | `<= 1,350 µs` |

### 8. Android Emulator Instrumented Gates & Telemetry (`medium_phone`, API 36)

| Gate / Telemetry Signal | Before (`478f42a`) | After (`2df1383`) | Delta / Status |
|---|---:|---:|---:|
| StrictMode cold-start main-thread disk I/O | `50` violations | **`0`** violations | **-100%** (PASS) |
| Root recompositions over 30 playback ticks (~3s) | `30` | **`0`** | **-100%** (PASS) |
| Rack recompositions over 30 playback ticks (~3s) | `30` | **`0`** | **-100%** (PASS) |
| Drawer pan recompositions | `root=0, rack=1, sheet=1` | `root=0, rack=1, sheet=1` | Bounded (PASS) |
| `decodedCache` size after 5 sequential skins | `5` (unbounded) | **`3`** (`MAX_DECODED_SKIN_CACHE = 3`) | Bounded LRU (PASS) |
| Temp `.bmp` sheets leaked unrecycled (`CLASSIC_RAW_BMP`) | `12` / `12` (`0` recycled) | **`0`** / `12` (`12` recycled) | **-100%** leaked sheets (PASS) |
| Cold-start launch (`am start -W`, median of 3 runs) | `6,101 ms` (`6,101 / 6,397 / 5,558 ms`) | **`4,081 ms`** (`3,282 / 4,209 / 4,081 ms`) | **-33.1%** |
| Memory footprint (`dumpsys meminfo`, TOTAL PSS / Java / Native) | `106,109 / 18,916 / 11,116 KB` | **`102,435 / 17,408 / 10,572 KB`** | **-3.5% PSS / -8.0% Java** |
| First-boot GFX frame pacing (`dumpsys gfxinfo`, p95 / slow uploads) | `3,100 ms` / `2` slow uploads | **`1,850 ms`** / **`0`** slow uploads | **-40.3% p95 / -100% uploads** |

---

## Running & Tracking JVM Benchmarks

- **Smoke Gate (runs automatically in CI / standard test runs)**:
  ```bash
  ./gradlew testDebugUnitTest
  ```
  `DroidAmpBenchmarkSuite` runs in fast smoke mode (`< 1s`) validating deterministic budgets on every build.

- **Full Warmed Benchmark + Baseline Comparison**:
  ```bash
  ./tools/run_benchmarks.sh
  ```
  Compares all 30 metrics in `benchmarks/latest.json` against `benchmarks/baseline.json`, flagging any budget violation, wakeup/I/O/load counter increase, or `> +25%` timing regression.

- **Emulator Performance Gate (`StrictMode`, Compose Recompositions, Skin LRU/Bitmap Recycling)**:
  ```bash
  ./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.droidamp.player.perf.EmulatorPerformanceGateTest
  ```

- **Promote New Baseline After Intentional Performance Work**:
  ```bash
  ./tools/run_benchmarks.sh --update-baseline
  ```
  Updates `benchmarks/baseline.json` (git-tracked). `benchmarks/latest.json` and `benchmarks/device_*.json` remain gitignored scratch outputs.

---

## On-Device Pixel Profiling Protocol & Target Thresholds

Connect a Pixel over ADB and use `tools/measure_device_perf.sh` to measure Compose frame pacing (`dumpsys gfxinfo`), CPU usage (`dumpsys cpuinfo`), and background battery/wakeups (`dumpsys batterystats`):

```bash
# 1. Foreground fluidity (exercise deck VFD playback, drawer pan, queue drag & scroll for 30s)
./tools/measure_device_perf.sh --mode foreground --duration 30

# 2. Screen-off playback power (start playback, turn screen off for 60s)
./tools/measure_device_perf.sh --mode background --duration 60
```

| Device KPI | 120 Hz Pixel Target | Notes |
|---|---|---|
| Janky frames % | **`< 1.0%`** | Measured over active drawer pan + queue scroll + live VFD |
| Frame time 95th percentile (`p95`) | **`< 8.3 ms`** | Stays inside 120 Hz display budget (or `< 16.6 ms` at 60 Hz) |
| Missed Vsync / Slow UI thread | **`0–2`** during steady drag | Zero recompositions during rack drawer pan or playback ticks |
| Screen-off background wakeups | **Zero UI/visualizer wakeups** | Only hardware audio decode / optional throttled crossfade |
