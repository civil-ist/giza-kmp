#!/usr/bin/env bash
# Measures the three journeys in docs/android-performance.md on a connected phone.
#
#   docs/scripts/perf-trace.sh                 # cold starts and frame stats, benchmark build
#   docs/scripts/perf-trace.sh --trace room    # also records a Perfetto trace while you open a room
#   PACKAGE=mobi.giza.android.debug docs/scripts/perf-trace.sh
#
# Build and install the benchmark build first (./gradlew :composeApp:installBenchmark): a debuggable
# build measures Compose several times slower than the one people run. Cold starts force-stop the
# app, which stops its background sync until it is opened again.
set -euo pipefail

PACKAGE="${PACKAGE:-mobi.giza.android.benchmark}"
ACTIVITY="${ACTIVITY:-mobi.giza.android.MainActivity}"
RUNS="${RUNS:-5}"
TRACE=""
if [[ "${1:-}" == "--trace" ]]; then TRACE="${2:-journey}"; fi

adb get-state >/dev/null
adb shell pm path "$PACKAGE" >/dev/null || { echo "$PACKAGE is not installed" >&2; exit 1; }
echo "device: $(adb shell getprop ro.product.model | tr -d '\r'), Android $(adb shell getprop ro.build.version.release | tr -d '\r')"
echo "package: $PACKAGE"

echo
echo "== cold start, $RUNS runs (TotalTime is time to first frame; Fully drawn is the chat list)"
for i in $(seq 1 "$RUNS"); do
  adb shell am force-stop "$PACKAGE"
  sleep 1
  adb logcat -c
  total=$(adb shell am start -W -n "$PACKAGE/$ACTIVITY" | tr -d '\r' | awk -F': ' '/TotalTime/{print $2}')
  drawn=""
  for _ in $(seq 1 30); do
    drawn=$(adb logcat -d -s ActivityTaskManager:I | tr -d '\r' | sed -n "s/.*Fully drawn $PACKAGE[^:]*: +\(.*\)$/\1/p" | tail -1)
    [[ -n "$drawn" ]] && break
    sleep 0.5
  done
  echo "run $i: first frame ${total}ms, fully drawn ${drawn:-not reported within 15s}"
done

if [[ -n "$TRACE" ]]; then
  out="perf-$TRACE-$(date +%Y%m%d-%H%M%S).pftrace"
  echo
  echo "== recording 15s of Perfetto: do the '$TRACE' journey on the phone now"
  adb shell perfetto -o "/data/misc/perfetto-traces/$out" -t 15s \
    -a "$PACKAGE" sched freq idle gfx view am wm dalvik binder_driver >/dev/null
  adb pull "/data/misc/perfetto-traces/$out" "$out" >/dev/null
  adb shell rm "/data/misc/perfetto-traces/$out"
  echo "saved $out: open it at ui.perfetto.dev and look for the giza: sections"
fi

echo
echo "== frames since the last start"
adb shell dumpsys gfxinfo "$PACKAGE" | tr -d '\r' | grep -E \
  "Total frames rendered|Janky frames:|50th percentile:|90th percentile:|99th percentile:|Slow UI thread"
