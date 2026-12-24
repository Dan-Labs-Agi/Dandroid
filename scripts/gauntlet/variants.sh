#!/bin/bash
# Builds build/gauntlet/apk/<name>.apk for the working tree ("tree") and for the tree with the given
# patches reversed, so two versions can be compared on the same harness. Usage: variants.sh name:patch[,patch] ...
# Example: variants.sh baseline:.gauntlet/patches/r1-idle.patch   (also always builds tree.apk)
set -euo pipefail
cd "$(dirname "$0")/../.."
export JAVA_HOME="${JAVA_HOME:-$PWD/.gradle/dan-qa/jdk/Contents/Home}" ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
mkdir -p build/gauntlet/apk
build() { ./gradlew --offline -q :app:assembleDebug && cp app/build/outputs/apk/debug/app-debug.apk "build/gauntlet/apk/$1.apk"; }
build tree
for spec in "$@"; do
    name=${spec%%:*}; patches=${spec#*:}
    IFS=, read -ra list <<<"$patches"
    for p in "${list[@]}"; do git apply -R "$p"; done
    trap 'for p in "${list[@]}"; do git apply "$p"; done' EXIT
    build "$name"
    for p in "${list[@]}"; do git apply "$p"; done
    trap - EXIT
done
ls -l build/gauntlet/apk
