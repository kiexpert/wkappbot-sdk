#!/usr/bin/env bash
# Runs on the runner beside a booted emulator: which system program breaks on Hangul bytes, and what the gate answers.
set -u
adb wait-for-device
cat > /tmp/p.sh <<'EOF'
k='rm 한글 김철수 저장'
echo "sdk $(getprop ro.build.version.sdk) $(getprop ro.product.cpu.abi)"; toybox --version
r() { n="$1"; shift; o="$(printf '%s' "$k" | "$@" 2>&1)"; c=$?; echo "ROW $n rc=$c [$o]"; }
r tr-newline tr '\n\r' '  '
r tr-lower tr 'A-Z' 'a-z'
r grep-Eiq grep -Eiq -- '(^|[;&|][[:space:]]*)(rm|cp)[[:space:]]'
r grep-Eio-none grep -Eio -- '-e(nc)?[[:space:]]+[A-Za-z0-9+/=]{20,}'
r sed-y sed 'y/ABCDEFGHIJKLMNOPQRSTUVWXYZ/abcdefghijklmnopqrstuvwxyz/'
r sed-s sed -E 's/rm/RM/g'
typeset -l low="$k ABC"; echo "ROW typeset-l rc=$? [$low]"
for i in 1 2 3 4 5; do printf '%s' "$k" | tr 'A-Z' 'a-z' >/dev/null 2>&1; echo "again tr-lower rc=$?"; done
EOF
adb push /tmp/p.sh /data/local/tmp/p.sh >/dev/null
adb shell sh /data/local/tmp/p.sh
adb logcat -d | grep -i -E "fatal signal|toybox" | tail -n 5
for v in 1.0.19 1.2.9; do
  mkdir -p "/tmp/g$v" && (cd "/tmp/g$v" && npm pack "wkappbot-code@$v" >/dev/null 2>&1 && tar xzf ./*.tgz && tar xzf package/harness/wk-harness-min.tar.gz ./tools/wkharness-lite.sh)
  g="$(find "/tmp/g$v" -name wkharness-lite.sh | head -n 1)"
  echo "GATE $v file=${g:-none}"
  [ -n "$g" ] || continue
  adb shell mkdir -p "/data/local/tmp/g$v/tools"
  adb push "$g" "/data/local/tmp/g$v/tools/wkharness-lite.sh" >/dev/null
  for c in "echo hi; rm x.txt" "echo 내용; rm '한글 파일.txt'" "wkappbot a11y type name 김철수" "wkappbot a11y click '저장'"; do
    python3 -c "import json,sys;open('/tmp/in.json','w').write(json.dumps({'session_id':'p','hook_event_name':'PreToolUse','tool_name':'Bash','cwd':'/data/local/tmp','tool_input':{'command':sys.argv[1]}},ensure_ascii=False))" "$c"
    adb push /tmp/in.json /data/local/tmp/in.json >/dev/null
    out="$(adb shell "cd /data/local/tmp; env -i PATH=/system/bin HOME=/data/local/tmp WKHARNESS_LITE_DIR=/data/local/tmp/g$v sh /data/local/tmp/g$v/tools/wkharness-lite.sh pre < /data/local/tmp/in.json; echo rc=\$?" 2>&1)"
    echo "GATE $v [$c] -> $out" | cut -c1-300
  done
done
echo "PROBE END"
