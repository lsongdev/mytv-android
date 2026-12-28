#!/usr/bin/env bash
# Capture one Android TV performance checkpoint with an explicit ADB target.
set -euo pipefail

if [[ $# != 3 ]]; then
    echo "Usage: $0 SERIAL {cold-start|playing|channel-change|catalog-pages|background|resume} OUTPUT_DIR" >&2
    exit 2
fi

serial=$1
scenario=$2
output_dir=$3
package=me.lsong.mytv
adb_command=("${ADB:-adb}" -s "$serial")

case "$scenario" in
    cold-start|playing|channel-change|catalog-pages|background|resume) ;;
    *) echo "Unknown checkpoint: $scenario" >&2; exit 2 ;;
esac

if [[ $("${adb_command[@]}" get-state) != device ]]; then
    echo "ADB target is unavailable: $serial" >&2
    exit 1
fi

mkdir -p "$output_dir"
checkpoint=$(mktemp -d "$output_dir/$scenario.XXXXXX")
date -u '+%Y-%m-%dT%H:%M:%SZ' > "$checkpoint/time.txt"

if [[ $scenario == cold-start ]]; then
    "${adb_command[@]}" shell am start -W -S -n "$package/.MainActivity" > "$checkpoint/start.txt"
fi

"${adb_command[@]}" shell dumpsys meminfo "$package" > "$checkpoint/meminfo.txt"
"${adb_command[@]}" shell dumpsys gfxinfo "$package" framestats > "$checkpoint/gfxinfo.txt"
pid=$("${adb_command[@]}" shell pidof -s "$package" | tr -d '\r' || true)
if [[ $pid =~ ^[0-9]+$ ]]; then
    "${adb_command[@]}" logcat -d --pid="$pid" -s 'MyTVPlayback:I' '*:S' > "$checkpoint/media3-buffer.txt"
    "${adb_command[@]}" logcat -d --pid="$pid" -s 'EventLogger:D' '*:S' |
        awk '/renderedFirstFrame|droppedFrames|state.*BUFFERING/' > "$checkpoint/media3.txt"
fi

awk '/Java Heap:|Native Heap:|Graphics:|TOTAL PSS:/' "$checkpoint/meminfo.txt"
echo "Checkpoint saved in $checkpoint"
