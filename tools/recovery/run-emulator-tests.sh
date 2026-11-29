#!/usr/bin/env bash
# 与 PowerShell 入口相同，仅允许独立验证包和固定模拟器。
set -euo pipefail
serial=emulator-5562
app_id=com.blitz.downloader.recoveryvalidation
expected_cert=84e3c4e7fe4a940f2ef74efe2186e400f5492267ef4e86ff84c3ed8532539436
root="$(cd "$(dirname "$0")/../.." && pwd)"
sdk="${ANDROID_HOME:?请配置 ANDROID_HOME}"
adb="$sdk/platform-tools/adb"
bt="$sdk/build-tools/36.0.0"
runner=com.blitz.downloader.RecoveryValidationRunner
classes="${1:-com.blitz.downloader.data.ListPageRecoveryFlowTest,com.blitz.downloader.data.RecoveryWorkflowTest}"
[[ "$("$adb" -s "$serial" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || { echo "需要固定的 emulator-5562 模拟器" >&2; exit 1; }
# 固定本次待验收的字节，避免另一个 Gradle 构建在校验和安装之间覆盖 APK。
tmp="$(mktemp -d)"
trap 'rm -f "$tmp/app.apk" "$tmp/test.apk"; rmdir "$tmp"' EXIT
cp "$root/app/build/outputs/apk/debug/app-debug.apk" "$tmp/app.apk"
cp "$root/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk" "$tmp/test.apk"
check_apk() {
    local apk="$1" pkg="$2" badging cert
    badging="$("$bt/aapt" dump badging "$apk")"
    [[ "$badging" == "package: name='$pkg'"* ]] || { echo "验证包名不符" >&2; return 1; }
    cert="$("$bt/apksigner" verify --print-certs "$apk")"
    grep -Fx "Signer #1 certificate SHA-256 digest: $expected_cert" <<<"$cert" >/dev/null
}
check_apk "$tmp/app.apk" "$app_id"
check_apk "$tmp/test.apk" "$app_id.test"
manifest="$("$bt/aapt" dump xmltree "$tmp/test.apk" AndroidManifest.xml)"
grep -F "=\"$app_id\" (Raw: \"$app_id\")" <<<"$(grep 'android:targetPackage' <<<"$manifest")" >/dev/null
"$adb" -s "$serial" install -r "$tmp/app.apk"
"$adb" -s "$serial" install -r "$tmp/test.apk"
result="$("$adb" -s "$serial" shell am instrument -w -e class "$classes" "$app_id.test/$runner")"
echo "$result"
grep -Eq '^OK \([0-9]+ tests?\)' <<<"$result"
