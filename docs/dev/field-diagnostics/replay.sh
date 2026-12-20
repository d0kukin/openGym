#!/usr/bin/env bash
# Compile against the checked-out Android telemetry sources. The export is read only from stdin.
set -euo pipefail
umask 077
probe=$(cd -- "$(dirname -- "$0")" && pwd)
source_dir="$probe/../../../frontend/android/telemetry/src/main/java/ch/duartesantos/opengym/telemetry"
jar=${1:-"${XDG_CACHE_HOME:-$HOME/.cache}/openGym-Lab/json-20240303.jar"}
if [[ ! -f "$jar" ]]; then
    echo 'Missing json-20240303.jar. See docs/dev/field-diagnostics/README.md.' >&2
    exit 2
fi
digest=$(sha256sum < "$jar")
if [[ ${digest%% *} != 3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed ]]; then
    echo 'Unexpected SHA-256 for json-20240303.jar' >&2
    exit 2
fi
classes=$(mktemp -d)
trap 'rm -r -- "$classes"' EXIT
javac -proc:none -cp "$jar" -d "$classes" "$source_dir"/*.java "$probe/ReplayExport.java"
java -cp "$classes:$jar" ReplayExport
