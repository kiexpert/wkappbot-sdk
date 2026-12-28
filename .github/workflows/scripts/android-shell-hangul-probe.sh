#!/usr/bin/env bash
# Runs on the runner beside a booted emulator: names the gate line on which the system shell crashes on Hangul bytes.
set -u
adb wait-for-device
adb logcat -c || true
mkdir -p /tmp/g && (cd /tmp/g && npm pack wkappbot-code@1.2.9 >/dev/null 2>&1 && tar xzf ./*.tgz && tar xzf package/harness/wk-harness-min.tar.gz ./tools/wkharness-lite.sh)
adb shell mkdir -p /data/local/tmp/g/tools
adb push /tmp/g/tools/wkharness-lite.sh /data/local/tmp/g/tools/wkharness-lite.sh >/dev/null
python3 -c "import json;open('/tmp/in.json','w').write(json.dumps({'session_id':'p','hook_event_name':'PreToolUse','tool_name':'Bash','cwd':'/data/local/tmp','tool_input':{'command':\"wkappbot a11y click '저장'\"}},ensure_ascii=False))"
adb push /tmp/in.json /data/local/tmp/in.json >/dev/null
echo "TRACE start sdk=$(adb shell getprop ro.build.version.sdk)"
adb shell "cd /data/local/tmp; env -i PATH=/system/bin HOME=/data/local/tmp WKHARNESS_LITE_DIR=/data/local/tmp/g sh -x /data/local/tmp/g/tools/wkharness-lite.sh pre < /data/local/tmp/in.json > /data/local/tmp/trace.log 2>&1; echo rc=\$?"
adb shell "tail -n 12 /data/local/tmp/trace.log" | cut -c1-400 | sed 's/^/TRACE /'
cat > /tmp/p.sh <<'EOF'
k="wkappbot a11y click '저장'"
t() { n="$1"; sh -c "$2" x "$k" >/dev/null 2>/data/local/tmp/e; c=$?; echo "STEP $n rc=$c $(head -c 120 /data/local/tmp/e)"; }
t case-word 'case "$1" in *wkappbot*) :;; esac'
t case-class 'case "$1" in *[Ww][Kk][Aa][Pp]*) :;; esac'
t case-class-miss 'case "$1" in *[Zz][Zz]*|*[Qq][Xx]*) :;; esac'
t case-range 'case "$1" in *[0-9a-z]*) :;; esac'
t case-negclass 'case "$1" in *[!A-Za-z0-9_]*) :;; esac'
t trim-suffix 'v="${1%%[!A-Za-z0-9_]*}"'
t trim-prefix 'v="${1#*[!A-Za-z]}"'
t trim-one 'v="${1#?}"'
t trim-loop 'v="$1"; while [ -n "$v" ]; do c="${v%"${v#?}"}"; v="${v#?}"; done'
t subst 'v="${1//저/x}"'
t tr-newline 'v="$(printf %s "$1" | tr "\n\r" "  ")"'
t tr-lower 'v="$(printf %s "$1" | tr A-Z a-z)"'
t grep-Eiq 'printf %s "$1" | grep -Eiq -- "(^|[;&|][[:space:]]*)(rm|cp)[[:space:]]"'
t grep-Eiq-any 'printf %s "$1" | grep -Eiq -- "(^|[;&|]).*[.]skill"'
t grep-Eio 'printf %s "$1" | grep -Eio -- "-e(nc)?[[:space:]]+[A-Za-z0-9+/=]{20,}"'
t grep-Eq 'printf %s "$1" | grep -Eq -- "(^|[;&|][[:space:]]*)(rm|cp)[[:space:]]"'
t grep-Eiq-ascii 'printf %s "hello rm x" | grep -Eiq -- "(^|[;&|][[:space:]]*)(rm|cp)[[:space:]]"'
t sed-E 'printf %s "$1" | sed -E "s/stash[[:space:]]+(list|show)/X/g"'
EOF
adb push /tmp/p.sh /data/local/tmp/p.sh >/dev/null
adb shell sh /data/local/tmp/p.sh
adb logcat -d | grep -E "Cmdline|backtrace|#0[0-7] pc|signal 11" | cut -c1-220 | head -n 24 | sed 's/^/TOMB /'
echo "TRACE END"
