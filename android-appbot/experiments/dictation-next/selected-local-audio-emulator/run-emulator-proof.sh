#!/usr/bin/env bash
# Fresh disposable emulator only. No actual user recordings, no device permission changes.
set -euo pipefail
app_apk="${1:?Pass debug APK with selected replay proof}"
test_apk="${2:?Pass runner-specific instrumentation APK}"
model="${3:?Pass local approved model file}"
serial="${ANDROID_SERIAL:?Select disposable emulator explicitly}"
[[ "$serial" =~ ^emulator-[0-9]+$ ]] || { echo "Physical targets refused" >&2; exit 2; }
adb=(adb -s "$serial")
[[ "$("${adb[@]}" shell getprop ro.kernel.qemu | tr -d '\r')" == "1" ]]
[[ "$("${adb[@]}" shell getprop ro.build.version.sdk | tr -d '\r')" == "34" ]]
pkg=kr.kivilab.appbot.debug
testpkg="$pkg.test"
runner=kr.kivilab.appbot.SelectedAudioReplayInstrumentation
# Never clear or replace a prior installed app, even on emulator.
installed="$("${adb[@]}" shell pm list packages | tr -d '\r')"
! grep -Fxq "package:$pkg" <<< "$installed"
! grep -Fxq "package:$testpkg" <<< "$installed"
sha=ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb
[[ "$(sha256sum "$model" | cut -d' ' -f1)" == "$sha" && "$(stat -c %s "$model")" == 190085487 ]]
analyzer="${ANDROID_HOME:?}/cmdline-tools/latest/bin/apkanalyzer"
temp="$(mktemp -d)"; trap 'rm -rf "$temp"' EXIT
"$analyzer" manifest print "$app_apk" > "$temp/app.xml"
"$analyzer" manifest print "$test_apk" > "$temp/test.xml"
python3 - "$temp" <<'PY'
from pathlib import Path
import sys,xml.etree.ElementTree as E
p=Path(sys.argv[1]);ns='{http://schemas.android.com/apk/res/android}'
app=E.parse(p/'app.xml').getroot();test=E.parse(p/'test.xml').getroot()
assert app.attrib['package']=='kr.kivilab.appbot.debug'
activities=app.find('application').findall('activity')
entry=[x for x in activities if x.attrib.get(ns+'name','').endswith('SelectedAudioReplayActivity')]
assert len(entry)==1 and entry[0].attrib[ns+'exported']=='false' and not entry[0].findall('intent-filter')
runner=test.find('instrumentation')
assert runner is not None and runner.attrib[ns+'name']=='kr.kivilab.appbot.SelectedAudioReplayInstrumentation' and runner.attrib[ns+'targetPackage']=='kr.kivilab.appbot.debug'
PY
# Locally synthesized speech only, no external audio.
ffmpeg -v error -f lavfi -i "flite=voice=slt:text='This is a short local test recording.'" -ar 48000 -ac 2 "$temp/wk-replay-qa.wav"
ffmpeg -v error -stream_loop 8 -i "$temp/wk-replay-qa.wav" -c:a aac -b:a 128k "$temp/wk-replay-qa.m4a"
# All external connectivity disabled on disposable emulator before app installation.
"${adb[@]}" shell svc wifi disable
"${adb[@]}" shell svc data disable
"${adb[@]}" install "$app_apk"
"${adb[@]}" install "$test_apk"
"${adb[@]}" shell run-as "$pkg" mkdir -p no_backup/offline-models files/selected-replay-fixtures
# Binary input over non-PTY stdin, no broad storage permission/grant.
"${adb[@]}" shell -T "run-as $pkg sh -c 'cat > no_backup/offline-models/$sha.model'" < "$model"
"${adb[@]}" shell run-as "$pkg" sha256sum "no_backup/offline-models/$sha.model" | tr -d '\r' | grep -Fx "$sha  no_backup/offline-models/$sha.model"
for name in wk-replay-qa.wav wk-replay-qa.m4a; do
    "${adb[@]}" shell -T "run-as $pkg sh -c 'cat > files/selected-replay-fixtures/$name'" < "$temp/$name"
    local_sha="$(sha256sum "$temp/$name" | cut -d' ' -f1)"
    "${adb[@]}" shell run-as "$pkg" sha256sum "files/selected-replay-fixtures/$name" | tr -d '\r' | grep -Fx "$local_sha  files/selected-replay-fixtures/$name"
done
"${adb[@]}" shell pm list instrumentation | tr -d '\r' | grep -Fx "instrumentation:$testpkg/$runner (target=$pkg)"
timeout 600 "${adb[@]}" shell am instrument -w -r "$testpkg/$runner" | tee "$temp/proof.log"
awk '
 { sub(/\r$/, "", $0) }
 $0 == "PASS: selected local audio DocumentsUI WAV/M4A baseline cancel privacy" { passes++ }
 /FAIL: selected local audio proof:|^INSTRUMENTATION_FAILED:|^onError:|^INSTRUMENTATION_RESULT: shortMsg=/ { failed=1 }
 /^INSTRUMENTATION_CODE:/ { codes++; if ($0 != "INSTRUMENTATION_CODE: -1") failed=1 }
 NF { last=$0 }
 END { exit !(passes==1 && codes==1 && !failed && last=="INSTRUMENTATION_CODE: -1") }
' "$temp/proof.log"
# Remove only exact known synthetic private fixture copies; MediaStore rows
# were removed by instrumentation. The approved test model may remain until
# the disposable emulator shuts down.
"${adb[@]}" shell run-as "$pkg" rm -f files/selected-replay-fixtures/wk-replay-qa.wav files/selected-replay-fixtures/wk-replay-qa.m4a
echo "Verified selected-local-audio emulator proof"
