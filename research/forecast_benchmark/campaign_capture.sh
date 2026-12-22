#!/usr/bin/env bash
set -euo pipefail

[[ "${M6_SLOT_DATE:?}" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]]
test "$(date -u +%F)" = "$M6_SLOT_DATE"
test "$(uname -m)" = aarch64
mapfile -t apks < <(find "$RUNNER_TEMP/refresh-probe-apk" -type f -name '*.apk')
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
    print("REFRESH_APK exact vendored ARM64 libraries and definitions verified")
PY

android_image="redroid/redroid@sha256:c815ac1b1d5bd0a099b74c3e3e0eeea3b32bed8d7ab1f788c20fb74e35891716"
container=meteoone-refresh-arm64
serial=127.0.0.1:5555

if ! grep -qw binder /proc/filesystems; then
  sudo modprobe binder_linux devices=binder,hwbinder,vndbinder
fi
docker pull --platform linux/arm64 "$android_image"
test "$(docker image inspect --format '{{.Architecture}}' "$android_image")" = arm64
docker run --detach --rm --privileged --network bridge --name "$container" \
  "$android_image" androidboot.use_memfd=true androidboot.redroid_gpu_mode=guest

adb_server() {
  sudo nsenter --target "$container_pid" --net -- /usr/bin/adb -P 5038 "$@"
}

cleanup() {
  local exit_status=$?
  if (( exit_status != 0 )); then
    docker logs --tail 80 "$container" 2>&1 || true
  fi
  if [[ -n "${container_pid:-}" ]]; then
    adb_server kill-server >/dev/null 2>&1 || true
  fi
  docker stop --time 5 "$container" >/dev/null 2>&1 || true
}
trap cleanup EXIT

container_pid="$(docker inspect --format '{{.State.Pid}}' "$container")"
[[ "$container_pid" =~ ^[1-9][0-9]*$ ]]
sudo nsenter --target "$container_pid" --net -- ip link set lo up
adb_server start-server
device() {
  adb_server -s "$serial" "$@"
}

booted=
for attempt in $(seq 1 36); do
  adb_server connect "$serial" >/dev/null 2>&1 || true
  booted="$(device shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
  if [[ "$booted" = 1 ]]; then
    break
  fi
  sleep 5
done
test "$booted" = 1

sdk="$(device shell getprop ro.build.version.sdk | tr -d '\r')"
abi="$(device shell getprop ro.product.cpu.abi | tr -d '\r')"
bridge="$(device shell getprop ro.dalvik.vm.native.bridge | tr -d '\r')"
kernel="$(device shell uname -m | tr -d '\r')"
printf 'REFRESH_RUNTIME sdk=%s abi=%s native_bridge=%s kernel=%s\n' "$sdk" "$abi" "${bridge:-unset}" "$kernel"
test "$sdk" = 33
test "$abi" = arm64-v8a
test "$kernel" = aarch64
[[ -z "$bridge" || "$bridge" = 0 ]]

pkg=com.sl.meteoone.forecast.repository.test
device install -t --abi arm64-v8a "$apk"
device shell dumpsys package "$pkg" | tr -d '\r' > "$RUNNER_TEMP/refresh-package.txt"
grep -E 'primaryCpuAbi=arm64-v8a' "$RUNNER_TEMP/refresh-package.txt"
instrument_status=0
device shell am instrument -w -r -e slot_date "$M6_SLOT_DATE" "$pkg/com.sl.meteoone.forecast.repository.ProspectiveCampaignCaptureInstrumentation" \
  | tr -d '\r' | tee "$RUNNER_TEMP/refresh-instrument.txt" || instrument_status=$?
if (( instrument_status != 0 )) || ! grep -Fxq 'INSTRUMENTATION_CODE: -1' "$RUNNER_TEMP/refresh-instrument.txt"; then
  device logcat -b crash -d -t 25 -v brief || true
fi
test "$instrument_status" -eq 0
grep -F 'PROSPECTIVE_CAPTURE=PASS' "$RUNNER_TEMP/refresh-instrument.txt"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$RUNNER_TEMP/refresh-instrument.txt"
device exec-out run-as "$pkg" cat files/prospective-capture.json > "$RUNNER_TEMP/prospective-capture.json"
test -s "$RUNNER_TEMP/prospective-capture.json"

