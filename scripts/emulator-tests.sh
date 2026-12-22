#!/usr/bin/env bash
# Instrumented tests on the wear36 emulator, including SyntheticHrTest against a LOCAL wger dev stack
# (with the `device` measurement source) reachable from the emulator at http://10.0.2.2:8000.
#
#   WGER_E2E_ENV=/path/to/watch-e2e/.env scripts/emulator-tests.sh [gradle args...]
#
# 1. Health Services synthetic providers on, synthetic running started (emulator only).
# 2. A test user is signed in with the device grant (scripts/e2e_token.py); the access token goes to
#    the tests as the `testAccessToken` instrumentation argument (WGER_TEST_ACCESS_TOKEN, read by
#    watch/build.gradle.kts), never printed or put on a command line.
# 3. :watch:connectedDebugAndroidTest. Without WGER_E2E_ENV, SyntheticHrTest is skipped.
# 4. Always: synthetic exercise stopped and the real sensor providers restored.
#
# The e2e suite (WatchE2eTest, Task 13) is driven one method at a time by family-assistant
# scripts/watch-e2e/run.sh:
#   WGER_E2E_METHOD=<method>       runs only WatchE2eTest#<method>; the APKs stay installed afterwards
#                                  (android.injected.androidTest.leaveApksInstalledAfterRun) so the
#                                  per-user e2e database and token store carry over to the next method
#   WGER_E2E_USER=<user>           the local test user (instrumentation argument `testUser`)
#   WGER_E2E_DEVICE_GRANT=true     the test runs the app's device flow; run.sh approves the code
#   WGER_E2E_TOKEN_FILE=<json>     {"access","refresh"} made on the host for this watch (testAccessToken,
#                                  testRefreshToken); read here, never printed or put on a command line
#   WGER_E2E_REPORT=<dir>          the JUnit XML of this run is copied there
# Needs JAVA_HOME (JDK 21) and ANDROID_HOME. Not part of scripts/ci.sh (no emulator in CI).
set -euo pipefail
cd "$(dirname "$0")/.."
ADB="${ANDROID_HOME:?}/platform-tools/adb"
export ANDROID_SERIAL="${ANDROID_SERIAL:-emulator-5554}"
HS=com.google.android.wearable.healthservices

# every instrumented run installs APKs and sends broadcasts: an emulator only, never a real watch.
# This runs before the cleanup trap so not even the cleanup broadcasts can reach another device.
[[ $ANDROID_SERIAL =~ ^emulator-[0-9]+$ ]] &&
  [ "$("$ADB" shell getprop ro.kernel.qemu | tr -d '\r')" = 1 ] ||
  { echo "$ANDROID_SERIAL is not an emulator; refusing the instrumented run" >&2; exit 1; }

cleanup() {
  "$ADB" shell am broadcast -a whs.synthetic.user.STOP_EXERCISE "$HS" >/dev/null || true
  "$ADB" shell am broadcast -a whs.USE_SENSOR_PROVIDERS "$HS" >/dev/null || true
}
trap cleanup EXIT

"$ADB" shell am broadcast -a whs.USE_SYNTHETIC_PROVIDERS "$HS" | grep -q "result=0"
"$ADB" shell am broadcast -a whs.synthetic.user.START_RUNNING "$HS" | grep -q "result=0"
echo "synthetic heart rate: on (running)"

GRADLE_ARGS=("$@")
if [ -n "${WGER_E2E_METHOD:-}" ]; then
  # the e2e suite signs in, posts and keeps data on the device: an emulator only, never a real watch
  [[ $ANDROID_SERIAL =~ ^emulator-[0-9]+$ ]] &&
    [ "$("$ADB" shell getprop ro.kernel.qemu | tr -d '\r')" = 1 ] ||
    { echo "$ANDROID_SERIAL is not an emulator; refusing the e2e suite" >&2; exit 1; }
  export WGER_E2E_TEST_USER="${WGER_E2E_USER:?WGER_E2E_USER is required with WGER_E2E_METHOD}"
  export WGER_E2E_BASE_URL="${WGER_E2E_BASE_URL:-http://10.0.2.2:8000}"
  GRADLE_ARGS+=("-Pandroid.testInstrumentationRunnerArguments.class=io.github.barkerd427.wgerwear.e2e.WatchE2eTest#$WGER_E2E_METHOD"
                "-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true")
fi
RESULTS=watch/build/outputs/androidTest-results/connected
rm -rf "$RESULTS"
status=0
if [ -n "${WGER_E2E_TOKEN_FILE:-}" ]; then
  { read -r WGER_TEST_ACCESS_TOKEN; read -r WGER_TEST_REFRESH_TOKEN; } < <(python3 -c \
    'import json,sys; t=json.load(open(sys.argv[1])); print(t["access"]); print(t.get("refresh",""))' "$WGER_E2E_TOKEN_FILE")
  export WGER_TEST_ACCESS_TOKEN WGER_TEST_REFRESH_TOKEN
  echo "test user token: from WGER_E2E_TOKEN_FILE"
  ./gradlew :watch:connectedDebugAndroidTest "${GRADLE_ARGS[@]}" || status=$?
elif [ -n "${WGER_E2E_DEVICE_GRANT:-}" ]; then
  export WGER_E2E_DEVICE_GRANT
  echo "test user: the app's device flow (approved by the host)"
  ./gradlew :watch:connectedDebugAndroidTest "${GRADLE_ARGS[@]}" || status=$?
elif [ -n "${WGER_E2E_METHOD:-}" ]; then
  echo "test user: already signed in on the watch (an earlier method)"
  ./gradlew :watch:connectedDebugAndroidTest "${GRADLE_ARGS[@]}" || status=$?
elif [ -n "${WGER_E2E_ENV:-}" ]; then
  TOKEN="$(python3 scripts/e2e_token.py "${WGER_E2E_USER:-watchtest}")"
  echo "test user signed in on the local stack"
  WGER_TEST_ACCESS_TOKEN="$TOKEN" ./gradlew :watch:connectedDebugAndroidTest "${GRADLE_ARGS[@]}" || status=$?
else
  echo "WGER_E2E_ENV not set: SyntheticHrTest will be skipped"
  ./gradlew :watch:connectedDebugAndroidTest "${GRADLE_ARGS[@]}" || status=$?
fi
if [ -n "${WGER_E2E_REPORT:-}" ] && [ -d "$RESULTS" ]; then
  mkdir -p "$WGER_E2E_REPORT"
  find "$RESULTS" -name '*.xml' -exec cp {} "$WGER_E2E_REPORT"/ \;
fi
exit "$status"
