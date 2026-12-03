#!/usr/bin/env bash
set -eEuo pipefail
phase=argument-validation
trap 'printf "ENOSPC harness stopped: phase=%s line=%s\n" "$phase" "$LINENO" >&2' ERR

[[ $# == 2 && ${GITHUB_ACTIONS:-} == true && ${GITHUB_RUN_ATTEMPT:-} == 1 ]]
[[ ${REQUEST:-} == '[test m1 enospc]' && ${GITHUB_REF:-} == refs/heads/m1/first-dimension ]]
adb=$1
report=$2
[[ $report == emulator-report && -d $report ]]
mapfile -t devices < <("$adb" devices | awk 'NR > 1 && NF {print $1, $2}')
[[ ${#devices[@]} == 1 ]]
read -r serial state <<< "${devices[0]}"
[[ $serial =~ ^emulator-[0-9]+$ && $state == device ]]
export ANDROID_SERIAL="$serial"
guest() { timeout 35 "$adb" -s "$serial" shell "$@"; }

[[ $(guest getprop ro.kernel.qemu) == 1 && $(guest getprop ro.build.version.sdk) == 35 ]]
[[ $(guest getprop ro.debuggable) == 1 ]]
kind=$(guest getprop ro.build.type)
[[ $kind == userdebug || $kind == eng ]]
[[ $(guest getenforce) == Enforcing ]]
printf 'API=35 build=%s SELinux=Enforcing\n' "$kind" >"$report/enospc-isolation.txt"

pkg=cz.craftplan.app
mapfile -t apks < <(find app/build/outputs/apk/debug -type f -name '*.apk' | sort)
[[ ${#apks[@]} == 1 ]]
timeout 90 "$adb" -s "$serial" install -t "${apks[0]}"
# Obtain the exact app cache prefix and existing MCS label. Never change app policy.
base=$(guest "run-as $pkg pwd -P")
[[ $base =~ ^/data/(user/0|data)/cz\.craftplan\.app$ ]]
mount="$base/cache/craftplan-enospc-volume"
token=$(python3 -c 'import secrets; print(secrets.token_hex(16))')
[[ $token =~ ^[a-f0-9]{32}$ ]]
guest "run-as $pkg mkdir -p cache files && run-as $pkg mkdir cache/craftplan-enospc-volume"
uid=$(guest "run-as $pkg id -u")
gid=$(guest "run-as $pkg id -g")
[[ $uid =~ ^[1-9][0-9]{4}$ && $gid =~ ^[1-9][0-9]{4}$ ]]
context=$(guest "run-as $pkg ls -Zd cache/craftplan-enospc-volume" | awk 'NR == 1 {print $1}')
[[ $context =~ ^u:object_r:app_data_file:s0:[c0-9,]+$ ]]
printf 'App UID and private cache label verified (run-as)\n' | tee -a "$report/enospc-isolation.txt"

phase=host-image
tmp=$(mktemp -d "$RUNNER_TEMP/enospc-volume.XXXXXXXX")
image="$tmp/fixture.ext4"
df -Pk "$tmp" | tee -a "$report/enospc-isolation.txt"
[[ $(df -Pk "$tmp" | awk 'END {print $4}') -gt 1048576 ]]
mke2fs -V 2>&1 | tee -a "$report/enospc-isolation.txt"
dd if=/dev/zero of="$image" bs=1M count=32 conv=fsync status=none
mke2fs -t ext4 -F -m 0 -E lazy_itable_init=0,lazy_journal_init=0,nodiscard "$image" |
  tee -a "$report/enospc-isolation.txt"
fallocate -l 32M "$image"
stat -c 'ext4 bytes=%s allocated 512-byte sectors=%b' "$image" | tee -a "$report/enospc-isolation.txt"
[[ $(stat --format=%s "$image") == 33554432 ]]
[[ $(stat --format=%b "$image") -ge 65536 ]]
echo 'Host backing image: preallocated 32 MiB ext4' | tee -a "$report/enospc-isolation.txt"
phase=debug-adbd
timeout 20 "$adb" -s "$serial" root
timeout 35 "$adb" -s "$serial" wait-for-device
for ((attempt=0; attempt<12; attempt++)); do
  [[ $(guest id -u) == 0 ]] && break
  sleep 1
done
[[ $(guest id -u) == 0 && $(guest getenforce) == Enforcing ]]
phase=guest-image
[[ $(guest "df -k /data/local/tmp | tail -n 1 | awk '{print \$4}'") -gt 1048576 ]]
backing=/data/local/tmp/craftplan-fixture.ext4
guest "test ! -e '$backing'"
timeout 35 "$adb" -s "$serial" push "$image" "$backing"
# Everything writable here is disposable guest data. Match the root's app-data label.
guest "ls -l '$backing'; command -v losetup; command -v mount; cat /proc/self/mountinfo | grep ' /data ' " |
  tee -a "$report/enospc-isolation.txt"
phase=guest-loop
loop=$(guest "losetup -f")
[[ $loop =~ ^/dev/(block/)?loop[0-9]+$ ]]
guest "losetup '$loop' '$backing'"
loop_name=${loop##*/}
[[ $(guest "cat /sys/block/$loop_name/loop/backing_file") == "$backing" ]]
[[ $(guest "cat /sys/block/$loop_name/size") == 65536 ]]
phase=guest-mount
guest "mount -t ext4 -o nosuid,nodev,noexec,nodelalloc '$loop' '$mount'"
guest "chown '$uid:$gid' '$mount' && chmod 700 '$mount' && chcon '$context' '$mount'"
guest "run-as $pkg touch '$mount/.craftplan-qa-$token'"
guest "run-as $pkg cat /proc/self/mountinfo" | awk -v p="$mount" '
  $4 == "/" && $5 == p && / - ext4 / && /nodelalloc/ && /nosuid/ && /nodev/ && /noexec/ { print; found++ }
  END { if (found != 1) exit 1 }
' | tee -a "$report/enospc-isolation.txt"
# Independent app UID check. The instrumentation checks st_dev and mount again in its own namespace.
guest "run-as $pkg stat -c '%d %n' '$mount' '$base/cache' '$base/files'" | tee -a "$report/enospc-isolation.txt"
[[ $(guest getenforce) == Enforcing ]]
printf '%s\n' 'Isolation preflight PASS (run-as), no relaxed SELinux policy' | tee -a "$report/enospc-isolation.txt"

phase=instrumentation
expected=.github/scripts/m1-enospc-qa-expected.txt
classes=$(paste -sd, "$expected")
[[ $(wc -l < "$expected") == 2 && -n "$classes" ]]
status=0
./gradlew --no-daemon --dependency-verification strict --no-build-cache --max-workers=2 \
  -Dorg.gradle.jvmargs='-Xmx4g -XX:MaxMetaspaceSize=1g' -PcraftplanAndroidQa=true \
  "-Pandroid.testInstrumentationRunnerArguments.class=$classes" \
  "-Pandroid.testInstrumentationRunnerArguments.craftplanEnospcToken=$token" \
  :app:connectedDebugAndroidTest 2>&1 | tee "$report/enospc-android-test.log" || status=$?
guest logcat -d -v threadtime -s CraftPlanEnospcQA:I '*:S' >"$report/enospc-logcat.txt"
[[ $(guest getenforce) == Enforcing ]]
printf '%s\n' 'End of run: SELinux=Enforcing' | tee -a "$report/enospc-isolation.txt"
(( status == 0 )) || exit "$status"
python3 .github/scripts/check-m1-qa-results.py app/build/outputs/androidTest-results/connected "$expected"
[[ $(grep -c 'bounded filesystem: actual ENOSPC=28 bavail=0' "$report/enospc-logcat.txt") == 2 ]]
grep -E 'media phase=PHOTO_STAGE_(CREATE|WRITE|SYNC) appErrno=28$' "$report/enospc-logcat.txt"
grep -F 'room phase=REVISION_WRITE sqliteCode=13 autosave=UNCERTAIN' "$report/enospc-logcat.txt"
echo 'ENOSPC runtime evidence PASS'
