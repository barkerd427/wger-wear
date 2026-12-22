#!/usr/bin/env bash
# Regenerates docs/screenshots/*.png on the wear36 emulator (Wear OS 6, round, 454x454).
#
#   scripts/screenshots.sh
#
# Runs the instrumented classes in io.github.barkerd427.wgerwear.screenshots:
#   ScreenScreenshotsTest  every app screen composed with fixture state (compose captureToImage)
#   LiveScreenshotsTest    the running app's home, the tile (Wear debug surface) and the idle-prompt
#                          notification (UiAutomation screenshots), signed in with a fake token and the
#                          TestPlans day seeded in the database
# and pulls the PNGs into docs/screenshots. Synthetic data only; no wger server is needed or contacted
# for what is shown. Emulator only (it adds and removes a tile and posts a notification).
# Needs JAVA_HOME (JDK 21) and ANDROID_HOME. Not part of scripts/ci.sh (no emulator in CI).
set -euo pipefail
cd "$(dirname "$0")/.."
ADB="${ANDROID_HOME:?}/platform-tools/adb"
export ANDROID_SERIAL="${ANDROID_SERIAL:-emulator-5554}"
PKG=io.github.barkerd427.wgerwear
DEV="/sdcard/Android/data/$PKG/files/screenshots"
OUT=docs/screenshots

[[ $ANDROID_SERIAL =~ ^emulator-[0-9]+$ ]] && [ "$("$ADB" shell getprop ro.kernel.qemu | tr -d '\r')" = 1 ] ||
  { echo "$ANDROID_SERIAL is not an emulator; refusing" >&2; exit 1; }

"$ADB" shell rm -rf "$DEV"
# The APKs stay installed after the run so the PNGs in the app's external files directory can be pulled.
./gradlew :watch:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.package=io.github.barkerd427.wgerwear.screenshots \
  -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true

mkdir -p "$OUT"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
"$ADB" pull "$DEV" "$tmp/" >/dev/null
cp "$tmp"/screenshots/*.png "$OUT"/
ls "$tmp"/screenshots/*.png | wc -l | xargs echo "PNGs written to $OUT:"
