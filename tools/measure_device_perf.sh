#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PKG="com.droidamp.player"
MODE="foreground"
DURATION=30

while [[ $# -gt 0 ]]; do
  case "$1" in
    --mode)
      MODE="${2:?Missing value for --mode}"
      shift 2
      ;;
    --duration)
      DURATION="${2:?Missing value for --duration}"
      shift 2
      ;;
    --help|-h)
      echo "Usage: $0 [--mode foreground|background] [--duration SECONDS]"
      exit 0
      ;;
    *)
      echo "Unknown argument: $1" >&2
      exit 1
      ;;
  esac
done

if [[ "$MODE" != "foreground" && "$MODE" != "background" ]]; then
  echo "Invalid --mode '$MODE'. Expected 'foreground' or 'background'." >&2
  exit 1
fi

if ! command -v adb >/dev/null 2>&1; then
  echo "adb is not installed or not in PATH."
  exit 0
fi

STATE="$(adb get-state 2>/dev/null || true)"
if [[ "$STATE" != "device" ]]; then
  echo "No ADB device attached (state='${STATE:-none}'). Connect a Pixel via USB/Wi-Fi and re-run."
  exit 0
fi

DEVICE_MODEL="$(adb shell getprop ro.product.model 2>/dev/null | tr -d '\r')"
ANDROID_REL="$(adb shell getprop ro.build.version.release 2>/dev/null | tr -d '\r')"
echo "Profiling $PKG on ${DEVICE_MODEL:-Android} (Android ${ANDROID_REL:-?}) | mode=$MODE | duration=${DURATION}s"

adb shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1 || true
adb shell dumpsys batterystats --reset >/dev/null 2>&1 || true

if [[ "$MODE" == "foreground" ]]; then
  echo "Exercise deck playback, drawer pan, and queue scroll now for ${DURATION}s..."
else
  echo "Start playback and turn screen OFF now for ${DURATION}s..."
fi

sleep "$DURATION"

GFX_RAW="$(adb shell dumpsys gfxinfo "$PKG" 2>/dev/null || true)"
CPU_RAW="$(adb shell dumpsys cpuinfo 2>/dev/null | grep -i "$PKG" || true)"
BATT_RAW="$(adb shell dumpsys batterystats "$PKG" 2>/dev/null || true)"

mkdir -p "$ROOT/benchmarks"
TS="$(date +%Y%m%d_%H%M%S)"
OUT_JSON="$ROOT/benchmarks/device_${MODE}_${TS}.json"

python3 - "$MODE" "$DURATION" "$DEVICE_MODEL" "$ANDROID_REL" "$OUT_JSON" "$GFX_RAW" "$CPU_RAW" "$BATT_RAW" <<'PYEOF'
import json, re, sys

mode, duration_s, model, rel, out_json, gfx, cpu, batt = sys.argv[1:9]

def extract_int(pattern, text):
    m = re.search(pattern, text)
    return int(m.group(1)) if m else None

def extract_float(pattern, text):
    m = re.search(pattern, text)
    return float(m.group(1)) if m else None

total_frames = extract_int(r"Total frames rendered:\s*(\d+)", gfx)
janky_frames = extract_int(r"Janky frames:\s*(\d+)", gfx)
jank_pct = extract_float(r"Janky frames:\s*\d+\s*\(([0-9.]+)%", gfx)
p50 = extract_float(r"50th percentile:\s*([0-9.]+)ms", gfx)
p90 = extract_float(r"90th percentile:\s*([0-9.]+)ms", gfx)
p95 = extract_float(r"95th percentile:\s*([0-9.]+)ms", gfx)
p99 = extract_float(r"99th percentile:\s*([0-9.]+)ms", gfx)
missed_vsync = extract_int(r"Number Missed Vsync:\s*(\d+)", gfx)
slow_ui = extract_int(r"Number Slow UI thread:\s*(\d+)", gfx)
slow_draw = extract_int(r"Number Slow bitmap uploads|Number Slow issue draw commands:\s*(\d+)", gfx)

cpu_pct = extract_float(r"([0-9.]+)%\s+\d+/com\.droidamp\.player", cpu)
wakeups = extract_int(r"Total wakeups:\s*(\d+)", batt)

report = {
    "mode": mode,
    "durationSeconds": int(duration_s),
    "deviceModel": model,
    "androidRelease": rel,
    "gfx": {
        "totalFrames": total_frames,
        "jankyFrames": janky_frames,
        "jankyPercent": jank_pct,
        "p50Ms": p50,
        "p90Ms": p90,
        "p95Ms": p95,
        "p99Ms": p99,
        "missedVsync": missed_vsync,
        "slowUiThread": slow_ui,
        "slowDrawCommands": slow_draw,
    },
    "cpuPercent": cpu_pct,
    "batteryWakeups": wakeups,
}

with open(out_json, "w", encoding="utf-8") as f:
    json.dump(report, f, indent=2)

print("")
print(f"=== Device Profile Summary ({mode}, {duration_s}s) ===")
print(f"Frames: total={total_frames}  janky={janky_frames} ({jank_pct}%)")
print(f"Frame times (ms): p50={p50}  p90={p90}  p95={p95}  p99={p99}")
print(f"Missed vsync={missed_vsync}  Slow UI={slow_ui}  CPU%={cpu_pct}  Wakeups={wakeups}")
print(f"Saved report -> {out_json}")
PYEOF
