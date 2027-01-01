#!/usr/bin/env bash
# Disposable emulator only. The generated key is synthetic, never published or reused.
set -euo pipefail
: "${RUNNER_TEMP:?}" "${ANDROID_HOME:?}"
repo=$(cd "$(dirname "$0")/../.." && pwd)
# This script is run from repository root with tools/android/ files.
work=$(mktemp -d "$RUNNER_TEMP/sms-read-signing.XXXXXX")
chmod 700 "$work"
trap 'rm -rf -- "$work"' EXIT
export SMS_READ_KEYSTORE_PASSWORD="$(openssl rand -hex 32)"
export SMS_READ_KEY_PASSWORD="$SMS_READ_KEYSTORE_PASSWORD"
keytool -genkeypair -noprompt -storetype PKCS12 -keystore "$work/test.p12" \
  -alias sms-read -dname 'CN=SMS Read CI Disposable' -keyalg RSA -keysize 2048 -validity 365 \
  -storepass:env SMS_READ_KEYSTORE_PASSWORD -keypass:env SMS_READ_KEY_PASSWORD
cert=$(keytool -exportcert -keystore "$work/test.p12" -storetype PKCS12 -alias sms-read \
  -storepass:env SMS_READ_KEYSTORE_PASSWORD | sha256sum | cut -d' ' -f1)
bt="$ANDROID_HOME/build-tools/35.0.0"
old="$RUNNER_TEMP/sms-read-upgrade-old.apk"
new="$repo/mobile/android/app/build/outputs/apk/release/app-release-unsigned.apk"
testapk="$repo/mobile/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
oldcode=$("$bt/aapt" dump badging "$old" | sed -n "s/^package:.* versionCode='\([0-9]*\)'.*/\1/p")
newcode=$("$bt/aapt" dump badging "$new" | sed -n "s/^package:.* versionCode='\([0-9]*\)'.*/\1/p")
test "$newcode" -gt "$oldcode"
sign() {
  python3 "$repo/tools/android/sign_android_apk.py" --input "$1" --output "$2" \
    --keystore "$work/test.p12" --build-tools "$bt" \
    --expected-sha256 "$(sha256sum "$1" | cut -d' ' -f1)" --expected-cert "$3"
}
# A correct signature is insufficient if it does not match the pinned certificate.
if sign "$new" "$work/wrong-cert.apk" "$(printf '%064d' 0)"; then
  echo 'Wrong certificate was unexpectedly accepted' >&2; exit 1
fi
test ! -e "$work/wrong-cert.apk"
sign "$old" "$work/old.apk" "$cert"
sign "$new" "$work/new.apk" "$cert"
# Instrumentation APK must have the same signer as the non-debuggable target app.
"$bt/apksigner" sign --ks "$work/test.p12" --ks-type PKCS12 --ks-key-alias sms-read \
    --ks-pass env:SMS_READ_KEYSTORE_PASSWORD --key-pass env:SMS_READ_KEY_PASSWORD \
    --out "$work/test.apk" "$testapk"
"$bt/apksigner" verify "$work/test.apk"
unset SMS_READ_KEYSTORE_PASSWORD SMS_READ_KEY_PASSWORD
adb -s emulator-5554 uninstall com.smsread.app.test || true
adb -s emulator-5554 uninstall com.smsread.app
adb -s emulator-5554 install "$work/old.apk"
adb -s emulator-5554 install "$work/test.apk"
instrument() {
  adb -s emulator-5554 shell am instrument -w \
    -e class com.smsread.app.data.UpgradeRetentionTest -e upgradePhase "$1" \
    com.smsread.app.test/androidx.test.runner.AndroidJUnitRunner | tee "$work/$1.txt"
  grep -F 'OK (1 test)' "$work/$1.txt"
}
instrument seed
adb -s emulator-5554 install -r "$work/new.apk"
adb -s emulator-5554 shell dumpsys package com.smsread.app | grep "versionCode=$newcode "
instrument verify
adb -s emulator-5554 shell am start -W -n com.smsread.app/.MainActivity | tee "$work/launch.txt"
grep -Eq '^Status: ok' "$work/launch.txt"
sleep 3
adb -s emulator-5554 shell pidof com.smsread.app
echo 'Same-certificate version upgrade retained encrypted transaction and currency preferences.'
