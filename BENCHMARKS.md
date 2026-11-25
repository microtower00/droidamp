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
  Compares all 16 metrics in `benchmarks/latest.json` against `benchmarks/baseline.json`, flagging any budget violation, wakeup/I/O counter increase, or `> +25%` timing regression.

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
