#!/usr/bin/env bash
# Self-test for clone-core.sh retries. A fake git on PATH drops the network step
# (clone or fetch) once, or on every call, and leaves a half-written ./core behind.
# Prints RESULT n/n. Run: bash .github/scripts/clone-core-selftest.sh
set -u
here="$(cd "$(dirname "$0")" && pwd)"
script="$here/clone-core.sh"
pass=0
total=0
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin" "$tmp/state"

cat > "$tmp/bin/git" <<'FAKE'
#!/usr/bin/env bash
st="$FAKE_STATE"
while [ "$1" = "-C" ] || [ "$1" = "-c" ]; do shift 2; done
sub="$1"
case "$sub" in
  init)
    mkdir -p "${*: -1}/.git"; exit 0 ;;
  clone|fetch)
    n=$(( $(cat "$st/net" 2>/dev/null || echo 0) + 1 )); echo "$n" > "$st/net"
    if [ "$sub" = clone ]; then
      dest="${*: -1}"
      if [ -d "$dest" ]; then echo present >> "$st/pre"; else echo absent >> "$st/pre"; fi
      mkdir -p "$dest/.git" && echo partial > "$dest/.git/HEAD"
    fi
    if [ "$FAKE_FAIL" = always ] || [ "$n" -le "$FAKE_FAIL" ]; then
      echo "fatal: fake connection reset" >&2; exit 128
    fi
    exit 0 ;;
  rev-parse)
    case " $* " in
      *" --is-shallow-repository "*) echo false ;;
      *) echo 0123456789abcdef0123456789abcdef01234567 ;;
    esac
    exit 0 ;;
  rev-list) echo 1; exit 0 ;;
  *) exit 0 ;;
esac
FAKE
chmod +x "$tmp/bin/git"

# run NAME MODE FAIL WANT_RC WANT_NET WANT_PRE
run() {
  local name="$1" mode="$2" fail="$3" want_rc="$4" want_net="$5" want_pre="$6"
  local work="$tmp/work-$name" rc net pre
  rm -rf "$work" "$tmp/state"; mkdir -p "$work" "$tmp/state"
  (
    cd "$work" || exit 99
    env -i PATH="$tmp/bin:$PATH" HOME="$tmp" FAKE_STATE="$tmp/state" FAKE_FAIL="$fail" \
      GH_TOKEN=fake-token-not-real CORE_REPO=owner/fake-core CORE_REF=abc123 CORE_CLONE="$mode" \
      CORE_CLONE_WAIT_1=0 CORE_CLONE_WAIT_2=0 \
      bash "$script" >"$tmp/out-$name" 2>&1
  )
  rc=$?
  net=$(cat "$tmp/state/net" 2>/dev/null || echo 0)
  pre=$(paste -sd, "$tmp/state/pre" 2>/dev/null || echo none)
  total=$((total + 1))
  if [ "$rc" = "$want_rc" ] && [ "$net" = "$want_net" ] && { [ "$want_pre" = none ] || [ "$pre" = "$want_pre" ]; }; then
    pass=$((pass + 1))
    echo "ok   $name rc=$rc net=$net pre=$pre"
  else
    echo "FAIL $name: want rc=$want_rc net=$want_net pre=$want_pre; got rc=$rc net=$net pre=$pre"
    sed -n '1,5p' "$tmp/out-$name" | sed 's/^/     | /'
  fi
}

# a1: full clone drops once, the second try succeeds; the half-written core is removed first
run a1-full-once full 1 0 2 "absent,absent"
# a2: full clone drops on every call: three tries, then the last try's exit code (128)
run a2-full-always full always 128 3 "absent,absent,absent"
# a3: tree mode, the fetch drops once and succeeds on the second try
run a3-tree-once tree 1 0 2 none
# a4: history mode, clone drops once and succeeds on the second try
run a4-history-once history 1 0 2 "absent,absent"
# a5: no drop at all: exactly one try, exit 0
run a5-no-drop full 0 0 1 "absent"
# a6: unknown mode is refused at once, with no clone attempt and exit 1
run a6-bad-mode bogus 0 1 0 none

echo "RESULT $pass/$total"
[ "$pass" = "$total" ]
