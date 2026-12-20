#!/usr/bin/env bash
# Offline JVM comparison, using only the published AARs. No change to the app's classpath.
set -euo pipefail
umask 077
probe=$(cd -- "$(dirname -- "$0")" && pwd)
src="$probe/../../../frontend/android/telemetry/src/main/java/ch/duartesantos/opengym/telemetry"
cache=${1:-"${XDG_CACHE_HOME:-$HOME/.cache}/openGym-Lab"}
platform=${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK}/platforms/android-36/android.jar
[[ -r "$platform" ]] || { echo 'Android SDK platform 36 is required' >&2; exit 2; }
work=$(mktemp -d)
trap 'rm -r -- "$work"' EXIT

extract_jar() {
    local name=$1 expected=$2
    local source="$cache/$name-2.11.0.aar"
    [[ -f "$source" ]] || { echo "Missing $name-2.11.0.aar. See INTEGRATIONS.md" >&2; exit 2; }
    cp -- "$source" "$work/$name.aar"
    local digest
    digest=$(sha256sum < "$work/$name.aar")
    [[ ${digest%% *} == "$expected" ]] || { echo "Unexpected SHA-256 for $name" >&2; exit 2; }
    unzip -p "$work/$name.aar" classes.jar > "$work/$name.jar"
}
extract_jar ble ea61ef4f64b97bb80d34b4eb2a8923370570d506a301a3411be5af017e477220
extract_jar ble-common ab173a1c3cae215a1c4fdfb77362a37047dc46227a2e88a14a1c8033ea31d74e

classpath="$work/ble.jar:$work/ble-common.jar:$platform"
javac -proc:none -cp "$classpath" -d "$work" "$src/Hrm.java" "$probe/NordicCheck.java"
java -cp "$work:$classpath" NordicCheck
