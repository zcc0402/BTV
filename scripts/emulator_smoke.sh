#!/usr/bin/env bash
set -euo pipefail

ARTIFACTS_DIR="${1:-smoke-artifacts}"
APK_PATH="${2:-app/build/outputs/apk/debug/app-debug.apk}"
PKG="com.bililitetv"
MAIN_ACTIVITY="${PKG}/.ui.MainActivity"

mkdir -p "${ARTIFACTS_DIR}"

echo "=== [1/6] Waiting for device & waking screen ==="
adb wait-for-device
adb shell input keyevent KEYCODE_WAKEUP || true
sleep 2

echo "=== [2/6] Installing Debug APK (${APK_PATH}) ==="
adb install -r -t "${APK_PATH}"

echo "=== [3/6] Clearing logcat & launching ${MAIN_ACTIVITY} ==="
adb logcat -c
adb shell am start -W -n "${MAIN_ACTIVITY}" | tee "${ARTIFACTS_DIR}/launch.txt"
sleep 6

PID1="$(adb shell pidof "${PKG}" | tr -d '\r\n' || true)"
echo "PID after launch: ${PID1}"
adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp" > "${ARTIFACTS_DIR}/focus_01.txt" || true
adb exec-out screencap -p > "${ARTIFACTS_DIR}/01_home_launch.png"

echo "=== [4/6] Simulating TV remote D-pad & OK keys ==="
adb shell input keyevent KEYCODE_DPAD_RIGHT
sleep 1
adb shell input keyevent KEYCODE_DPAD_RIGHT
sleep 1
adb shell input keyevent KEYCODE_DPAD_DOWN
sleep 2
adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp" > "${ARTIFACTS_DIR}/focus_02.txt" || true
adb exec-out screencap -p > "${ARTIFACTS_DIR}/02_dpad_nav.png"

adb shell input keyevent KEYCODE_DPAD_RIGHT
sleep 1
adb shell input keyevent KEYCODE_DPAD_LEFT
sleep 1
adb shell input keyevent KEYCODE_DPAD_CENTER
sleep 3
adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp" > "${ARTIFACTS_DIR}/focus_03.txt" || true
adb exec-out screencap -p > "${ARTIFACTS_DIR}/03_after_ok.png"

# PlayerActivity requires double-BACK (first BACK prompts/dismisses overlay, second exits to MainActivity)
adb shell input keyevent KEYCODE_BACK
sleep 1
adb shell input keyevent KEYCODE_BACK
sleep 2
adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp" > "${ARTIFACTS_DIR}/focus_04.txt" || true
adb exec-out screencap -p > "${ARTIFACTS_DIR}/04_after_back.png"

echo "=== [5/7] Checking process liveness & dumping first-run logcat ==="
PID2="$(adb shell pidof "${PKG}" | tr -d '\r\n' || true)"
echo "PID after remote nav: ${PID2}"
adb logcat -d -v time > "${ARTIFACTS_DIR}/logcat.txt"

echo "=== [6/7] Returning cold-start check (force-stop + relaunch for disk_cache) ==="
adb shell am force-stop "${PKG}"
sleep 1
adb logcat -c
adb shell am start -W -n "${MAIN_ACTIVITY}" | tee "${ARTIFACTS_DIR}/launch_cold2.txt"
sleep 3
PID3="$(adb shell pidof "${PKG}" | tr -d '\r\n' || true)"
echo "PID after returning cold start: ${PID3}"
adb logcat -d -v time > "${ARTIFACTS_DIR}/logcat_cold2.txt"
cat "${ARTIFACTS_DIR}/logcat_cold2.txt" >> "${ARTIFACTS_DIR}/logcat.txt"

echo "=== [7/7] Scanning logcat for crashes / ANRs ==="
# Scope crash detection strictly to BTV (com.bililitetv or its observed PIDs) so unrelated
# Android TV emulator system-service boot exceptions do not cause false positives.
BTV_PID_REGEX=""
for p in ${PID1} ${PID2} ${PID3}; do
  if [[ "${p}" =~ ^[0-9]+$ ]]; then
    if [ -z "${BTV_PID_REGEX}" ]; then
      BTV_PID_REGEX="${p}"
    elif [[ "|${BTV_PID_REGEX}|" != *"|${p}|"* ]]; then
      BTV_PID_REGEX="${BTV_PID_REGEX}|${p}"
    fi
  fi
done

BTV_CRASH_PATTERN="ANR in com\.bililitetv|Process: com\.bililitetv, PID:|(FATAL EXCEPTION|JNI DETECTED ERROR|Fatal signal).*com\.bililitetv"
if [ -n "${BTV_PID_REGEX}" ]; then
  BTV_CRASH_PATTERN="${BTV_CRASH_PATTERN}|(\([[:space:]]*(${BTV_PID_REGEX})\)|pid[[:space:]]+(${BTV_PID_REGEX})\b).*(FATAL EXCEPTION|JNI DETECTED ERROR|Fatal signal)"
fi

{
  echo "PID_AFTER_LAUNCH=${PID1}"
  echo "PID_AFTER_NAV=${PID2}"
  echo "PID_AFTER_COLD2=${PID3}"
  echo "--- SCREENSHOT SIZES ---"
  ls -lh "${ARTIFACTS_DIR}"/*.png || true
  echo "--- PERF METRICS (FIRST COLD START) ---"
  grep -E "TotalTime|WaitTime" "${ARTIFACTS_DIR}/launch.txt" || true
  echo "--- PERF METRICS (RETURNING COLD START) ---"
  grep -E "TotalTime|WaitTime" "${ARTIFACTS_DIR}/launch_cold2.txt" || true
  echo "--- BTV_PERF LOGS ---"
  grep -E "BTV_PERF" "${ARTIFACTS_DIR}/logcat.txt" || true
  echo "--- BTV FATAL / CRASH / ANR MATCHES ---"
  grep -nE "${BTV_CRASH_PATTERN}" "${ARTIFACTS_DIR}/logcat.txt" || true
} | tee "${ARTIFACTS_DIR}/crash_check.txt"

if [ -z "${PID1}" ] || [ -z "${PID2}" ] || [ -z "${PID3}" ]; then
  echo "::error::BTV process was not running during smoke test (PID1='${PID1}', PID2='${PID2}', PID3='${PID3}')"
  exit 1
fi

for img in 01_home_launch.png 02_dpad_nav.png 03_after_ok.png 04_after_back.png; do
  if [ ! -s "${ARTIFACTS_DIR}/${img}" ]; then
    echo "::error::Missing or empty screenshot: ${img}"
    exit 1
  fi
done

if grep -qE "${BTV_CRASH_PATTERN}" "${ARTIFACTS_DIR}/logcat.txt"; then
  echo "::error::Crash or ANR detected in logcat for com.bililitetv! See ${ARTIFACTS_DIR}/logcat.txt"
  exit 1
fi

echo "=== Smoke test PASSED with zero crashes ==="
