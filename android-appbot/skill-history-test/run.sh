#!/usr/bin/env bash
set -euo pipefail
if ! command -v java >/dev/null || ! command -v git >/dev/null; then
  echo 'SKIP: JDK and Git are required for the synthetic host proof'
  exit 0
fi
cd "$(dirname "$0")/../.."
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
src=android-appbot/app/src/main/java/kr/kivilab/appbot/skillhistory
if command -v javac >/dev/null; then
  compiler=(javac --release 17)
else
  compiler=(java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17)
fi
"${compiler[@]}" -d "$tmp/classes" "$src"/*.java android-appbot/skill-history-test/SkillHistoryProof.java
java -cp "$tmp/classes" SkillHistoryProof "$tmp"
original="$(find "$tmp/installed" -maxdepth 1 -type d -name '*.git' -print -quit)"
fresh="$(find "$tmp/fresh-install" -maxdepth 1 -type d -name '*.git' -print -quit)"
git --git-dir="$original" fsck --strict
git --git-dir="$fresh" fsck --strict
test "$(git --git-dir="$original" rev-list --count HEAD)" = 2
test "$(git --git-dir="$fresh" rev-list --count HEAD)" = 1
test -z "$(git --git-dir="$original" remote)"
test -z "$(git --git-dir="$fresh" remote)"
diff <(git --git-dir="$original" show HEAD:skill.json) <(git --git-dir="$fresh" show HEAD:skill.json)
echo 'PASS: stock Git independently recognized both bare repositories and the restored bytes without any remote'
