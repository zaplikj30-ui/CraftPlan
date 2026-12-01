#!/usr/bin/env bash
set -euo pipefail

case "${1:-}" in
  '') ;;
  --editor-qa|--editor-performance) ;;
  *) echo 'Unknown emulator probe mode'; exit 2 ;;
esac
(( $# <= 1 )) || exit 2

report=emulator-report
emulator="$ANDROID_HOME/emulator/emulator"
adb="$ANDROID_HOME/platform-tools/adb"
exec > >(tee "$report/probe.log") 2>&1

{
  uname -a
  lscpu
  ls -l /dev/kvm
  if [[ -d /dev/dri ]]; then ls -l /dev/dri; else echo '/dev/dri absent'; fi
  if command -v lspci >/dev/null; then lspci -nnk; fi
  for device in /sys/class/drm/card[0-9] /sys/class/drm/renderD*; do
    [[ -e "$device" ]] || continue
    printf '\nDRM device: %s\n' "$device"
    readlink -f "$device/device"
    if [[ -L "$device/device/driver" ]]; then readlink -f "$device/device/driver"; fi
    if [[ -r "$device/device/uevent" ]]; then cat "$device/device/uevent"; fi
  done
  if command -v vulkaninfo >/dev/null; then timeout 15 vulkaninfo --summary || true; fi
} >"$report/host.txt"
{
  free -m
  df -h "$HOME" "$ANDROID_HOME" /tmp
  mem_kib=$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo)
  disk_kib=$(df --output=avail -k "$HOME" | awk 'END {print $1}')
  if (( mem_kib < 6 * 1024 * 1024 || disk_kib < 8 * 1024 * 1024 )); then
    echo "Expected at least 6 GiB available memory and 8 GiB free AVD disk"
    exit 1
  fi
  test -x "$emulator"
  test -x "$adb"
  command -v avdmanager
  "$adb" version
  test -s "$ANDROID_HOME/system-images/android-35/google_apis/x86_64/system.img"
  test -c /dev/kvm
  sudo chmod a+rw /dev/kvm
  test -r /dev/kvm && test -w /dev/kvm
} 2>&1 | tee "$report/preflight.txt"

emulator_dir="$ANDROID_HOME/emulator"
runtime="$emulator_dir/lib64:$emulator_dir/lib64/qt/lib:$emulator_dir/lib64/gles_swiftshader"
for exe in "$emulator" "$emulator_dir/qemu/linux-x86_64/qemu-system-x86_64"; do
  test -x "$exe"
  LD_LIBRARY_PATH="$runtime" ldd "$exe" | tee -a "$report/ldd.txt"
done
if grep -q 'not found' "$report/ldd.txt"; then
  echo 'Missing emulator runtime libraries; see ldd.txt'
  exit 1
fi

"$emulator" -version >"$report/emulator-version.txt" 2>&1
"$emulator" -help-gpu >"$report/gpu-help.txt" 2>&1 || true
"$emulator" -accel-check | tee "$report/kvm.txt"
echo 'KVM PASS'

avdmanager create avd --name craftplan-probe --package 'system-images;android-35;google_apis;x86_64' --force <<<no
"$emulator" -avd craftplan-probe -no-window -no-audio -no-snapshot -no-boot-anim \
  -accel on -memory 4096 -gpu swiftshader >"$report/emulator.log" 2>&1 &
emulator_pid=$!
trap 'kill "$emulator_pid" 2>/dev/null || true' EXIT

deadline=$((SECONDS + 360))
until [[ $(timeout 10 "$adb" shell getprop sys.boot_completed | tr -d '\r') == 1 ]]; do
  kill -0 "$emulator_pid"
  if (( SECONDS >= deadline )); then echo 'Android boot timed out'; exit 1; fi
  sleep 2
done
"$adb" devices -l | tee "$report/adb.txt"
"$adb" shell getprop >"$report/guest-properties.txt"
[[ $("$adb" shell getprop sys.boot_completed | tr -d '\r') == 1 ]]
echo 'ADB and Android boot PASS'

"$adb" shell am start -W -a android.settings.SETTINGS >"$report/settings.txt"
"$adb" shell dumpsys SurfaceFlinger >"$report/surfaceflinger.txt"
"$adb" shell dumpsys gfxinfo com.android.settings >"$report/gfxinfo.txt"
"$adb" shell pm list features >"$report/features.txt"
# Command availability depends on the Android image. Preserve its status and output.
vulkan_status=0
timeout 15 "$adb" shell cmd gpu vkjson >"$report/vulkan.txt" 2>&1 || vulkan_status=$?
printf '%s\n' "$vulkan_status" >"$report/vulkan-exit.txt"
grep -Ei 'GLES:|RenderEngine|pipeline=' "$report/surfaceflinger.txt" "$report/gfxinfo.txt" || true

timeout 25 "$adb" shell perfetto -o /data/misc/perfetto-traces/craftplan-probe.pftrace -t 3s sched
"$adb" pull /data/misc/perfetto-traces/craftplan-probe.pftrace "$report/"
test -s "$report/craftplan-probe.pftrace"
echo 'Perfetto capture PASS'

# Opt-in only; the original probe still runs without building the app.
if [[ -n ${1:-} ]]; then
  # Fixed disposable guest profile, never a physical or existing user device.
  "$adb" shell input keyevent KEYCODE_WAKEUP
  "$adb" shell wm dismiss-keyguard
  "$adb" shell wm size 1080x2340
  "$adb" shell wm density 420
  "$adb" shell settings put system accelerometer_rotation 0
  "$adb" shell settings put system user_rotation 0
  expected=.github/scripts/m1-editor-qa-expected.txt
  if [[ $1 == --editor-performance ]]; then
    expected=.github/scripts/m1-editor-performance-expected.txt
  fi
  classes=$(paste -sd, "$expected")
  test -n "$classes"
  status=0
  ./gradlew --no-daemon --no-build-cache --max-workers=2 -Dorg.gradle.jvmargs='-Xmx4g -XX:MaxMetaspaceSize=1g' -PcraftplanAndroidQa=true -Pandroid.testInstrumentationRunnerArguments.craftplanDisposableQa=true "-Pandroid.testInstrumentationRunnerArguments.class=$classes" :app:connectedDebugAndroidTest 2>&1 | tee "$report/android-test.log" || status=$?
  timeout 30 "$adb" logcat -d -v threadtime >"$report/android-logcat.txt" 2>&1 || true
  if [[ $1 == --editor-performance ]]; then
    # Keep partial synthetic outputs even if a test or capture failed.
    mkdir -p "$report/editor-qa"
    for file in cases.csv frames.csv diagnostics.txt; do
      "$adb" exec-out run-as cz.craftplan.app cat "files/editor-qa/$file" >"$report/editor-qa/$file" || true
    done
    "$adb" pull /data/misc/perfetto-traces/craftplan-editor-qa.pftrace "$report/editor-qa/" || true
  fi
  (( status == 0 )) || exit "$status"
  python3 .github/scripts/check-m1-qa-results.py app/build/outputs/androidTest-results/connected "$expected"
  if [[ $1 == --editor-performance ]]; then
    python3 .github/scripts/check-m1-motion-results.py "$report/editor-qa"
    (cd "$report/editor-qa" && sha256sum ./*.csv ./*.txt ./*.pftrace > SHA256SUMS)
  fi
fi
(cd "$report" && sha256sum ./*.txt ./*.pftrace > SHA256SUMS)
