#!/bin/sh
# Copy Sico-GUI-0.8B and its projector into the debug app's private storage over adb.
# Usage: scripts/push-model.sh <dir containing Sico-GUI-0.8B-Q4_K_M.gguf and mmproj-Q8_0.gguf>
set -e
export MSYS_NO_PATHCONV=1
dir=${1:-$HOME/tools/models}
pkg=com.dandroid.debug
dest=files/models/sico-0.8b
for f in Sico-GUI-0.8B-Q4_K_M.gguf mmproj-Q8_0.gguf; do
  adb push "$dir/$f" "/data/local/tmp/$f"
  adb shell chmod 644 "/data/local/tmp/$f"
  adb shell "run-as $pkg sh -c 'mkdir -p $dest && cp /data/local/tmp/$f $dest/$f'"
  adb shell rm "/data/local/tmp/$f"
done
adb shell run-as $pkg ls -l $dest
