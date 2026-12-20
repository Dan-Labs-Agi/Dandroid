#!/bin/sh
# Download the QVAC Android vision SDK (a Maven repo ZIP, not on Maven Central), verify it and unpack it
# into third_party/qvac-maven, where settings.gradle.kts looks for it.
set -e
cd "$(dirname "$0")/.."
version=0.27.0
base=https://github.com/tetherto/qvac/releases/download/sdk-v$version
zip=qvac-sdk-android-vision-$version-maven.zip
tmp=$(mktemp -d)
curl -fsSL -o "$tmp/$zip" "$base/$zip"
curl -fsSL -o "$tmp/SUMS" "$base/qvac-sdk-kotlin-$version-SHA256SUMS"
expected=$(grep "$zip" "$tmp/SUMS" | cut -d' ' -f1)
actual=$(sha256sum "$tmp/$zip" | cut -d' ' -f1)
test "$expected" = "$actual" || { echo "Checksum mismatch for $zip" >&2; exit 1; }
rm -rf third_party/qvac-maven && mkdir -p third_party/qvac-maven
unzip -q "$tmp/$zip" -d third_party/qvac-maven
rm -rf "$tmp"
echo "QVAC $version ready in third_party/qvac-maven"
