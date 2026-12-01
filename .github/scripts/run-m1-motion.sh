#!/usr/bin/env bash
# Called only by the disposable emulator probe. No physical device or signed APK.
set -euo pipefail
adb=$1
report=$2
candidate=${CRAFTPLAN_MOTION_CANDIDATE:-C}
[[ "$candidate" == C || "$candidate" == G || "$candidate" == H || "$candidate" == I ]]
run_atlas_full=${CRAFTPLAN_MOTION_ATLAS_FULL:-false}
[[ $("$adb" shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
tool_dir=$(mktemp -d)
trap 'rm -rf "$tool_dir"' EXIT
curl --fail --location --silent --show-error --retry 2 --max-time 90 \
  https://github.com/google/perfetto/releases/download/v59.1/linux-amd64.zip -o "$tool_dir/perfetto.zip"
echo "7deb8c2572c6ae7ec80cd719d388041079827b0c44a1659694d5d88faa4f501e  $tool_dir/perfetto.zip" | sha256sum -c -
unzip -q "$tool_dir/perfetto.zip" linux-amd64/trace_processor_shell -d "$tool_dir"
tp="$tool_dir/linux-amd64/trace_processor_shell"
chmod +x "$tp"
"$tp" --version | tee "$report/trace-processor-version.txt"
grep -F 'v59.1-1e9c61e98' "$report/trace-processor-version.txt"

# AGP pulls the additional test output before uninstalling packages.
# Each scope has its own output and detached Perfetto session.
run_scope() {
  local scope=$1 duration=$2
  local out="$report/motion-$scope"
  local session="craftplan-motion-$scope"
  local remote="/data/misc/perfetto-traces/$session.pftrace"
  local additional="app/build/outputs/connected_android_test_additional_output"
  local xml="app/build/outputs/androidTest-results/connected"
  local status=0 stop_status=0
  mkdir -p "$out"
  test ! -e "$additional" || rm -rf -- "$additional"
  test ! -e "$xml" || rm -rf -- "$xml"
  cat >"$out/trace-config.txt" <<CONFIG
buffers { size_kb: 65536 fill_policy: RING_BUFFER }
duration_ms: $duration
write_into_file: true
file_write_period_ms: 500
flush_period_ms: 1000
max_file_size_bytes: 268435456
data_sources { config { name: "linux.ftrace" ftrace_config {
  buffer_size_kb: 4096
  drain_period_ms: 100
  ftrace_events: "sched/sched_switch"
  ftrace_events: "sched/sched_waking"
  ftrace_events: "ftrace/print"
  atrace_categories: "gfx"
  atrace_categories: "view"
  atrace_apps: "cz.craftplan.app"
} } }
data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
data_sources { config { name: "android.surfaceflinger.frametimeline" } }
CONFIG
  "$adb" shell test ! -e "$remote"
  timeout 25 "$adb" shell perfetto --txt -c - --detach="$session" -o "$remote" <"$out/trace-config.txt" 2>&1 | tee "$out/trace-start.log"
  timeout 15 "$adb" shell perfetto --is_detached="$session"
  ./gradlew --no-daemon --dependency-verification strict --no-build-cache --max-workers=2 \
    -Dorg.gradle.jvmargs='-Xmx4g -XX:MaxMetaspaceSize=1g' \
    -PcraftplanAndroidQa=true -Pandroid.enableAdditionalTestOutput=true \
    -Pandroid.testInstrumentationRunnerArguments.craftplanDisposableQa=true \
    "-Pandroid.testInstrumentationRunnerArguments.craftplanMotionScope=$scope" \
    "-Pandroid.testInstrumentationRunnerArguments.craftplanMotionCandidate=$candidate" \
    "-Pandroid.testInstrumentationRunnerArguments.class=cz.craftplan.app.EditorRuntimeQaTest#referenceMotionMatrix" \
    :app:connectedDebugAndroidTest 2>&1 | tee "$out/android-test.log" || status=$?
  timeout 25 "$adb" shell perfetto --attach="$session" --stop 2>&1 | tee "$out/trace-stop.log" || stop_status=$?
  timeout 30 "$adb" logcat -d -v threadtime >"$out/android-logcat.txt" 2>&1 || true
  "$adb" pull "$remote" "$out/craftplan-editor-qa.pftrace" || stop_status=1
  if [[ -d "$xml" ]]; then cp -a "$xml" "$out/junit"; fi
  if [[ -d "$additional" ]]; then cp -a "$additional" "$out/additional-output"; fi
  (( status == 0 )) || return "$status"
  (( stop_status == 0 )) || return "$stop_status"
  python3 .github/scripts/check-m1-qa-results.py "$out/junit" .github/scripts/m1-editor-performance-expected.txt
  for file in cases.csv frames.csv diagnostics.txt; do
    mapfile -d '' -t matches < <(find "$out/additional-output" -type f -path "*/craftplan-motion-$scope/$file" -print0)
    [[ ${#matches[@]} == 1 ]] || { echo "Missing/ambiguous $scope $file"; return 1; }
    cp -- "${matches[0]}" "$out/$file"
  done
  local visual_files=()
  if [[ "$scope" == screen || ("$scope" == full && "$candidate" == I) ]]; then
    visual_files=(label-parity.csv label-parity-{fit,zoom}-{A,"$candidate"}.png)
    if [[ "$scope" == full ]]; then
      visual_files+=(label-parity-{fit,zoom}-500-{A,"$candidate"}.png)
    fi
    for file in "${visual_files[@]}"; do
      mapfile -d '' -t matches < <(find "$out/additional-output" -type f -path "*/craftplan-motion-$scope/$file" -print0)
      [[ ${#matches[@]} == 1 ]] || { echo "Missing/ambiguous $scope $file"; return 1; }
      cp -- "${matches[0]}" "$out/$file"
    done
  fi
  python3 .github/scripts/check-m1-motion-results.py "$out" "$scope" "$candidate"
  python3 .github/scripts/check-m1-motion-trace.py "$tp" "$out" "$scope" "$candidate"
  if [[ "$candidate" == I ]]; then
    "$tp" query "$out/craftplan-editor-qa.pftrace" "$(cat .github/scripts/m1-motion-slices.sql)" \
      >"$out/trace-slices.csv" 2>"$out/trace-slices.log"
  fi
  (cd "$out" && sha256sum cases.csv frames.csv diagnostics.txt window-summary.json craftplan-editor-qa.pftrace trace-markers.csv trace-health.csv trace-health-status.txt > SHA256SUMS)
  if [[ "$candidate" == I ]]; then (cd "$out" && sha256sum trace-slices.csv >> SHA256SUMS); fi
  if (( ${#visual_files[@]} )); then (cd "$out" && sha256sum "${visual_files[@]}" >> SHA256SUMS); fi
  echo "PASS: $scope Window FrameMetrics and marker gates; Perfetto health $(cat "$out/trace-health-status.txt")"
}
if [[ "$candidate" == H || "$candidate" == I ]]; then
  if [[ "$run_atlas_full" == true ]]; then
    run_scope full 600000
  else
    run_scope screen 240000
    out="$report/motion-screen"
    python3 .github/scripts/check-m1-atlas-screen.py "$out" "$candidate" | tee "$out/atlas-screen.json"
    (cd "$out" && sha256sum atlas-screen.json >> SHA256SUMS)
  fi
else
  run_scope smoke 180000
  # No second boot, no repeated regression suite; proceed only after all smoke gates.
  run_scope full 600000
fi
