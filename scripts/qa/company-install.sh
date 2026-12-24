#!/usr/bin/env bash
# One Windows company-PC install of the published wkappbot-code package with the core of ONE release, checked end to end.
# Env: LEG = fresh | over-older-eye-running | slow-releases-proxy | limited-user
#      RELEASE_TAG = the core release to install (v<X.Y.Z>-sdk)   PREV_TAG = an older release (upgrade leg)
#      QA_DIR = scratch folder; the table is written to $QA_DIR/table.txt
#      Optional (npm-candidate-qa.yml): PKG_SPEC = an unpublished tarball to install instead of the registry's latest,
#      PKG_CORE = its core tarball, OLD_VER = the published version the upgrade leg starts from
# Output is filtered so no home path or account name reaches the log.
set -u
# the lines the launcher or the shell adds about itself; everything else must be the same text
quiet() { grep -vE '^\[(ACT|LOG|PULSE|SUDO|PIPE-MEM|LAUNCHER[^]]*|EYE[^]]*)\]|^ *raw: ' "$1" | tr -d '\r'; }
# Script self-test (no inputs at all): check the syntax and the output filter offline; nothing is installed.
if [ -z "${LEG:-}${RELEASE_TAG:-}${QA_DIR:-}" ]; then
  bash -n "$0" || exit 1
  t=$(mktemp -d); trap 'rm -rf "$t"' EXIT
  sed -n "/^cat > \"\$T\/clean.js\" <<'JS'\$/,/^JS\$/p" "$0" | sed '1d;$d' > "$t/clean.js"
  [ -s "$t/clean.js" ] || { echo "self-test: output filter not found"; exit 1; }
  printf '%s\n' 'C:\Users\someone\x /c/Users/other/y runneradmin' > "$t/in"
  out=$(node "$t/clean.js" "$t/in") || exit 1
  [ "$out" = '<home>\x <home>/y <user>' ] || { echo "self-test: output filter gave: $out"; exit 1; }
  printf '%s\n' '[PIPE-MEM] skill: 85->92MB (+7)' 'line one' 'line two' > "$t/launcher"
  for row in "0 line-one line-two" "1 line-one"; do   # memory line alone = same text; a real line gone = still counted
    set -- $row; want=$1; shift; printf '%s\n' "$@" | tr - ' ' > "$t/shell"
    got=$(diff <(quiet "$t/launcher") <(quiet "$t/shell") | grep -c '^<')
    [ "$got" = "$want" ] || { echo "self-test: $got launcher lines missing, want $want"; exit 1; }
    echo "self-test: $got launcher lines missing, as expected"
  done
  echo "self-test OK: syntax and output filters (no release given, nothing installed)"; exit 0
fi
: "${LEG:?}" "${RELEASE_TAG:?}" "${QA_DIR:?}"
export PATH="$HOME/.local/bin:$PATH"
T="$QA_DIR/work"; rm -rf "$T"; mkdir -p "$T"; TABLE="$QA_DIR/table.txt"; : > "$TABLE"
REPO_URL=https://github.com/kiexpert/wkappbot-sdk
# the installer takes the core, launcher and shell from this base instead of releases/latest
export WK_BIN_BASE="$REPO_URL/releases/download/$RELEASE_TAG"
WANT="${RELEASE_TAG#v}"; WANT="${WANT%-sdk}"
core="$HOME/.local/share/wkappbot"
OLD_VER="${OLD_VER:-1.1.20}"
NEW_LABEL=latest; [ -z "${PKG_SPEC:-}" ] || NEW_LABEL=candidate

