#!/usr/bin/env bash
# Build the standalone, non-debuggable phone app. See docs/dev/OPEN_GYM_LAB.md.
set -euo pipefail
umask 077
root=$(cd "$(dirname "$0")/../.." && pwd)
cd "$root/frontend"
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK directory}"
: "${JAVA_HOME:?Set JAVA_HOME to JDK 21}"
export PATH="$JAVA_HOME/bin:$PATH"
export CAPACITOR_TELEMETRY_DISABLED=1
unset APP_MEDIA_DIR
[[ $(node -v) == v22.* ]] || { echo 'Expected Node 22' >&2; exit 1; }
[[ $(javac -version) == 'javac 21.'* ]] || { echo 'Expected JDK 21' >&2; exit 1; }
test -s "$ANDROID_HOME/platforms/android-36/android.jar"
test -x "$ANDROID_HOME/build-tools/35.0.0/apksigner"
command -v unzip >/dev/null
# This repository has an older official wrapper JAR driving the 8.14.3 distribution.
echo '2db75c40782f5e8ba1fc278a5574bab070adccb2d21ca5a6e5ed840888448046  android/gradle/wrapper/gradle-wrapper.jar' | sha256sum -c -

npm ci --no-audit --no-fund
npm run build:mobile
cd android
./gradlew --no-daemon --max-workers=3 :telemetry:test :app:testOfflineDebugUnitTest \
    :app:testOfflineLabUnitTest :app:assembleOfflineLab
apk="$PWD/app/build/outputs/apk/offline/lab/app-offline-lab.apk"
"$root/scripts/android/check-lab.sh" "$apk"
sha256sum "$apk"
