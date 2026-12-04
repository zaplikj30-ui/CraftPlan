#!/usr/bin/env bash
set -euo pipefail

case "${1:-}" in
  '') ;;
  --editor-qa|--editor-performance|--storage-qa|--save-ui-qa|--save-recovery-qa|--saving-safety-qa|--enospc-qa|--camera-series-qa|--static-import-qa|--f39-isolation-qa) ;;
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

if [[ ${1:-} == --save-recovery-qa || ${1:-} == --saving-safety-qa ]]; then
  # Require a single emulator before any fixture setup or install.
  mapfile -t devices < <("$adb" devices | awk 'NR > 1 && NF {print $1, $2}')
  [[ ${#devices[@]} == 1 ]]
  read -r serial device_state <<< "${devices[0]}"
  [[ $serial =~ ^emulator-[0-9]+$ && $device_state == device ]]
  [[ $("$adb" -s "$serial" shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
  [[ $("$adb" -s "$serial" shell getprop ro.build.version.sdk | tr -d '\r') == 35 ]]
  export ANDROID_SERIAL="$serial"
fi

if [[ ${1:-} == --enospc-qa ]]; then
  bash .github/scripts/run-m1-enospc-qa.sh "$adb" "$report"
  exit
fi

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
  if [[ $1 == --editor-performance ]]; then
    bash .github/scripts/run-m1-motion.sh "$adb" "$report"
  else
    expected=.github/scripts/m1-editor-qa-expected.txt
    if [[ $1 == --storage-qa ]]; then expected=.github/scripts/m1-storage-qa-expected.txt; fi
    if [[ $1 == --camera-series-qa ]]; then expected=.github/scripts/m1-camera-series-qa-expected.txt; fi
    if [[ $1 == --static-import-qa ]]; then expected=.github/scripts/m1-static-import-qa-expected.txt; fi
    if [[ $1 == --save-ui-qa || $1 == --save-recovery-qa ]]; then expected=.github/scripts/m1-save-ui-qa-expected.txt; fi
    if [[ $1 == --saving-safety-qa ]]; then expected=.github/scripts/m1-saving-safety-qa-expected.txt; fi
    if [[ $1 == --f39-isolation-qa ]]; then expected=.github/scripts/m1-f39-isolation-qa-expected.txt; fi
    classes=$(paste -sd, "$expected")
    test -n "$classes"
    save_ui_evidence=()
    if [[ $1 == --save-ui-qa || $1 == --save-recovery-qa || $1 == --saving-safety-qa ]]; then
      save_ui_evidence=(craftplan-save-ui-failure.png craftplan-save-ui-tree.txt)
    elif [[ $1 == --f39-isolation-qa ]]; then
      save_ui_evidence=(craftplan-quality-qa.png craftplan-quality-qa.txt)
    fi
    for evidence in "${save_ui_evidence[@]}"; do
      timeout 10 "$adb" shell rm -f "/data/local/tmp/$evidence"
    done
    status=0
    ./gradlew --no-daemon --dependency-verification strict --no-build-cache --max-workers=2 -Dorg.gradle.jvmargs='-Xmx4g -XX:MaxMetaspaceSize=1g' -PcraftplanAndroidQa=true -Pandroid.testInstrumentationRunnerArguments.craftplanDisposableQa=true "-Pandroid.testInstrumentationRunnerArguments.class=$classes" :app:connectedDebugAndroidTest 2>&1 | tee "$report/android-test.log" || status=$?
    if (( status != 0 )); then
      for evidence in "${save_ui_evidence[@]}"; do
        if timeout 20 "$adb" pull "/data/local/tmp/$evidence" "$report/$evidence" &&
            [[ -s "$report/$evidence" ]]; then
          sha256sum "$report/$evidence"
        else
          rm -f "$report/$evidence"
          printf 'UI failure evidence unavailable: %s\n' "$evidence"
        fi
      done
    fi
    timeout 30 "$adb" logcat -d -v threadtime >"$report/android-logcat.txt" 2>&1 || true
    if [[ $1 == --save-recovery-qa ]]; then
      # UI and process tests use separate fixtures; keep evidence even if UI fails.
      ui_status=$status
      if (( ui_status == 0 )); then
        python3 .github/scripts/check-m1-qa-results.py app/build/outputs/androidTest-results/connected "$expected" || ui_status=$?
      fi
      printf 'UI_EXIT=%s\n' "$ui_status" | tee "$report/save-recovery-status.txt"
      # AGP may remove packages after connected tests. Install exactly the
      # already-built debug/test pair once, before either kill phase.
      mapfile -t app_apks < <(find app/build/outputs/apk/debug -type f -name '*.apk' | sort)
      mapfile -t test_apks < <(find app/build/outputs/apk/androidTest/debug -type f -name '*.apk' | sort)
      [[ ${#app_apks[@]} == 1 && ${#test_apks[@]} == 1 ]]
      sha256sum "${app_apks[0]}" "${test_apks[0]}" > "$report/kill-apk-identities.txt"
      timeout 90 "$adb" -s "$serial" install -r -t "${app_apks[0]}" | tee "$report/kill-app-install.txt"
      timeout 90 "$adb" -s "$serial" install -r -t "${test_apks[0]}" | tee "$report/kill-test-install.txt"
      kill_status=0
      bash .github/scripts/run-m1-kill-qa.sh "$serial" "$report/kill" --disposable || kill_status=$?
      printf 'KILL_EXIT=%s\n' "$kill_status" | tee -a "$report/save-recovery-status.txt"
      (( ui_status == 0 && kill_status == 0 )) || exit 1
    else
      (( status == 0 )) || exit "$status"
      python3 .github/scripts/check-m1-qa-results.py app/build/outputs/androidTest-results/connected "$expected"
      if [[ $1 == --f39-isolation-qa ]]; then
        # AGP may uninstall the disposable apps. Reinstall the same build once.
        mapfile -t app_apks < <(find app/build/outputs/apk/debug -type f -name '*.apk' | sort)
        mapfile -t test_apks < <(find app/build/outputs/apk/androidTest/debug -type f -name '*.apk' | sort)
        [[ ${#app_apks[@]} == 1 && ${#test_apks[@]} == 1 ]]
        timeout 90 "$adb" install -r -t "${app_apks[0]}"
        timeout 90 "$adb" install -r -t "${test_apks[0]}"
        f39_nonce=$(python3 -c 'import secrets; print(secrets.token_hex(12))')
        for method in writeConfirmedReportsBeforeRestart readConfirmedReportsAndPositionAfterRestart; do
          timeout 90 "$adb" shell am instrument -w -r -e craftplanDisposableQa true \
            -e craftplanF39Nonce "$f39_nonce" -e class "cz.craftplan.app.ProductDiagnosticRestartQaTest#$method" \
            cz.craftplan.app.test/androidx.test.runner.AndroidJUnitRunner \
            | tr -d '\r' | tee "$report/f39-$method.txt"
          grep -Fx "INSTRUMENTATION_STATUS: test=$method" "$report/f39-$method.txt"
          grep -Fx 'OK (1 test)' "$report/f39-$method.txt"
          grep -Fx 'INSTRUMENTATION_CODE: -1' "$report/f39-$method.txt"
          if [[ $method == writeConfirmedReportsBeforeRestart ]]; then
            timeout 20 "$adb" shell am force-stop cz.craftplan.app
          fi
        done
      fi
    fi
  fi
fi
(cd "$report" && sha256sum ./*.txt ./*.pftrace > SHA256SUMS)
