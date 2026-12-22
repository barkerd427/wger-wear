#!/usr/bin/env bash
# The CI gate, runnable locally. .github/workflows/ci.yml runs the same steps.
# Needs JDK 21 and an Android SDK (ANDROID_HOME) with platforms;android-37.0 and build-tools.
set -euo pipefail
cd "$(dirname "$0")/.."
./gradlew -p build-logic test
./gradlew :core:test :watch:testDebugUnitTest :watch:lintDebug :watch:assembleDebug
