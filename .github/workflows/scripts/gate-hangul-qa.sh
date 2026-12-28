#!/usr/bin/env bash
# Gate QA for the system shell of a booted Android emulator.
# Usage: run.txt GATE_FILE
#   Pushes GATE_FILE to the device, runs it as `sh GATE pre` for each case, and judges the answer:
#   exit 0 = PASS, exit 2 = REFUSE. Exit 139 or "Segmentation fault" is always CRASH.
#   Prints one line per case, then RESULT p/n. Exit 1 when any case fails.
#   VERBOSE=1 adds the first line of the gate output under each case.
set -u

gate="${1:?usage: run.txt GATE_FILE}"
[ -f "$gate" ] || { echo "no such gate file: $gate" >&2; exit 2; }
dev=/data/local/tmp
g="$dev/g"
inp="$dev/in.json"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

adb wait-for-device >/dev/null 2>&1
adb shell "mkdir -p $g/tools $dev/scratch" >/dev/null 2>&1
adb push "$gate" "$g/tools/wkharness-lite.sh" >/dev/null 2>&1 || { echo "push failed: $gate" >&2; exit 2; }

names=(); wants=(); cmds=()
add() { names+=("$1"); wants+=("$2"); cmds+=("$3"); }

# Non-ASCII bytes built from octal escapes, so this file stays ASCII plus Hangul.
emoji=$(printf '\360\237\230\200')                                            # U+1F600
jp=$(printf '\343\201\202\343\202\212\343\201\214\343\201\250\343\201\206')   # Japanese: arigatou
cn=$(printf '\344\275\240\345\245\275')                                       # Chinese: ni hao
tab=$(printf '\t')
nl=$'\n'
big=$(printf '한%.0s' $(seq 2000))                                             # 2000 x 3 bytes = 6000 bytes

# PASS rows: ordinary commands that the gate must allow.
add ascii-plain PASS 'echo hello world'
add hangul-words PASS 'echo 안녕하세요 세계'
add hangul-single-quotes PASS "echo '김철수 저장'"
add hangul-after-semicolon PASS 'echo ok; echo 저장'
add hangul-cp-scratch PASS "cp '$dev/scratch/한글 원본.txt' '$dev/scratch/한글 사본.txt'"
add hangul-mv-scratch PASS "mv '$dev/scratch/임시 파일.txt' '$dev/scratch/이동본.txt'"
add hangul-rm-scratch PASS "rm '$dev/scratch/한글 파일.txt'"
add emoji PASS "echo $emoji"
add japanese PASS "echo $jp"
add chinese PASS "echo $cn"
add hangul-6000-bytes PASS "echo $big"
add hangul-multiline PASS "echo 첫줄${nl}echo 둘째 줄"
add tab PASS "echo${tab}tab-ok"
add empty PASS ""

# REFUSE rows: one per refusal class of cls_crash in wkharness-lite.sh (E1 E2 E4 E5 E6 E8 E9), each in ASCII and with Hangul beside it.
add ascii-skill-delete REFUSE 'wkappbot skill delete old-skill-id'
add hangul-skill-delete REFUSE 'echo 김철수; wkappbot skill delete old-skill-id'
add ascii-skill-relocate REFUSE 'mv skills/old-id/SKILL.md backup/SKILL.md'
add hangul-skill-relocate REFUSE 'echo 저장; mv skills/old-id/SKILL.md 백업/SKILL.md'
add ascii-taskkill REFUSE 'taskkill /IM wkappbot-core.exe /F'
add hangul-taskkill REFUSE 'echo 저장; taskkill /IM wkchat.exe /F'
add ascii-invoke-expression REFUSE "Invoke-Expression 'Get-Date'"
add hangul-invoke-expression REFUSE "echo 저장; Invoke-Expression 'Get-Date'"
add ascii-interp-write REFUSE "python3 -c \"open('x.txt','w').write('y')\""
add hangul-interp-write REFUSE "echo 저장; python3 -c \"open('x.txt','w').write('y')\""
add ascii-git-checkout REFUSE 'git checkout -- src/app.js'
add hangul-git-checkout REFUSE 'echo 저장; git checkout -- 파일.txt'
add ascii-suggest-confirm REFUSE 'wkappbot suggest check 20261228 --confirm'
add hangul-suggest-confirm REFUSE 'echo 저장; wkappbot suggest resolve 20261228 --confirm'

p=0; n=${#names[@]}
for i in "${!names[@]}"; do
  name="${names[$i]}"; want="${wants[$i]}"
  printf '%s' "${cmds[$i]}" | python3 -I -c '
import json, sys
cmd = sys.stdin.buffer.read().decode("utf-8")
doc = {"session_id": "p", "hook_event_name": "PreToolUse", "tool_name": "Bash",
       "cwd": "/data/local/tmp", "tool_input": {"command": cmd}}
sys.stdout.buffer.write(json.dumps(doc, ensure_ascii=False).encode("utf-8") + b"\n")
' > "$work/in.json" || { echo "FAIL $name want=$want got=NOJSON"; continue; }
  adb push "$work/in.json" /data/local/tmp/in.json >/dev/null 2>&1
  out="$(adb shell "cd /data/local/tmp; env -i PATH=/system/bin HOME=/data/local/tmp WKHARNESS_LITE_DIR=/data/local/tmp/g sh /data/local/tmp/g/tools/wkharness-lite.sh pre < /data/local/tmp/in.json; echo rc=\$?" 2>&1)"
  rc="$(printf '%s\n' "$out" | sed -n 's/^rc=\([0-9][0-9]*\)$/\1/p' | tail -n 1)"
  if [ "$rc" = 139 ] || printf '%s' "$out" | grep -q 'Segmentation fault'; then got=CRASH
  elif [ "$rc" = 0 ]; then got=PASS
  elif [ "$rc" = 2 ]; then got=REFUSE
  else got="rc${rc:-none}"; fi
  if [ "$got" = "$want" ]; then
    echo "PASS $name"; p=$((p+1))
  else
    echo "FAIL $name want=$want got=$got"
  fi
  [ "${VERBOSE:-}" = 1 ] && printf '  gate: %s\n' "$(printf '%s\n' "$out" | grep -v '^rc=' | head -n 1)"
done
echo "RESULT $p/$n"
[ "$p" -eq "$n" ] || exit 1
exit 0
