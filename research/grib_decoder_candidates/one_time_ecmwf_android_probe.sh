#!/usr/bin/env bash
set -euo pipefail
mapfile -t apks < <(find forecast/data/build/outputs/apk/androidTest/debug -type f -name '*.apk')
test "${#apks[@]}" -eq 1
apk="${apks[0]}"
python3 - "$apk" <<'PY'
import hashlib, json, sys, zipfile
from pathlib import Path
manifest = json.loads(Path("forecast/data/native/manifest.json").read_text())
with zipfile.ZipFile(sys.argv[1]) as apk:
    expected = {p.replace("jniLibs/", "lib/", 1): v for p, v in manifest["files"].items()
                if p.startswith(("jniLibs/", "assets/"))}
    native = {n for n in apk.namelist() if n.startswith("lib/") and n.endswith(".so")}
    assert native == {p for p in expected if p.startswith("lib/")}, native
    for p, v in expected.items():
        data = apk.read(p)
        assert len(data) == v["bytes"] and hashlib.sha256(data).hexdigest() == v["sha256"], p
    print("ECMWF_APK exact vendored ARM64 libraries and definitions verified")
PY
adb wait-for-device
sdk="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
abis="$(adb shell getprop ro.product.cpu.abilist | tr -d '\r')"
bridge="$(adb shell getprop ro.dalvik.vm.native.bridge | tr -d '\r')"
printf 'ECMWF_RUNTIME sdk=%s abis=%s native_bridge=%s kernel=%s\n' "$sdk" "$abis" "$bridge" "$(adb shell uname -m | tr -d '\r')"
test "$sdk" = 30
[[ ",$abis," == *,arm64-v8a,* ]]
aapt="$ANDROID_HOME/build-tools/37.0.0/aapt"
pkg="$("$aapt" dump badging "$apk" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")"
[[ "$pkg" =~ ^[a-zA-Z0-9_.]+$ ]]
adb install -t --abi arm64-v8a "$apk"
adb shell dumpsys package "$pkg" | tr -d '\r' > "$RUNNER_TEMP/ecmwf-package.txt"
grep -E 'primaryCpuAbi=arm64-v8a' "$RUNNER_TEMP/ecmwf-package.txt"
adb logcat -b crash -c
instrument_status=0
adb shell am instrument -w -r "$pkg/com.sl.meteoone.forecast.data.execution.EcmwfProbeInstrumentation" | tr -d '\r' | tee "$RUNNER_TEMP/ecmwf-instrument.txt" || instrument_status=$?
adb logcat -b main -d -t 2000 -v brief 'MeteoOneEcmwfProbe:I' '*:S'
adb logcat -b crash -d -t 120 -v brief
test "$instrument_status" -eq 0
grep -F 'ECMWF_ANDROID_JNI=PASS nativeDecodes=1 transport=recorded-live-http' "$RUNNER_TEMP/ecmwf-instrument.txt"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$RUNNER_TEMP/ecmwf-instrument.txt"
