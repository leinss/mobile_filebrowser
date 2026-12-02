#!/usr/bin/env bash
# Builds ThumbHelper.java into the dex the desktop app pushes to the phone, and writes it
# Base64-encoded to src/main/composeResources/files/android/thumb-helper.dex.b64.
# Needs a JDK (javac) and the Android SDK: platform android-36 and build-tools with d8.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}}"
android_jar="$sdk/platforms/android-36/android.jar"
d8="$(ls -d "$sdk"/build-tools/*/d8 2>/dev/null | sort -V | tail -1)"
[ -f "$android_jar" ] || { echo "missing $android_jar" >&2; exit 1; }
[ -x "$d8" ] || { echo "no d8 under $sdk/build-tools" >&2; exit 1; }

work="$(mktemp -d)"
trap 'rm -r "$work"' EXIT
mkdir -p "$work/classes" "$work/dex"
javac --release 11 -nowarn -cp "$android_jar" -d "$work/classes" \
  $(find "$here/src" -name '*.java')
"$d8" --min-api 29 --lib "$android_jar" --output "$work/dex" $(find "$work/classes" -name '*.class')
base64 < "$work/dex/classes.dex" > "$repo/src/main/composeResources/files/android/thumb-helper.dex.b64"
echo "wrote src/main/composeResources/files/android/thumb-helper.dex.b64 ($(wc -c < "$work/dex/classes.dex") bytes dex)"
