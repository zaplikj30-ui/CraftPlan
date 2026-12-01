#!/usr/bin/env bash
set -euo pipefail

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
test -c /dev/kvm
sudo chmod a+rw /dev/kvm
"$emulator" -version >"$report/emulator-version.txt" 2>&1
"$emulator" -help-gpu >"$report/gpu-help.txt" 2>&1 || true
"$emulator" -accel-check | tee "$report/kvm.txt"
echo 'KVM PASS'

avdmanager create avd --name craftplan-probe --package 'system-images;android-35;google_apis;x86_64' --force <<<no
"$emulator" -avd craftplan-probe -no-window -no-audio -no-snapshot -no-boot-anim \
  -accel on -gpu swiftshader >"$report/emulator.log" 2>&1 &
emulator_pid=$!
trap 'kill "$emulator_pid" 2>/dev/null || true' EXIT

timeout 360 "$adb" wait-for-device
deadline=$((SECONDS + 180))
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
(cd "$report" && sha256sum ./*.txt ./*.pftrace > SHA256SUMS)
