#!/bin/bash
set -euo pipefail
app=$1
out=$2
mkdir -p "$out"
udid="${SIMULATOR_ID:?Start an iPhone Simulator first}"
xcrun simctl bootstatus "$udid" -b
xcrun simctl install "$udid" "$app"
xcrun simctl launch --stdout="$RUNNER_TEMP/field.log" --stderr="$RUNNER_TEMP/field.err" "$udid" dev.indoormap.capture --verify-capture
folder=$(xcrun simctl get_app_container "$udid" dev.indoormap.capture data)/Documents
for i in {1..60}; do
  if [[ -s "$folder/result.txt" ]]; then break; fi
  sleep 1
done
xcrun simctl io "$udid" screenshot "$out/camera.png"
cat "$RUNNER_TEMP/field.err" || true
cat "$folder/result.txt"
grep -qx OK "$folder/result.txt"
cp "$folder"/*.zip "$out"/
python3 ios/Tests/verify.py "$out"
xcrun simctl shutdown "$udid"
