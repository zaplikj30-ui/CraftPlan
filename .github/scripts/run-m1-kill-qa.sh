#!/usr/bin/env bash
# Run only against an explicitly selected fresh, disposable API 35 emulator
# with the existing Debug app and QA instrumentation already installed.
set -euo pipefail
[[ $# == 3 && $1 =~ ^emulator-[0-9]+$ ]]
serial=$1
report=$2
[[ $3 == --disposable ]]
adb_bin="${ANDROID_HOME:?}/platform-tools/adb"
adb() { timeout 8 "$adb_bin" -s "$serial" "$@"; }
[[ $(adb shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
[[ $(adb shell getprop ro.build.version.sdk | tr -d '\r') == 35 ]]
mkdir -p "$report"
app=cz.craftplan.app
runner=$app.test/androidx.test.runner.AndroidJUnitRunner
class=$app.StorageRuntimeQaTest
producer=
trap 'if [[ -n $producer ]]; then adb shell am force-stop "$app" || true; wait "$producer" || true; fi' EXIT

for phase in before-commit before-ack; do
    nonce=$(python3 -c 'from uuid import uuid4; print(uuid4().hex)')
    dir="cache/kill-qa-$nonce"
    args=(-e craftplanDisposableQa true -e craftplanKillNonce "$nonce" -e craftplanKillPhase "$phase")
    adb shell am force-stop "$app"
    timeout 90 "$adb_bin" -s "$serial" shell am instrument -w -r "${args[@]}" \
        -e class "$class#killProducer" "$runner" >"$report/$phase-producer.log" 2>&1 &
    producer=$!
    observed=
    deadline=$((SECONDS + 35))
    while ((SECONDS < deadline)); do
        observed=$(adb shell run-as "$app" cat "$dir/state" 2>/dev/null | tr -d '\r' || true)
        [[ $observed =~ ^"$phase READY "[1-9][0-9]*" kill-qa-$nonce"$ ]] && break
        kill -0 "$producer"
        sleep 0.2
    done
    [[ $observed =~ ^"$phase READY "([1-9][0-9]*)" kill-qa-$nonce"$ ]]
    old_pid=${BASH_REMATCH[1]}
    [[ $(adb shell pidof "$app" | tr -d '\r') == "$old_pid" ]]
    printf '%s nonce=%s producer_pid=%s\n' "$phase" "$nonce" "$old_pid" | tee "$report/$phase-pids.txt"

    adb shell am force-stop "$app"
    current_pid() { adb shell 'pidof cz.craftplan.app || printf "ABSENT\n"' | tr -d '\r'; }
    deadline=$((SECONDS + 10))
    remaining=$(current_pid)
    while [[ $remaining != ABSENT ]] && ((SECONDS < deadline)); do
        sleep 0.2
        remaining=$(current_pid)
    done
    [[ $remaining == ABSENT ]]
    producer_status=0
    wait "$producer" || producer_status=$?
    producer=
    [[ $producer_status != 124 && $producer_status != 137 ]]
    tr -d '\r' <"$report/$phase-producer.log" | grep -Fx "INSTRUMENTATION_CODE: 0"
    if grep -Eq '^OK \(|^INSTRUMENTATION_STATUS_CODE: 0' "$report/$phase-producer.log"; then
        echo "Producer unexpectedly completed a test" >&2
        exit 1
    fi
    # The producer's finally and cleanup may not have run.
    [[ $(adb shell run-as "$app" cat "$dir/state" | tr -d '\r') == "$observed" ]]

    timeout 90 "$adb_bin" -s "$serial" shell am instrument -w -r "${args[@]}" \
        -e class "$class#killVerifier" "$runner" | tr -d '\r' >"$report/$phase-verifier.log"
    # Raw instrumentation has an overall -1 for runner success, and status 0
    # only for successfully completed individual tests.
    log="$report/$phase-verifier.log"
    [[ $(grep -c '^INSTRUMENTATION_STATUS_CODE: 0$' "$log") == 1 ]]
    grep -Fx "INSTRUMENTATION_STATUS: test=killVerifier" "$log"
    grep -Fx "INSTRUMENTATION_STATUS: class=$class" "$log"
    grep -Fx "INSTRUMENTATION_CODE: -1" "$log"
    if grep -Eq '^INSTRUMENTATION_FAILED|^INSTRUMENTATION_STATUS_CODE: -' "$log"; then
        echo "Verifier reported a failure" >&2
        exit 1
    fi
    result=$(adb shell run-as "$app" cat "$dir/state" | tr -d '\r')
    [[ $result =~ ^"$phase VERIFIED "([1-9][0-9]*)" kill-qa-$nonce"$ ]]
    new_pid=${BASH_REMATCH[1]}
    [[ $new_pid != "$old_pid" ]]
    printf 'verifier_pid=%s\n' "$new_pid" | tee -a "$report/$phase-pids.txt"
done
