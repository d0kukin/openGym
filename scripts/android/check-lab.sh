#!/usr/bin/env bash
# Verify the actual APK, including the merged library manifests and variant resources.
set -euo pipefail
apk=${1:?usage: check-lab.sh path/to/app-offline-debug.apk}
bt="${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/35.0.0"
id=ch.duartesantos.opengym.offline.lab
fail() { echo "Lab check failed: $*" >&2; exit 1; }

"$bt/apksigner" verify "$apk"
badging=$("$bt/aapt2" dump badging "$apk")
grep -Fq "package: name='$id'" <<<"$badging" || fail 'unexpected application ID'
grep -Fxq "application-label:'openGym Lab'" <<<"$badging" || fail 'unexpected app label'

xml=$("$bt/aapt2" dump xmltree --file AndroidManifest.xml "$apk")
grep -Eq ':debuggable\([^)]*\)=true' <<<"$xml" || fail 'expected a debug build'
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

shortcuts=$("$bt/aapt2" dump xmltree --file res/xml/shortcuts.xml "$apk")
if grep -Fq 'opengym://' <<<"$shortcuts"; then fail 'shortcut could open the official app'; fi
plugins=$(unzip -p "$apk" assets/capacitor.plugins.json)
[[ -n $plugins ]] || fail 'missing Capacitor plugin list'
CHECK_OFFLINE_SKIP_GRADLE=1 AAPT2="$bt/aapt2" bash "$(dirname "$0")/check-offline.sh" "$apk"
echo "Lab isolation checks passed for $id"
