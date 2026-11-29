#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_FILE="$ROOT/benchmarks/latest.json"
BASELINE_FILE="$ROOT/benchmarks/baseline.json"
UPDATE_BASELINE=false

for arg in "$@"; do
  case "$arg" in
    --update-baseline)
      UPDATE_BASELINE=true
      ;;
    --help|-h)
      echo "Usage: $0 [--update-baseline]"
      exit 0
      ;;
    *)
      echo "Unknown option: $arg" >&2
      exit 1
      ;;
  esac
done

mkdir -p "$ROOT/benchmarks"
rm -f "$OUT_FILE"

cd "$ROOT"
./gradlew :app:testDebugUnitTest --rerun-tasks \
  --tests "com.droidamp.player.perf.DroidAmpBenchmarkSuite" \
  -Ddroidamp.benchmark=true \
  -Ddroidamp.benchmark.out="$OUT_FILE" \
  --console=plain

if [[ ! -f "$OUT_FILE" ]]; then
  echo "ERROR: Benchmark output not generated at $OUT_FILE" >&2
  exit 1
fi

python3 - "$OUT_FILE" "$BASELINE_FILE" "$UPDATE_BASELINE" <<'PYEOF'
import json, shutil, sys

latest_path, baseline_path, update_flag = sys.argv[1], sys.argv[2], sys.argv[3] == "true"
with open(latest_path, "r", encoding="utf-8") as f:
    latest = json.load(f)

baseline_map = {}
if not update_flag:
    try:
        with open(baseline_path, "r", encoding="utf-8") as f:
            base = json.load(f)
            baseline_map = {m["id"]: m for m in base.get("metrics", [])}
    except FileNotFoundError:
        pass

print("")
print(f"{'Metric':<34} {'Baseline':>11} {'Current':>11} {'Delta':>10} {'Alloc/op':>9} {'Budget':>10}  {'Status'}")
print("-" * 102)

hard_fail = False
for m in latest.get("metrics", []):
    mid = m["id"]
    val = m["value"]
    unit = m["unit"]
    budget = m["budget"]
    alloc = m.get("allocBytes", -1)
    alloc_str = f"{alloc}B" if alloc >= 0 else "n/a"
    is_counter = mid.startswith("power.") or mid.startswith("startup.") or mid.endswith("_writes")

    base_m = baseline_map.get(mid)
    if base_m is not None:
        bval = base_m["value"]
        base_str = f"{bval:.2f}"
        if bval == 0:
            delta_str = "0.0%" if val == 0 else "+inf"
            pct = 0.0 if val == 0 else 999.0
        else:
            pct = ((val - bval) / bval) * 100.0
            delta_str = f"{pct:+.1f}%"
    else:
        base_str = "-"
        delta_str = "-"
        pct = 0.0

    over_budget = val > budget if m.get("lowerIsBetter", True) else val < budget
    if over_budget:
        status = "FAIL(budget)"
        hard_fail = True
    elif is_counter and base_m is not None and val > bval:
        status = "FAIL(reg)"
        hard_fail = True
    elif base_m is not None and pct > 25.0:
        status = "WARN(>25%)"
    else:
        status = "OK"

    cur_str = f"{val:.2f}"
    print(f"{mid:<34} {base_str:>11} {cur_str:>11} {delta_str:>10} {alloc_str:>9} {budget:>10.1f}  {status} [{unit}]")

if update_flag:
    shutil.copyfile(latest_path, baseline_path)
    print(f"\nUpdated baseline snapshot at: {baseline_path}")

if hard_fail:
    sys.exit(1)
PYEOF
