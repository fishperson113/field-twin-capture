#!/bin/bash
set -euo pipefail
app=$1
out=$2
mkdir -p "$out"
udid=$(xcrun simctl list devices available -j | python3 -c '
import sys,json
rows=json.load(sys.stdin)["devices"]
print(next(d["udid"] for runtime in sorted(rows, reverse=True) if ".iOS-" in runtime for d in rows[runtime] if d["name"].startswith("iPhone")))')
xcrun simctl boot "$udid"
xcrun simctl bootstatus "$udid" -b
xcrun simctl install "$udid" "$app"
xcrun simctl launch --stdout=/tmp/field.log --stderr=/tmp/field.err "$udid" dev.indoormap.capture --verify-capture
folder=$(xcrun simctl get_app_container "$udid" dev.indoormap.capture data)/Documents
for i in {1..60}; do
  if [[ -s "$folder/result.txt" ]]; then break; fi
  sleep 1
done
xcrun simctl io "$udid" screenshot "$out/camera.png"
cat /tmp/field.err || true
cat "$folder/result.txt"
grep -qx OK "$folder/result.txt"
cp "$folder"/*.zip "$out"/
python3 ios/Tests/verify.py "$out"
xcrun simctl shutdown "$udid"
