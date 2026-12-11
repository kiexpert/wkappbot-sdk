#!/usr/bin/env bash
# Measures what the SDK release core has built in (rg / git / grep), how it is linked, and the child-spawn cost.
# Read-only: downloads the public release asset of this platform, runs it on a fixture, prints a table. No secrets.
set -u
LEG="${1:-leg}"; OS="$(uname -s)"; W="$RUNNER_TEMP/probe"; mkdir -p "$W"; cd "$W"
say() { echo "PROBE[$LEG] $*"; }
case "$OS" in
  MINGW*|MSYS*|CYGWIN*) A=wkappbot-core.exe.xz; CORE="$W/wkappbot-core.exe"; WIN=1 ;;
  Linux) A=wkappbot-linux-x64; CORE="$W/core"; WIN=0 ;;
  Darwin) if [ "$(uname -m)" = arm64 ]; then A=wkappbot-osx-arm64; else A=wkappbot-osx-x64; fi; CORE="$W/core"; WIN=0 ;;
esac
gh release download --repo kiexpert/wkappbot-sdk --pattern "$A" --dir "$W" --clobber || { say "download FAIL $A"; exit 0; }
TAG="$(gh release view --repo kiexpert/wkappbot-sdk --json tagName -q .tagName)"
if [ "$WIN" = 1 ]; then xz -dk -f "$W/$A" && mv -f "$W/wkappbot-core.exe" "$CORE" 2>/dev/null; else cp "$W/$A" "$CORE"; chmod +x "$CORE"; fi
say "release=$TAG asset=$A size=$(wc -c < "$CORE") bytes"
say "version: $("$CORE" version 2>&1 | head -2 | tr '\n' ' ')"
# 1. built-in subcommands?
for v in "rg --version" "grep --version" "git --version" "git status" "file grep --help" "help"; do
  out="$("$CORE" $v 2>&1 | head -3 | tr '\n' '|' | cut -c1-200)"; rc=${PIPESTATUS[0]}
  say "core $v -> $out"
done
say "verbs in help: $("$CORE" help 2>&1 | grep -oE '^\s{0,4}[a-z][a-z0-9-]+' | tr -d ' ' | sort -u | tr '\n' ' ' | cut -c1-600)"
# 2. linkage + embedded-library markers
case "$OS" in
  MINGW*|MSYS*|CYGWIN*)
    DUMP="$(ls "/c/Program Files/Microsoft Visual Studio"/*/*/VC/Tools/MSVC/*/bin/Hostx64/x64/dumpbin.exe 2>/dev/null | tail -1)"
    if [ -n "$DUMP" ]; then say "dependents: $("$DUMP" /nologo /dependents "$CORE" 2>&1 | grep -iE '\.dll' | tr -s ' ' | tr '\n' ' ' | cut -c1-500)"; else say "dumpbin not found"; fi ;;
  Linux) say "file: $(file -b "$CORE" | cut -c1-200)"; say "ldd: $(ldd "$CORE" 2>&1 | tr '\n' ' ' | cut -c1-300)" ;;
  Darwin) say "otool -L: $(otool -L "$CORE" 2>&1 | tail -n +2 | awk '{print $1}' | tr '\n' ' ' | cut -c1-400)" ;;
esac
for m in ripgrep grep_searcher grep-searcher libgit2 git_libgit2 LibGit2Sharp git2 gitoxide 'gix-' regex-automata; do
  say "strings '$m': $(LC_ALL=C grep -a -c -- "$m" "$CORE" 2>/dev/null)"
done
# 3. option matrix (only if rg or git is built in)
mkdir -p "$W/fx/sub" && cd "$W/fx" && git init -q . && printf 'alpha Beta\nbeta gamma\nAlpha\n' > a.txt && printf 'delta alpha\nword words\n' > sub/b.txt && printf 'hidden alpha\n' > .hid.txt && printf 'ignored alpha\n' > ig.log && echo '*.log' > .gitignore && git add -A >/dev/null 2>&1 && git -c user.email=q@q -c user.name=q commit -qm one && printf 'x\n' >> a.txt
STOCKRG="$(command -v rg || true)"
if "$CORE" rg --version >/dev/null 2>&1 && [ -n "$STOCKRG" ]; then
  say "rg IS built in; stock rg: $("$STOCKRG" --version | head -1)"
  for o in "-i alpha" "-n alpha" "-l alpha" "-c alpha" "-e alpha -e delta" "-g *.txt alpha" "--hidden alpha" "--no-ignore alpha" "--json alpha" "-F alpha" "-w word" "-U alpha\nbeta" "--files"; do
    a="$("$CORE" rg $o 2>&1 | sort)"; b="$("$STOCKRG" $o 2>&1 | sort)"
    [ "$a" = "$b" ] && say "rg $o -> SAME" || say "rg $o -> DIFF"
  done
else say "rg matrix skipped (no built-in rg subcommand)"; fi
if "$CORE" git --version >/dev/null 2>&1; then
  say "git IS built in"
  for o in "status --short" "log --oneline" "diff --stat" "show --stat HEAD" "grep alpha" "rev-parse HEAD"; do
    a="$("$CORE" git -C "$W/fx" $o 2>&1)"; b="$(git -C "$W/fx" $o 2>&1)"
    [ "$a" = "$b" ] && say "git $o -> SAME" || say "git $o -> DIFF"
  done
else say "git matrix skipped (no built-in git subcommand)"; fi
# 4. child-spawn cost (Windows: Defender scans each new exe start)
cd "$W"
t() { local s=$(date +%s%N); for i in $(seq 1 20); do "$@" >/dev/null 2>&1; done; echo $(( ($(date +%s%N)-s)/20000000 )); }
say "avg ms per spawn (20 runs): core version=$(t "$CORE" version)  git --version=$(t git --version)  $( [ -n "$STOCKRG" ] && echo "rg --version=$(t "$STOCKRG" --version)" || echo 'rg not installed')  true=$(t true)"
