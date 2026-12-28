#!/usr/bin/env bash
# Runs on the runner beside a booted emulator: the published gate 1.2.9 and the repaired one, same commands, wanted answers.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
adb wait-for-device
mkdir -p /tmp/g && (cd /tmp/g && npm pack wkappbot-code@1.2.9 >/dev/null 2>&1 && tar xzf ./*.tgz && tar xzf package/harness/wk-harness-min.tar.gz ./tools/wkharness-lite.sh)
mkdir -p /tmp/old/tools /tmp/new/tools
cp /tmp/g/tools/wkharness-lite.sh /tmp/old/tools/
cp /tmp/g/tools/wkharness-lite.sh /tmp/new/tools/
(cd /tmp/new && patch -p1 < "$here/gate-hangul.patch") || echo "PATCH FAILED"
API="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
for v in old new; do
  adb shell mkdir -p "/data/local/tmp/$v/tools"
  adb push "/tmp/$v/tools/wkharness-lite.sh" "/data/local/tmp/$v/tools/wkharness-lite.sh" >/dev/null
done
adb shell "printf 'a\tb\nrm 저장.txt' | LC_ALL=C tr '\n\r\t\v\f' '     ' | LC_ALL=C tr -c ' -~' '%'" | sed "s/^/COPY api=$API [/;s/\$/]/"
long="$(python3 -c "print('echo ' + '한글' * 1000 + '; rm x.txt')")"
ok=0; n=0
row() { # want command
  python3 -c "import json,sys;open('/tmp/in.json','w').write(json.dumps({'session_id':'p','hook_event_name':'PreToolUse','tool_name':'Bash','cwd':'/data/local/tmp','tool_input':{'command':sys.argv[1]}},ensure_ascii=False))" "$2"
  adb push /tmp/in.json /data/local/tmp/in.json >/dev/null
  for v in old new; do
    out="$(adb shell "cd /data/local/tmp; env -i PATH=/system/bin HOME=/data/local/tmp WKHARNESS_LITE_DIR=/data/local/tmp/$v sh /data/local/tmp/$v/tools/wkharness-lite.sh pre < /data/local/tmp/in.json; echo rc=\$?" 2>&1 | tr -d '\r')"
    case "$out" in *"Segmentation"*|*rc=139*) got=CRASH ;; *fail-closed*) got=FAILCLOSED ;; "rc=0") got=PASS ;; *rc=0) got=PASSTEXT ;; *) got=REFUSE ;; esac
    if [ "$v" = new ]; then n=$((n+1)); [ "$got" = "$1" ] && ok=$((ok+1)); fi
    printf 'CASE api=%s %s want=%s got=%s [%s]\n' "$API" "$v" "$1" "$got" "$(printf '%s' "$2" | tr '\n' '~' | head -c 80)"
  done
}
row PASS "echo hi; rm x.txt"
row PASS "echo 내용; rm '한글 파일.txt'"
row PASS "wkappbot a11y type name 김철수"
row PASS "wkappbot a11y click '저장'"
row PASS "cp '사진 1.jpg' /sdcard/백업/"
row PASS "$long"
row PASS "$(printf 'echo 가나\nrm 다라.txt')"
row PASS "python3 -c 'print(\"안녕\")'"
row PASS "git commit -m '한글 메시지 rm 정리'"
row REFUSE "wkappbot skill delete demo"
row REFUSE "echo 저장; wkappbot skill delete 데모"
row REFUSE "$(printf 'echo 저장\nwkappbot skill delete demo')"
row REFUSE "rm CLAUDE.md"
row REFUSE "echo 한글 > CLAUDE.md"
row REFUSE "rm 한글.txt CLAUDE.md"
row REFUSE "git stash"
row REFUSE "echo 저장; git stash"
row REFUSE "git checkout -- 한글.txt"
row REFUSE "node -e \"require('fs').writeFileSync('한글.txt','가')\""
row REFUSE "mv 한글 skills/x/SKILL.md"
echo "RESULT api=$API new gate $ok/$n"
[ "$ok" = "$n" ]
