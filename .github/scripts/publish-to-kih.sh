#!/usr/bin/env bash
# Publish the verified platform binaries into kih bin/ with kih's own tools/wk-bin-acquire.sh,
# then push all resulting commits once. Skips every binary whose sha256 already matches kih
# (MANIFEST row; for the Windows core, the decompressed bin/win-x64/wkappbot-core.exe.xz), so an
# unchanged build makes no commit.
# Usage: publish-to-kih.sh DIST   (DIST holds the raw wkappbot-<rid> files, wkappbot.exe, wkappbot-core.exe)
set -euo pipefail
# No arguments = self-test (the script self-test runs every changed script this way): this script against a
# stand-in kih checkout in a temp folder, a build lower than, equal to and higher than what kih holds. Nothing is pushed.
if [ $# -eq 0 ]; then
  self="$(cd "$(dirname "$0")" && pwd)/${0##*/}"; t="$(mktemp -d)"; trap 'rm -rf "$t"' EXIT
  mkdir -p "$t/kih/tools" "$t/kih/bin/linux-x64" "$t/dist"
  echo 'exit 0' > "$t/kih/tools/wk-bin-acquire.sh"
  printf '#!/bin/sh\necho "wkappbot v7.14.61"\n' > "$t/kih/bin/linux-x64/wkappbot"
  git init -q "$t/kih"; git -C "$t/kih" add -A; git -C "$t/kih" -c user.name=t -c user.email=t@example.invalid commit -qm i
  for n in wkappbot-osx-arm64 wkappbot-osx-x64 wkappbot.exe wkappbot-core.exe; do echo "$n" > "$t/dist/$n"; done
  for row in "7.14.60 not.publishing" "7.14.61 nothing.to.push" "7.14.62 nothing.to.push"; do
    set -- $row
    printf '#!/bin/sh\necho "wkappbot v%s"\n' "$1" > "$t/dist/wkappbot-linux-x64"
    out="$(cd "$t" && bash "$self" dist 2>&1)" && grep -q "$2" <<<"$out" || { echo "FAIL build $1"; echo "$out"; exit 1; }
    echo "ok build $1 over kih 7.14.61: ${2//./ }"
  done
  # A stand-in acquire that really commits, and a bare "remote", for the size limit and the push rows.
  export HOME="$t" USERPROFILE="$t"
  cat > "$t/acquire.sh" <<'STUB'
src="$2"; plat="$4"; name="${src##*/}"; case "$name" in wkappbot-linux-x64|wkappbot-osx-*) name=wkappbot ;; esac
mkdir -p "bin/$plat"; cp "$src" "bin/$plat/$name"; rel="$plat/$name"
{ grep -vF "| $rel |" bin/MANIFEST.md || true; echo "| $rel | - | - | - | $(sha256sum "$src" | cut -d' ' -f1) |"; } > bin/M.tmp && mv bin/M.tmp bin/MANIFEST.md
git add "bin/$rel" bin/MANIFEST.md && git commit -qm "stub $rel"
STUB
  fresh() {  # fresh NAME -> $t/NAME/{kih,dist,remote.git}: kih holds an old osx-arm64 core and its row
    local d="$t/$1" n; mkdir -p "$d/dist" "$d/kih/tools" "$d/kih/bin/osx-arm64"
    cp "$t/acquire.sh" "$d/kih/tools/wk-bin-acquire.sh"
    echo old > "$d/kih/bin/osx-arm64/wkappbot"
    echo "| osx-arm64/wkappbot | - | - | - | $(sha256sum "$d/kih/bin/osx-arm64/wkappbot" | cut -d' ' -f1) |" > "$d/kih/bin/MANIFEST.md"
    git init -q "$d/kih"; git -C "$d/kih" symbolic-ref HEAD refs/heads/main; git -C "$d/kih" add -A
    git -C "$d/kih" -c user.name=t -c user.email=t@example.invalid commit -qm i
    git clone -q --bare "$d/kih" "$d/remote.git"; git -C "$d/kih" remote add origin "$d/remote.git"
    for n in wkappbot-osx-arm64 wkappbot-osx-x64 wkappbot.exe wkappbot-core.exe; do echo "$n" > "$d/dist/$n"; done
    printf '#!/bin/sh\necho "wkappbot v7.14.62"\n' > "$d/dist/wkappbot-linux-x64"
  }
  fail() { echo "FAIL $1"; echo "$out"; exit 1; }

  fresh big; d="$t/big"; head -c 104857601 /dev/zero > "$d/dist/wkappbot-osx-arm64"
  oldrow="$(grep -F '| osx-arm64/wkappbot |' "$d/kih/bin/MANIFEST.md")"
  out="$(cd "$d" && bash "$self" dist 2>&1)" || fail "too-large file: the others did not publish"
  grep -q '::warning::NOT published: bin/osx-arm64/wkappbot is 104857601 bytes' <<<"$out" || fail "too-large file: no warning naming file and size"
  [ "$(git -C "$d/remote.git" show main:bin/osx-arm64/wkappbot)" = old ] || fail "too-large file: kih lost the old file"
  git -C "$d/remote.git" show main:bin/MANIFEST.md | grep -qxF "$oldrow" || fail "too-large file: the MANIFEST row changed"
  git -C "$d/remote.git" cat-file -e main:bin/linux-x64/wkappbot && git -C "$d/remote.git" cat-file -e main:bin/osx-x64/wkappbot || fail "too-large file: another platform is missing"
  echo "ok a file over 100 MB is skipped with a warning; the other platforms publish; its old file and row stay"

  fresh declined; d="$t/declined"
  printf '#!/bin/sh\necho x >> "%s"\necho "error: File bin/x exceeds the size limit"\nexit 1\n' "$d/attempts" > "$d/remote.git/hooks/pre-receive"
  chmod +x "$d/remote.git/hooks/pre-receive"
  if out="$(cd "$d" && bash "$self" dist 2>&1)"; then fail "declined push ended green"; fi
  [ "$(wc -l < "$d/attempts" | tr -d ' ')" = 1 ] || fail "declined push was retried"
  grep -q 'no retry' <<<"$out" || fail "declined push: no reason printed"
  echo "ok a pre-receive refusal ends at once, one attempt"

  fresh behind; d="$t/behind"
  git clone -q "$d/remote.git" "$d/other"; echo y > "$d/other/other.txt"; git -C "$d/other" add other.txt
  git -C "$d/other" -c user.name=t -c user.email=t@example.invalid commit -qm other; git -C "$d/other" push -q origin main
  out="$(cd "$d" && bash "$self" dist 2>&1)" || fail "non-fast-forward was not retried"
  grep -q 'push rejected (attempt 1)' <<<"$out" || fail "non-fast-forward: no retry line"
  git -C "$d/remote.git" cat-file -e main:other.txt && git -C "$d/remote.git" cat-file -e main:bin/linux-x64/wkappbot || fail "non-fast-forward: a commit is missing"
  echo "ok a real non-fast-forward is rebased and pushed"
  exit 0