cat > "$T/clean.js" <<'JS'
let s = require("fs").readFileSync(process.argv[2], "utf8");
s = s.replace(/\x1b\[[0-9;]*m/g, "").replace(/\r/g, "")
  .replace(/(?:[A-Za-z]:|\/[a-z])[\\/]+Users[\\/]+[^\\/\s"',;)]+/gi, "<home>")
  .replace(/(?:[A-Za-z]:|\/[a-z])[\\/]+a[\\/]+(?:_temp|[^\\/\s"']+[\\/]+[^\\/\s"']+)/gi, "<work>")
  .replace(/runneradmin/gi, "<user>")
  // a candidate is not published yet: names of the harness's own files stay out of the public log
  .replace(process.env.PKG_SPEC ? /(wk-harness[\\/]+|(?<![A-Za-z])tools[\\/]+)[^\s"',;)]+/g : /(?!)/g, "$1<file>")
  .replace(/gh[pousr]_[A-Za-z0-9]{20,}|sk-[A-Za-z0-9_-]{20,}/g, "<redacted>");
process.stdout.write(s.split("\n").slice(0, 200).join("\n") + "\n");
JS
step() {  # step NAME CMD... -> prints the cleaned output, sets LAST_RC and LAST_S, keeps the output in $T/last
  local name="$1"; shift
  echo "=================== $name"
  local t0 t1
  t0=$(date +%s%3N); timeout 600 "$@" > "$T/last" 2>&1 < /dev/null; LAST_RC=$?; t1=$(date +%s%3N)
  LAST_S=$(awk "BEGIN{printf \"%.1f\", ($t1-$t0)/1000}")
  node "$T/clean.js" "$T/last"
}
row() { echo "$1|$2|$3|$4|$5" >> "$TABLE"; }   # name|rc|seconds|OK,RED,INFO|detail
judge() { if "$@"; then echo OK; else echo RED; fi; }
plain() { step "$@"; row "$1" "$LAST_RC" "$LAST_S" "$(judge [ "$LAST_RC" = 0 ])" "$(grep -m1 -E '\[wkappbot-code\] time:' "$T/last" | tr -d '\r' | sed 's/^.*time: /waited: /')"; }

elevated() { net session > /dev/null 2>&1; }
E1=no; elevated && E1=yes
echo "leg $LEG; release $RELEASE_TAG; console elevated: $E1"
if [ "$LEG" = limited-user ]; then row "console elevation" 0 0 "$(judge [ $E1 = no ])" "elevated=$E1 (limited local user)"
else row "console elevation" 0 0 INFO "elevated=$E1"; fi
row "antivirus on this runner" 0 0 INFO "${DEFENDER_STATE:-not read}"

if [ "$LEG" = slow-releases-proxy ]; then
  cat > "$T/proxy.js" <<'JS'
// CONNECT proxy: GitHub release asset hosts at about 250 KB/s after a 3 s delay, everything else at full speed.
const net = require("net"), http = require("http");
const slow = /githubusercontent\.com$/i;
const s = http.createServer((q, r) => { r.writeHead(501); r.end(); });
s.on("connect", (req, client, head) => {
  const [host, port] = req.url.split(":");
  const up = net.connect(+port || 443, host, () => {
    setTimeout(() => {
      client.write("HTTP/1.1 200 Connection Established\r\n\r\n"); if (head.length) up.write(head); client.pipe(up);
      if (!slow.test(host)) return up.pipe(client);
      up.on("data", (d) => { up.pause(); client.write(d); setTimeout(() => up.resume(), d.length / 250); }); up.on("end", () => client.end());
    }, slow.test(host) ? 3000 : 0);
  });
  up.on("error", () => client.destroy()); client.on("error", () => up.destroy());
});
s.listen(8899, "127.0.0.1");
JS
  node "$T/proxy.js" > /dev/null 2>&1 & PROXY_PID=$!; sleep 2
  export HTTPS_PROXY=http://127.0.0.1:8899 HTTP_PROXY=http://127.0.0.1:8899 https_proxy=http://127.0.0.1:8899 http_proxy=http://127.0.0.1:8899
  export npm_config_proxy=http://127.0.0.1:8899 npm_config_https_proxy=http://127.0.0.1:8899 NO_PROXY=localhost,127.0.0.1 NODE_USE_ENV_PROXY=1
fi

if [ "$LEG" = over-older-eye-running ]; then
  : "${PREV_TAG:?}"
  plain "npm i older $OLD_VER" npm i -g "wkappbot-code@$OLD_VER"
  WK_BIN_BASE="$REPO_URL/releases/download/$PREV_TAG" plain "install older $OLD_VER" wkappbot-code.cmd install
  old="$REPO_URL/releases/download/$PREV_TAG"
  curl -fsSL -o "$T/wkappbot.exe" "$old/wkappbot.exe" && curl -fsSL -o "$T/core.xz" "$old/wkappbot-core.exe.xz" && xz -dc "$T/core.xz" > "$T/wkappbot-core.exe"
  taskkill //F //IM wkappbot-core.exe > /dev/null 2>&1; sleep 2
  cp -f "$T/wkappbot.exe" "$core/wkappbot.exe" && cp -f "$T/wkappbot-core.exe" "$core/wkappbot-core.exe"
  row "older core in place" $? 0 "$(judge [ -s "$core/wkappbot-core.exe" ])" "$PREV_TAG"
  node -e 'require("child_process").spawn("wkappbot",["eye","tick"],{stdio:"ignore",shell:true,detached:true}).unref()'
  sleep 20
  n=$(tasklist //FI "IMAGENAME eq wkappbot-core.exe" | grep -ci wkappbot-core)
  row "older Eye running before upgrade" 0 20 "$(judge [ "$n" -gt 0 ])" "$n core processes"
fi

echo "registry latest: $(npm view wkappbot-code version)"
plain "npm i $NEW_LABEL" npm i -g "${PKG_SPEC:-wkappbot-code@latest}" ${PKG_CORE:+"$PKG_CORE"}
plain "version" wkappbot-code.cmd --version
plain "install --shell" wkappbot-code.cmd install --shell
plain "doctor" wkappbot-code.cmd doctor
echo "=================== doctor rows that are not PASS"; grep -E '^(FAIL|WARN)' "$T/last" | tr -d '\r' > "$T/bad"; node "$T/clean.js" "$T/bad"

# the installed files are the bytes of the named release, not of releases/latest
curl -fsSL -o "$T/SHA256SUMS" "$WK_BIN_BASE/SHA256SUMS"
same_bytes() {  # same_bytes ASSET INSTALLED
  local a="$1" f="$2" sum
  curl -fsSL -o "$T/$a" "$WK_BIN_BASE/$a" || return 1
  sum=$(awk -v n="$a" '$2==n || $2=="*"n {print $1}' "$T/SHA256SUMS"); [ "$(sha256sum "$T/$a" | cut -d' ' -f1)" = "$sum" ] || return 1
  case "$a" in *.xz) sum=$(xz -dc "$T/$a" | sha256sum | cut -d' ' -f1);; esac
  [ "$(sha256sum "$f" 2>/dev/null | cut -d' ' -f1)" = "$sum" ]
}
for pair in "wkappbot.exe wkappbot.exe" "wkappbot-core.exe.xz wkappbot-core.exe" "wksh.exe.xz wksh.exe"; do
  set -- $pair
  if same_bytes "$1" "$core/$2"; then row "installed $2 = release asset" 0 0 OK "$RELEASE_TAG"; else row "installed $2 = release asset" 1 0 RED "differs from $RELEASE_TAG"; fi
done

shell_checks() {  # shell_checks LABEL
  local L="$1" SH i up
  SH="$(node -e 'try{const d=JSON.parse(require("fs").readFileSync(require("os").homedir()+"/.claude/settings.json","utf8"));process.stdout.write((d.env||{}).CLAUDE_CODE_GIT_BASH_PATH||"")}catch{}')"
  if [ -z "$SH" ]; then row "$L shell switch" 1 0 RED "CLAUDE_CODE_GIT_BASH_PATH not set; checking wksh.exe directly"; SH="$core/wksh.exe"; else row "$L shell switch" 0 0 OK "$(basename "$SH")"; fi
  [ -f "$SH" ] || { row "$L shell file" 1 0 RED "missing"; return; }
  step "$L eye tick" "$core/wkappbot.exe" eye tick
  row "$L eye tick" "$LAST_RC" "$LAST_S" "$(judge [ "$LAST_RC" = 0 ])" ""
  up=no; for i in $(seq 1 30); do pwsh -NoProfile -Command "if ([IO.Directory]::GetFiles('\\\\.\\pipe\\') -match 'WKAppBotCmdPipe') { exit 0 } else { exit 1 }" && { up=yes; break; }; sleep 1; done
  row "$L eye up" 0 "$i" "$(judge [ $up = yes ])" ""
  step "$L wksh starts" "$SH" -c 'echo wksh-started'
  row "$L wksh starts" "$LAST_RC" "$LAST_S" "$(judge grep -q wksh-started "$T/last")" ""

  ask() {  # ask NAME SOURCE [DIR] -> runs SOURCE in wksh; sets STATS and WHY
    rm -f "$T/stats"
    # the reason switch only for git: set on another call it makes the shell hand that call to a program
    ( cd "${3:-.}" && case "$2" in git\ *) export WKAPPBOT_WKSH_GIT_WHY=1;; esac; WKSH_STATS="$(cygpath -w "$T/stats")" step "$L $1" "$SH" -c "$2"; echo "$LAST_RC $LAST_S" > "$T/rc" )
    read -r LAST_RC LAST_S < "$T/rc"
    STATS="$(tr -d '\r' < "$T/stats" 2>/dev/null)"; WHY="$(grep -m1 '^wksh-git:' "$T/last" | tr -d '\r' | sed 's/^wksh-git: //')"
    echo "stats: ${STATS:-none}"
  }
  builtin_call() { [ "$LAST_RC" = 0 ] && printf '%s' "$STATS" | grep -q 'programs=0'; }

  ask "skill read on-load" 'wkappbot skill read on-load'
  row "$L skill read built in" "$LAST_RC" "$LAST_S" "$(judge eval 'builtin_call && printf "%s" "$STATS" | grep -q "^hosted=1"')" "${STATS:-no stats}"
  quiet "$T/last" > "$T/skill.wksh"
  step "$L skill read on-load (no shell)" "$core/wkappbot.exe" skill read on-load
  quiet "$T/last" > "$T/skill.core"
  missing=$(diff "$T/skill.core" "$T/skill.wksh" | grep -c '^<')
  row "$L skill text = launcher" "$LAST_RC" "$LAST_S" "$(judge eval '[ "$missing" = 0 ] && [ -s "$T/skill.core" ]')" "$(wc -c < "$T/skill.wksh") bytes, $missing launcher lines missing"

  # git in a fresh one-commit repository: the two shapes the built-in git answers
  local R="$T/one"; rm -rf "$R"; git init -q "$R"; echo a > "$R/a.txt"; git -C "$R" add a.txt
  git -C "$R" -c user.name=qa -c user.email=qa@example.invalid commit -qm one; echo b > "$R/b.txt"
  ask "git status --porcelain" 'git status --porcelain' "$R"
  row "$L git status --porcelain built in" "$LAST_RC" "$LAST_S" "$(judge eval 'builtin_call && grep -q "^?? b.txt" "$T/last"')" "$STATS ${WHY}"
  ask "git log -1" 'git log -1 --format=%H' "$R"
  row "$L git log -1 built in" "$LAST_RC" "$LAST_S" "$(judge eval 'builtin_call && grep -q "^$(git -C "$R" rev-parse HEAD)" "$T/last"')" "$STATS ${WHY}"

  ask "echo" 'x=$(echo round-trip-ok); echo "$x"'
  row "$L echo" "$LAST_RC" "$LAST_S" "$(judge eval 'builtin_call && grep -q "^round-trip-ok" "$T/last"')" "$STATS"

  [ "$LEG $L" = "fresh first" ] || return 0
  # information only: a plain two-commit repository and a full clone
  git -C "$R" add b.txt; git -C "$R" -c user.name=qa -c user.email=qa@example.invalid commit -qm two
  git clone -q "$REPO_URL.git" "$T/full" 2>/dev/null
  local d label
  for d in "$R:two-commit repo" "$T/full:full clone"; do
    label="${d##*:}"; d="${d%:*}"
    for c in 'git status --porcelain' 'git log -1 --format=%H'; do
      ask "$label $c" "$c" "$d"
      row "info $label ${c% --*}" "$LAST_RC" "$LAST_S" INFO "$STATS ${WHY:-built in}"
    done
  done
}
shell_checks first
step "core version" "$core/wkappbot.exe" --version
row "core version" "$LAST_RC" "$LAST_S" "$(judge grep -qF "$WANT" "$T/last")" "$(grep -m1 -oE '7\.[0-9]+\.[0-9]+' "$T/last" | head -1) (want $WANT)"
plain "second install" wkappbot-code.cmd install --shell
plain "second doctor" wkappbot-code.cmd doctor
shell_checks second

echo "=================== table ($LEG)"; cat "$TABLE"
"$core/wkappbot.exe" eye stop > /dev/null 2>&1; taskkill //F //IM wkappbot-core.exe > /dev/null 2>&1
taskkill //F //IM wkappbot-core.new.exe > /dev/null 2>&1   # a staged core left running would hold the step open
[ -z "${PROXY_PID:-}" ] || kill "$PROXY_PID" 2>/dev/null
! grep -q '|RED|' "$TABLE"
