#!/bin/sh
# Copy Sico-GUI-2B and its projector into the debug app's private storage over adb.
# Usage: scripts/push-model.sh <dir containing Sico-GUI-2B-Q4_K_M.gguf and mmproj-Q8_0.gguf>
set -e
export MSYS_NO_PATHCONV=1
dir=${1:-$HOME/tools/models}
pkg=com.dandroid.debug
for f in Sico-GUI-2B-Q4_K_M.gguf mmproj-Q8_0.gguf; do
  adb push "$dir/$f" "/data/local/tmp/$f"
  adb shell chmod 644 "/data/local/tmp/$f"
  adb shell "run-as $pkg sh -c 'mkdir -p files/models && cp /data/local/tmp/$f files/models/$f'"
  adb shell rm "/data/local/tmp/$f"
done
adb shell run-as $pkg ls -l files/models
