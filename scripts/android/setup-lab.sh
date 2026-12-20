#!/usr/bin/env bash
# User-local tools for Linux x86_64. No system packages, shell profiles or keys are changed.
set -euo pipefail
umask 077
[[ $(uname -sm) == 'Linux x86_64' ]] || { echo 'Expected Linux x86_64' >&2; exit 1; }
: "${JAVA_HOME:?Set JAVA_HOME to a JDK 21 installation}"
export PATH="$JAVA_HOME/bin:$PATH"
[[ $(javac -version) == 'javac 21.'* ]] || { echo 'Expected JDK 21' >&2; exit 1; }
for tool in curl tar xz unzip sha256sum; do command -v "$tool" >/dev/null; done
home=${LAB_HOME:-"$HOME/.local/share/opengym-lab"}
mkdir -p "$home"
home=$(cd "$home" && pwd)
export ANDROID_HOME="$home/sdk"
node="node-v22.24.0-linux-x64"
cli="$ANDROID_HOME/cmdline-tools/19.0"
tmp=$(mktemp -d "$home/.setup.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"

if [[ ! -x $home/$node/bin/node ]]; then
    curl -fsSL --retry 3 "https://nodejs.org/dist/v22.24.0/$node.tar.xz" -o node.tar.xz
    echo 'd97f6cf3dcda8aac8401ffc168b0e6b6debb387a10816752e40e4bc88de33fa2  node.tar.xz' | sha256sum -c -
    tar -xJf node.tar.xz
    mv -T "$node" "$home/$node"
fi
if [[ ! -x $cli/bin/sdkmanager ]]; then
    curl -fsSL --retry 3 https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip -o tools.zip
    echo '7ec965280a073311c339e571cd5de778b9975026cfcbe79f2b1cdcb1e15317ee  tools.zip' | sha256sum -c -
    unzip -q tools.zip
    mkdir -p "$ANDROID_HOME/cmdline-tools"
    mv -T cmdline-tools "$cli"
fi
"$cli/bin/sdkmanager" --sdk_root="$ANDROID_HOME" 'platforms;android-36' 'build-tools;35.0.0' 'platform-tools'
test -s "$ANDROID_HOME/platforms/android-36/android.jar"
test -x "$ANDROID_HOME/build-tools/35.0.0/aapt2"
test -x "$ANDROID_HOME/platform-tools/adb"
printf "export ANDROID_HOME=%q\nexport PATH=%q:\"\$PATH\"\n" \
    "$ANDROID_HOME" "$home/$node/bin:$ANDROID_HOME/platform-tools:$cli/bin" > "$home/env.sh"
printf 'Source %q to use these tools.\n' "$home/env.sh"
