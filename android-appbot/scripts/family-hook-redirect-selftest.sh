#!/bin/sh
# family-hook-redirect-selftest.sh -- the phone family hook (wk-family-hook.sh) step 5: a redirect or tee into a
# source file is refused the same way when the target is quoted ("src/a.sh", 'src/a.sh'), .tmp and /dev/null stay
# allowed, and a word that only ends in "tee" (committee) is not taken for tee.
# Usage: sh family-hook-redirect-selftest.sh   (exit 0 = every case passed)
# The gate is a stand-in: it refuses the hook's self-check payload and a marker command, and allows the rest, so only
# the hook's own rule is under test. An allowed command is answered auto_approve (agy headless); codex is not run here.
set -u

HERE=$(cd "$(dirname "$0")" && pwd)
HOOK="$HERE/../app/src/main/assets/wk-family-hook.sh"
[ -f "$HOOK" ] || { echo "FAIL: hook not found: $HOOK"; exit 1; }

T=$(mktemp -d 2>/dev/null || echo "${TMPDIR:-/tmp}/wk-hook-redirect-$$")
mkdir -p "$T/gate" "$T/work"
trap 'rm -rf "$T"' EXIT
GATE="$T/gate/wkharness-lite.sh"
cat > "$GATE" <<'EOF'
#!/bin/sh
IN=$(cat)
case "$IN" in *'git checkout -- .'*) exit 2 ;; *'gate-refuse-me'*) exit 2 ;; esac
exit 0
EOF
WORK="$T/work"

pass=0
total=0
check() {
  name="$1"; want="$2"; payload="$3"
  total=$((total + 1))
  out=$(printf '%s' "$payload" | sh "$HOOK" agy pre "$GATE" "$WORK")
  got=deny
  case "$out" in
    *'"decision":"auto_approve"'*) got=auto_approve ;;
    *'"decision":"allow"'*) got=allow ;;
  esac
  if [ "$got" = "$want" ]; then
    pass=$((pass + 1))
    printf 'PASS %s\n' "$name"
  else
    printf 'FAIL %s -- want %s, got %s: %s\n' "$name" "$want" "$got" "$out"
  fi
}

cmd() { printf '{"tool_name":"run_command","tool_input":{"CommandLine":"%s"}}' "$1"; }

check 'redirect to a bare source file' deny "$(cmd 'echo hi > src/a.sh')"
check 'redirect to a quoted source file' deny "$(cmd 'echo hi > \"src/a.sh\"')"
check 'redirect to a single-quoted source file' deny "$(cmd "echo hi > 'src/a.sh'")"
check 'append to a quoted source file' deny "$(cmd 'echo hi >> \"src/a.kt\"')"
check 'tee into a quoted source file' deny "$(cmd 'echo hi | tee \"src/a.sh\"')"
check 'tee into a single-quoted source file' deny "$(cmd "echo hi | tee 'src/a.py'")"
check 'tee -a into a quoted source file' deny "$(cmd 'echo hi | tee -a \"src/a.kt\"')"
check 'redirect into .tmp is auto-approved' auto_approve "$(cmd 'echo hi > .tmp/a.sh')"
check 'redirect into a quoted .tmp file is auto-approved' auto_approve "$(cmd 'echo hi > \".tmp/a.sh\"')"
check 'tee into a quoted .tmp file is auto-approved' auto_approve "$(cmd 'echo hi | tee \".tmp/a.py\"')"
check 'redirect to /dev/null is auto-approved' auto_approve "$(cmd 'echo hi > /dev/null')"
check 'a word ending in tee is not tee' auto_approve "$(cmd 'echo committee src/a.sh')"
check 'a plain command is auto-approved' auto_approve "$(cmd 'echo hi')"
check 'gate refusal is never auto_approve' deny "$(cmd 'echo gate-refuse-me')"
check 'unknown tool is never auto_approve' deny '{"tool_name":"teleport_device","tool_input":{}}'

printf 'RESULT %d/%d\n' "$pass" "$total"
[ "$pass" = "$total" ]
