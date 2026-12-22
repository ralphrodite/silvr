#!/usr/bin/env bash
# One adb clip develop on the phone (docs/plan-faster-clip-develop.md): logs the heat and the app
# in front at the start and end, starts the develop, waits for its end and saves its log.
# Needs `adb shell setprop debug.silvr.video 1` once and Silvr installed.
# Usage: tools/dev/clip-develop-run.sh <name> [extra am-start args, e.g. --ei silvr.frames 120 --ez silvr.checksum true]
# Logs go to $OUT (default build/clip-runs): <name>.log (SilvrClip and NegsEngine), <name>.heat,
# and <name>.crc (frame index and CRC, when the develop logged them).
ADB="${ADB:-adb}"
OUT=${OUT:-build/clip-runs}
mkdir -p "$OUT"
name=$1; shift
heat() {
  echo "$1 $(date +%T) thermal $($ADB shell dumpsys thermalservice | grep -m1 'Thermal Status' | tr -d '\r') battery $($ADB shell dumpsys battery | grep -m1 temperature | tr -d '\r ') focus $($ADB shell dumpsys window | grep -m1 mCurrentFocus | tr -d '\r' | sed 's/.* //')"
}
heat start | tee "$OUT/$name.heat"
$ADB logcat -c
$ADB shell am start -f 0x20000000 -n app.silvr/.MainActivity --es silvr.video develop "$@" >/dev/null 2>&1
until $ADB logcat -d -s SilvrClip:* | grep -qE "clip develop done|clip develop failed|clip develop: "; do sleep 3; done
sleep 2
heat end | tee -a "$OUT/$name.heat"
$ADB logcat -d -s SilvrClip:* NegsEngine:* > "$OUT/$name.log"
grep -o "frame [0-9]*/[0-9]* (index [0-9]*).*crc [0-9a-f]*" "$OUT/$name.log" \
  | sed -E 's/frame [0-9]+\/[0-9]+ \(index ([0-9]+)\).*crc ([0-9a-f]+)/\1 \2/' | sort -n > "$OUT/$name.crc"
[ -s "$OUT/$name.crc" ] || rm -f "$OUT/$name.crc"
grep -E "clip develop|develop start" "$OUT/$name.log"
