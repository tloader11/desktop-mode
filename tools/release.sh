#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Builds the Desktop Modus APK and collects what one GitHub release needs in dist/:
#   desktop-modus-<version>.apk          the app (contains termux-va, GPL-3.0)
#   termux-va-0.1.0-source.tar.gz        termux-va's corresponding source (GPL-3.0 section 6)
#   SHA256SUMS
# Then upload all three to the same release, on the repository's Releases page or with the GitHub CLI:
#   gh release create v<version> dist/* --title "Desktop Modus <version>"
# Run from anywhere: tools/release.sh
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
app="$root/prepare-desktop-modus"
tva="$root/downloads/termux-va"
src_name=termux-va-0.1.0-source.tar.gz
src_url=https://github.com/lfdevs/termux-va/archive/refs/tags/0.1.0.tar.gz
src_sha256=6679a8621c31b7cbdeafeec00058a8e5800c5a77f55899efca36325151fa3a50

sha256() { sha256sum "$1" | cut -d' ' -f1; }

# termux-va's source must ship with every APK that contains its binaries.
if [ ! -f "$tva/$src_name" ]; then
	echo "Downloading $src_name"
	mkdir -p "$tva"
	curl -fsSL -o "$tva/$src_name" "$src_url"
fi
[ "$(sha256 "$tva/$src_name")" = "$src_sha256" ] || { echo "checksum mismatch: $tva/$src_name" >&2; exit 1; }

version=$(sed -n "s/.*versionName = '\(.*\)'.*/\1/p" "$app/app/build.gradle")
[ -n "$version" ] || { echo "versionName not found in app/build.gradle" >&2; exit 1; }

echo "Building Desktop Modus $version"
cd "$app"
if [ -f gradlew.bat ] && [ "${OS:-}" = "Windows_NT" ]; then ./gradlew.bat -q :app:assembleDebug; else ./gradlew -q :app:assembleDebug; fi
apk="$app/app/build/outputs/apk/debug/app-debug.apk"

# An APK with termux-va inside needs its license next to the binaries (bundled by the build).
# The listing is read once: `unzip | grep -q` fails under pipefail when grep exits early.
listing=$(unzip -l "$apk")
if grep -q 'assets/termux-va$' <<<"$listing"; then
	grep -q 'assets/termux-va-LICENSE.txt' <<<"$listing" || { echo "termux-va bundled without its license" >&2; exit 1; }
	with_tva=yes
else
	with_tva=no
fi

dist="$root/dist"
rm -rf "${dist:?}"
mkdir -p "$dist"
cp "$apk" "$dist/desktop-modus-$version.apk"
[ "$with_tva" = yes ] && cp "$tva/$src_name" "$dist/"
(cd "$dist" && sha256sum -- * > SHA256SUMS)

echo
echo "dist/ (termux-va bundled: $with_tva):"
ls -l "$dist"
echo
echo "Note: this is a debug-signed APK. Upload everything in dist/ to the same release."