fi
dist="$(cd "${1:?usage: publish-to-kih.sh DIST}" && pwd)"
guard="$(cd "$(dirname "$0")" && pwd)/version-guard.sh"
cd kih
acq=tools/wk-bin-acquire.sh
[ -f "$acq" ] || { echo "::error::kih $acq missing"; exit 1; }
git config user.name  "wkappbot-sdk platform-release"
git config user.email "41898282+github-actions[bot]@users.noreply.github.com"

sha() { sha256sum "$1" | cut -d' ' -f1; }
manifest_sha() {  # manifest_sha REL -> sha256 column of the bin/MANIFEST.md row for REL
  awk -F'|' -v p="$1" '/^\|/ { x=$2; gsub(/^[ \t]+|[ \t]+$/, "", x); if (x == p) { y=$6; gsub(/^[ \t]+|[ \t]+$/, "", y); print y; exit } }' bin/MANIFEST.md
}

# Never downgrade kih bin/: a push or schedule run builds the pinned default core (older than the newest core kih already holds).
# Run 48802850836 (core 7.13.2) pushed "bin: platform binaries from WKAppBot@f33a60819" over "WKAppBot@562cfcfc8" (core 7.13.17).
# The new build must print a version >= the highest version any kih bin/linux-x64 binary prints, else nothing is published.
vnum() { grep -m1 -oE 'v[0-9]+\.[0-9]+\.[0-9]+' | tr -d v; }
chmod +x "$dist/wkappbot-linux-x64" 2>/dev/null || true
newv="$("$dist/wkappbot-linux-x64" --version 2>&1 | tr -d '\r' | vnum || true)"
held_version() {  # highest version any kih bin/linux-x64 binary prints -> $kihv
  local k v; kihv=""
  for k in bin/linux-x64/*; do
    [ -f "$k" ] || continue; chmod +x "$k" 2>/dev/null || true
    v="$("$k" --version 2>&1 | tr -d '\r' | vnum || true)"; [ -n "$v" ] || continue
    if [ -z "$kihv" ] || [ "$(bash "$guard" "$v" "$kihv")" = go ]; then kihv="$v"; fi
  done
}
no_downgrade() {  # ends the script with a notice (rc 0) when kih holds a newer core than this build
  local say
  held_version
  say="$(bash "$guard" "$newv" "$kihv")"   # no version from this build = red
  [ "$say" = go ] && return 0
  echo "::notice::this build is core $newv, kih bin/ already holds core $kihv: not publishing (no downgrade)"
  exit 0
}
no_downgrade
echo "publish guard: build core ${newv:-unknown}, kih bin/ core ${kihv:-none}"

published=0
base="$(git rev-parse HEAD)"
MAX_BYTES=104857600  # GitHub refuses a push that holds a larger file
too_big() {  # too_big FROM -> "path bytes" for every file added or changed since FROM that is over the limit
  local f n
  git diff --name-only --diff-filter=d "$1" HEAD | while IFS= read -r f; do
    n="$(git cat-file -s "HEAD:$f")"
    if [ "$n" -gt "$MAX_BYTES" ]; then echo "$f $n"; fi
  done
}
present() {  # present SHA PLATFORM -> 0 when any file under bin/PLATFORM/ already holds that content
  local want="$1" f got
  for f in bin/"$2"/*; do
    [ -f "$f" ] || continue
    case "$f" in *.xz) got="$(xz -dc "$f" | sha256sum | cut -d' ' -f1)" ;; *) got="$(sha "$f")" ;; esac
    [ "$got" = "$want" ] && { echo "$f"; return 0; }
  done
  return 1
}
pub() {  # pub SRC PLATFORM REL
  local src="$1" plat="$2" rel="$3" have want hit
  have="$(sha "$src")"
  # Compare with the content kih actually holds (kih may name the file wkappbot-<rid>, not the MANIFEST rel),
  # then with the MANIFEST row: an identical binary must never reach wk-bin-acquire (it makes no commit).
  if hit="$(present "$have" "$plat")"; then
    echo "up to date: $hit ($have)"
    return 0
  fi
  want="$(manifest_sha "$rel" || true)"
  if [ "$have" = "$want" ]; then
    echo "up to date: bin/$rel ($have)"
    return 0
  fi
  echo "publish: $src -> bin/$rel (kih ${want:-none} -> $have)"
  local before; before="$(git rev-parse HEAD)"
  if ! WK_BIN_NO_PUSH=1 bash "$acq" publish "$src" --platform "$plat"; then
    # wk-bin-acquire exits non-zero on "nothing to commit": the content is already there under its own name
    if [ "$(git rev-parse HEAD)" = "$before" ] && git diff --quiet HEAD -- bin && git diff --cached --quiet HEAD -- bin; then
      echo "note: wk-bin-acquire made no change for $src -- already published"
      return 0
    fi
    echo "::error::wk-bin-acquire publish failed for $src"; return 1
  fi
  [ "$(git rev-parse HEAD)" = "$before" ] && { echo "note: no new commit for $src"; return 0; }
  local big f n
  big="$(too_big "$before")"
  if [ -n "$big" ]; then
    while read -r f n; do
      echo "::warning::NOT published: $f is $n bytes, over the $MAX_BYTES byte (100 MB) limit; kih keeps the old file and MANIFEST row"
    done <<<"$big"
    git reset -q --hard "$before"   # the file and its row go back together; the other platforms still publish
    return 0
  fi
  published=$((published + 1))
}

pub "$dist/wkappbot-linux-x64" linux-x64 linux-x64/wkappbot
pub "$dist/wkappbot-osx-arm64" osx-arm64 osx-arm64/wkappbot
pub "$dist/wkappbot-osx-x64"   osx-x64   osx-x64/wkappbot
pub "$dist/wkappbot.exe"       win-x64   win-x64/wkappbot.exe
pub "$dist/wkappbot-core.exe"  win-x64   win-x64/wkappbot-core.exe.xz

if [ "$published" = 0 ]; then
  echo "kih bin/ already matches this build -- nothing to push"
  exit 0
fi
# One commit for the whole platform set, naming the core sha and this run (the hourly cron reads the
# "WKAppBot@<sha>" token back to decide whether the core moved).
git reset --soft "$base"
git commit -q -m "bin: platform binaries from WKAppBot@${CORE_SHA:-unknown}" \
  -m "$published binary file(s) published by wkappbot-sdk platform-release ${RUN_URL:-}" -m "Files: $(git diff --cached --name-only "$base" | tr '\n' ' ')"
git log --stat -1 | head -20
for i in 1 2 3 4 5; do
  big="$(too_big "$base")"
  [ -z "$big" ] || { echo "::error::refusing to push a file over the $MAX_BYTES byte limit: $big"; exit 1; }
  if out="$(git push origin HEAD:main 2>&1)"; then
    echo "$out"
    echo "pushed 1 commit ($published binary file(s)) to kih main: $(git rev-parse --short HEAD)"
    exit 0
  fi
  echo "$out"
  # Only "someone else pushed first" can succeed on a second try. A hook or size refusal answers the same every time.
  if grep -qiE 'pre-receive hook declined|exceeds' <<<"$out" || ! grep -qE '\((non-fast-forward|fetch first)\)' <<<"$out"; then
    echo "::error::kih push refused, not a non-fast-forward: no retry"; exit 1
  fi
  echo "push rejected (attempt $i) -- rebasing on kih main"
  git fetch --quiet origin main
  # someone else pushed: ask again, against what kih main holds NOW (not against our own rebased files)
  mine="$(git rev-parse HEAD)"; git checkout --quiet --detach origin/main; no_downgrade; git checkout --quiet -B publish "$mine"
  git rebase origin/main || { git rebase --abort; echo "::error::rebase conflict on kih main"; exit 1; }
  sleep $((i * 3))
done
echo "::error::kih push failed after 5 attempts"
exit 1
