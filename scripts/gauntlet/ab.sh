#!/bin/bash
# Interleaved comparison on the emulator: ab.sh <name> <blocks> <repeats per block> <task ids> <variant A> <variant B> [run.py flags]
# Writes build/gauntlet/ab/<name>/<variant>-<block>.json. Variants are APK names under build/gauntlet/apk.
set -euo pipefail
cd "$(dirname "$0")/../.."
name=$1 blocks=$2 reps=$3 only=$4 a=$5 b=$6; shift 6
mkdir -p "build/gauntlet/ab/$name"
for block in $(seq "$blocks"); do
    for variant in "$a" "$b"; do
        scripts/gauntlet/install.sh "$variant"
        python3 scripts/gauntlet/run.py --voice --only "$only" --repeat "$reps" --max-calls 8 \
            --out "build/gauntlet/ab/$name/$variant-$block.json" "$@" | grep -E "^(PASS|FAIL)|passed"
    done
done
