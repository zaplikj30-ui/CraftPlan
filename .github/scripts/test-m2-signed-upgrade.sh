#!/usr/bin/env bash
set -euo pipefail
umask 077
lab="${RUNNER_TEMP:?}/signed-upgrade"
seedApks="$RUNNER_TEMP/fixture-m1/app/build/outputs/apk"
serial=emulator-5554
seed=cz.craftplan.app.m1m2upgradeqa
normal=cz.craftplan.app
guest() { timeout 40 adb -s "$serial" "$@"; }

avdmanager create avd --name craftplan-signed-m2 --package 'system-images;android-35;google_apis;x86_64' <<<no
adb start-server
"$ANDROID_HOME/emulator/emulator" -avd craftplan-signed-m2 -port 5554 -accel on -gpu swiftshader -no-window -no-audio -no-snapshot -no-boot-anim -memory 4096 >"$lab/emulator.log" 2>&1 &
emu=$!
trap 'kill "$emu" 2>/dev/null || true' EXIT
deadline=$((SECONDS + 360))
until [[ $(guest shell getprop sys.boot_completed 2>/dev/null | tr -d '\r') == 1 ]]; do
  kill -0 "$emu"
  ((SECONDS < deadline)) || { echo 'Emulator boot timed out'; exit 1; }
  sleep 3
done
[[ $(adb devices | awk 'NR > 1 && NF {print $1, $2}') == "$serial device" ]]
[[ $(guest shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
[[ $(guest shell getprop ro.build.version.sdk | tr -d '\r') == 35 ]]
guest root
guest wait-for-device
guest shell id -u | tr -d '\r' | grep -Fx 0
guest shell getenforce | tr -d '\r' | grep -Fx Enforcing
test -z "$(guest shell pm list packages | tr -d '\r' | grep -Fx "package:$normal" || true)"

guest install "$seedApks/debug/app-debug.apk"
guest install -t "$seedApks/androidTest/debug/app-debug-androidTest.apk"
timeout 200 adb -s "$serial" shell am instrument -w -r -e craftplanSignedUpgradeQa true \
  -e class 'cz.craftplan.app.SignedUpgradeRehearsalQaTest#writeRealM1Workspace' \
  "$seed.test/androidx.test.runner.AndroidJUnitRunner" >"$lab/fixture-test.txt"
grep -Fx 'OK (1 test)' "$lab/fixture-test.txt"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$lab/fixture-test.txt"
if grep -Eq '^INSTRUMENTATION_STATUS_CODE: -[0-9]+|^FAILURES!!!' "$lab/fixture-test.txt"; then exit 1; fi
guest shell am force-stop "$seed"
seedFiles="/data/user/0/$seed/files"
guest exec-out cat "$seedFiles/upgrade-qa-baseline.json" >"$lab/witness.json"
python3 - "$lab/witness.json" >"$lab/files.txt" <<'PY'
import json, re, sys
photos = json.load(open(sys.argv[1]))['photos']
assert len(photos) == 2 and len({p['id'] for p in photos}) == 2
print('m1-documents.db')
for p in photos:
    assert re.fullmatch(r'[\da-f-]{36}', p['id']) and re.fullmatch(r'[\da-f]{64}', p['media'])
    assert len(p['revisions']) == 2
    print(f"photo-{p['id']}-{p['media']}.jpg")
PY
mkdir "$lab/seed" "$lab/before" "$lab/after"
pull_workspace() {
  local where="$1" out="$2" f
  # The storage contract uses TRUNCATE. Do not ignore a nonempty sidecar.
  for f in -wal -journal -shm; do guest shell "test ! -s '$where/m1-documents.db$f'"; done
  while IFS= read -r f; do guest exec-out cat "$where/$f" >"$out/$f"; test -s "$out/$f"; done <"$lab/files.txt"
}
pull_workspace "$seedFiles" "$lab/seed"

guest install "$lab/m1.apk"
normalFiles="/data/user/0/$normal/files"
guest shell "run-as '$normal' mkdir -p files"
while IFS= read -r file; do
  guest shell -T "run-as '$normal' sh -c 'umask 077; set -C; cat > files/$file'" <"$lab/seed/$file"
done <"$lab/files.txt"
guest shell input keyevent 82
guest shell am start -W -n "$normal/.MainActivity" | tee "$lab/m1-start.txt" | grep -F 'Status: ok'
guest shell am force-stop "$normal"
pull_workspace "$normalFiles" "$lab/before"

# This is an Android update of the actual signed M1 APK, not a reinstall.
guest install -r "$lab/m2.apk"
guest shell am start -W -n "$normal/.MainActivity" | tee "$lab/m2-start.txt" | grep -F 'Status: ok'
deadline=$((SECONDS + 80))
until guest shell uiautomator dump /data/local/tmp/craftplan-window.xml > /dev/null 2>&1 &&
      guest exec-out cat /data/local/tmp/craftplan-window.xml >"$lab/window.xml" &&
      python3 - "$lab/window.xml" <<'PY'
from xml.etree import ElementTree as ET
import sys
nodes = ET.parse(sys.argv[1]).iter('node')
ok = any(n.get('package') == 'cz.craftplan.app' and n.get('content-desc') == 'Menu' for n in nodes)
sys.exit(0 if ok else 1)
PY
do
  ((SECONDS < deadline)) || { echo 'M2 main menu did not appear'; exit 1; }
  sleep 2
done
guest shell am force-stop "$normal"
pull_workspace "$normalFiles" "$lab/after"
python3 .github/scripts/verify-m2-signed-workspace.py "$lab"
printf '%s\n' 'PASS: signed Android update 1266 → 1267; main menu reached; 2 photos and 4 revisions unchanged.' >> "$GITHUB_STEP_SUMMARY"
