#!/usr/bin/env bash
set -euo pipefail
umask 077

# Only the explicitly approved isolated release-check job may use this script.
: "${GITHUB_SHA:?Missing source revision}"
: "${RUNNER_TEMP:?Missing runner temp directory}"
: "${ANDROID_HOME:?Missing Android SDK}"
[[ "$(git rev-parse HEAD)" == "$GITHUB_SHA" ]]
[[ "$(git log -1 --format=%B)" == "[publish m1 release check]" ]]
[[ -z "${CRAFTPLAN_M1_KEYSTORE:-}${CRAFTPLAN_M1_KEYSTORE_PASSWORD:-}${CRAFTPLAN_M1_VERSION_CODE:-}${CRAFTPLAN_M1_KEYSTORE_BASE64:-}" ]]

./gradlew --no-daemon --max-workers=2 -Dorg.gradle.jvmargs="-Xmx4g -XX:MaxMetaspaceSize=1g" --dependency-verification=strict -PcraftplanReleaseCheck=true :app:lintRelease :app:assembleRelease

build_tools="$ANDROID_HOME/build-tools/36.0.0"
unsigned=app/build/outputs/apk/release/app-release-unsigned.apk
out=app/build/outputs/apk/release-check
[[ -f "$unsigned" && ! -e "$out" ]]
key_dir="$(mktemp -d "$RUNNER_TEMP/craftplan-release-check.XXXXXXXX")"
trap 'rm -f "$key_dir/check.p12" "$key_dir/cert.der" "$key_dir/aligned.apk"; rmdir "$key_dir"' EXIT
export RELEASE_CHECK_PASSWORD="$(openssl rand -hex 24)"
keytool -genkeypair -alias craftplan-release-check -keyalg RSA -keysize 2048 -validity 365 -dname "CN=CraftPlan isolated test only" -storetype PKCS12 -keystore "$key_dir/check.p12" -storepass:env RELEASE_CHECK_PASSWORD -keypass:env RELEASE_CHECK_PASSWORD >/dev/null
keytool -exportcert -alias craftplan-release-check -storetype PKCS12 -keystore "$key_dir/check.p12" -storepass:env RELEASE_CHECK_PASSWORD -file "$key_dir/cert.der" >/dev/null
expected="$(sha256sum "$key_dir/cert.der")"
"$build_tools/zipalign" -P 16 -f 4 "$unsigned" "$key_dir/aligned.apk"
mkdir "$out"
apk="$out/CraftPlan-release-check.apk"
"$build_tools/apksigner" sign --ks "$key_dir/check.p12" --ks-type PKCS12 --ks-key-alias craftplan-release-check --ks-pass env:RELEASE_CHECK_PASSWORD --key-pass env:RELEASE_CHECK_PASSWORD --out "$apk" "$key_dir/aligned.apk"
unset RELEASE_CHECK_PASSWORD
"$build_tools/zipalign" -c -P 16 4 "$apk"
signers="$("$build_tools/apksigner" verify --min-sdk-version 33 --verbose --print-certs "$apk")"
actual="$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' <<< "$signers")"
[[ "$actual" == "${expected%% *}" ]]
grep -qx "Number of signers: 1" <<< "$signers"
printf "Source: %s\nSigner SHA-256: %s\n" "$GITHUB_SHA" "$actual" > "$out/verification.txt"
python3 .github/scripts/verify-m1-release-check.py "$apk" "$build_tools" >> "$out/verification.txt"
branch_head="$(git ls-remote origin refs/heads/m1/first-dimension)"
[[ "${branch_head%%$'\t'*}" == "$GITHUB_SHA" ]]
(cd "$out" && sha256sum CraftPlan-release-check.apk > SHA256SUMS.txt)
cat "$out/verification.txt" "$out/SHA256SUMS.txt"
echo "PASS: isolated non-production APK, verified signature and content."
