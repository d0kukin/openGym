#!/usr/bin/env bash
# Verify the actual APK, including the merged library manifests and variant resources.
set -euo pipefail
apk=${1:?usage: check-lab.sh path/to/app-offline-lab.apk [--debug]}
bt="${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/35.0.0"
id=ch.duartesantos.opengym.offline.lab
fail() { echo "Lab check failed: $*" >&2; exit 1; }

"$bt/apksigner" verify "$apk"
badging=$("$bt/aapt2" dump badging "$apk")
grep -Fq "package: name='$id'" <<<"$badging" || fail 'unexpected application ID'
grep -Fxq "application-label:'openGym Lab'" <<<"$badging" || fail 'unexpected app label'

xml=$("$bt/aapt2" dump xmltree --file AndroidManifest.xml "$apk")
if grep -Eq ':debuggable\([^)]*\)=true' <<<"$xml"; then
    [[ ${2:-} == --debug ]] || fail 'debug builds are for emulator tests only'
else
    [[ $# == 1 ]] || fail 'unexpected build type'
    grep -Eq "versionName='[^']+-lab\.[0-9]+'" <<<"$badging" || fail 'expected a Lab version'
fi
service=$(grep -A2 -F 'ch.duartesantos.opengym.ble.HeartRateService' <<<"$xml" || true)
grep -Eq ':exported\([^)]*\)=false' <<<"$service" || fail 'heart rate service missing or exported'
grep -Eq ':foregroundServiceType\([^)]*\)=0x00000010' <<<"$service" || fail 'expected connectedDevice service'
for p in BLUETOOTH_SCAN BLUETOOTH_CONNECT FOREGROUND_SERVICE_CONNECTED_DEVICE; do
    grep -Fq "'android.permission.$p'" <<<"$badging" || fail "missing $p"
done
grep -Eq ':allowBackup\([^)]*\)=false' <<<"$xml" || fail 'system backup enabled'
grep -Fq '"ch.duartesantos.opengym.IconDefault"' <<<"$xml" || fail 'no launcher alias'
if grep -Eq 'android\.permission\.health\.WRITE_|WatchRigReceiver|opengym\.ch|="opengym"' <<<"$xml"; then
    fail 'Health Connect write permission, test receiver or shared link handler'
fi
providers=$(sed -n 's/.*:authorities([^)]*)="\([^"]*\)".*/\1/p' <<<"$xml")
grep -Fxq "$id.fileprovider" <<<"$providers" || fail 'missing Lab FileProvider'
while IFS= read -r authority; do
    [[ $authority == "$id."* && $authority != *';'* ]] || fail "unexpected authority $authority"
done <<<"$providers"

# Resource optimization renames XML files in release-derived variants.
shortcuts_path=$("$bt/aapt2" dump resources "$apk" | awk '/ xml\/shortcuts$/ { getline; print $3 }')
[[ $shortcuts_path == res/*.xml ]] || fail 'missing launcher shortcuts resource'
shortcuts=$("$bt/aapt2" dump xmltree --file "$shortcuts_path" "$apk")
if grep -Fq 'opengym://' <<<"$shortcuts"; then fail 'shortcut could open the official app'; fi
plugins=$(unzip -p "$apk" assets/capacitor.plugins.json)
grep -Fq 'ch.duartesantos.opengym.ble.LabHeartRatePlugin' <<<"$plugins" || fail 'missing Lab bridge'
CHECK_OFFLINE_SKIP_GRADLE=1 AAPT2="$bt/aapt2" bash "$(dirname "$0")/check-offline.sh" "$apk"
echo "Lab isolation checks passed for $id"
