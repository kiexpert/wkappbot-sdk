#!/bin/sh
# npm-approve-line-selftest.sh: runs npm-approve-line.sh against a local bare
# origin seeded with a copy of the real approved file. Never touches a remote.
set -u

HERE="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$HERE/npm-approve-line.sh"
REPO="${WKSDK_REPO:-$(git rev-parse --show-toplevel)}"
REAL="$REPO/.github/npm-release-approved.txt"

T="${TMPDIR:-/tmp}/npm-approve-selftest-$$"
rm -rf "$T"
mkdir -p "$T"
export GIT_AUTHOR_NAME=selftest GIT_AUTHOR_EMAIL=selftest@example.invalid
export GIT_COMMITTER_NAME=selftest GIT_COMMITTER_EMAIL=selftest@example.invalid

BARE="$T/origin.git"
SEED="$T/seed"
CLONE="$T/clone"
APPROVED=".github/npm-release-approved.txt"

git init -q --bare "$BARE"
git init -q "$SEED"
mkdir -p "$SEED/.github"
cp "$REAL" "$SEED/$APPROVED"
git -C "$SEED" add "$APPROVED"
git -C "$SEED" commit -q -m "seed"
git -C "$SEED" push -q "$BARE" HEAD:refs/heads/main
git -C "$BARE" symbolic-ref HEAD refs/heads/main
git clone -q "file://$BARE" "$CLONE"

# npm stand-in: serves only the version named in $T/served (no network).
printf '#!/bin/sh\n[ "$2" = "wkappbot-code@$(cat "%s/served" 2>/dev/null)" ] && cat "%s/served"\n' "$T" "$T" > "$T/npm"
chmod +x "$T/npm"
export WK_APPROVE_NPM="$T/npm"

PASS=0
TOTAL=0
ok() { TOTAL=$((TOTAL + 1)); PASS=$((PASS + 1)); echo "PASS $*"; }
bad() { TOTAL=$((TOTAL + 1)); echo "FAIL $*"; }

# 1. bad version -> exit 2
(cd "$CLONE" && sh "$SCRIPT" 1.2 abcdef1) >/dev/null 2>&1
RC=$?
if [ "$RC" = 2 ]; then ok "bad version exits 2"; else bad "bad version exit $RC (want 2)"; fi

# 2. bad sha -> exit 2
(cd "$CLONE" && sh "$SCRIPT" 9.9.9 XYZ) >/dev/null 2>&1
RC=$?
if [ "$RC" = 2 ]; then ok "bad sha exits 2"; else bad "bad sha exit $RC (want 2)"; fi

BEFORE_SHA="$(git -C "$BARE" rev-parse refs/heads/main)"
BEFORE_LINES="$(git -C "$BARE" show "main:$APPROVED" | wc -l)"

# 3. first run appends and pushes
(cd "$CLONE" && sh "$SCRIPT" 9.9.9 abcdef1234) >"$T/run1.txt" 2>&1
RC=$?
AFTER_SHA="$(git -C "$BARE" rev-parse refs/heads/main)"
AFTER_LINES="$(git -C "$BARE" show "main:$APPROVED" | wc -l)"
if [ "$RC" = 0 ]; then ok "first run exits 0"; else bad "first run exit $RC"; cat "$T/run1.txt"; fi
if [ "$AFTER_SHA" != "$BEFORE_SHA" ]; then ok "first run pushed a new origin main"; else bad "origin main unchanged"; fi
if [ "$((AFTER_LINES - BEFORE_LINES))" = 2 ]; then ok "first run added one approval pair (2 lines)"; else bad "added $((AFTER_LINES - BEFORE_LINES)) lines (want 2)"; fi
if git -C "$BARE" show "main:$APPROVED" | sed 's/#.*//; s/[[:space:]]//g' | grep -qxF 9.9.9; then
  ok "pushed file passes the gate parse (G1)"
else
  bad "pushed file fails the gate parse"
fi
if [ "$(git -C "$BARE" show "main:$APPROVED" | tail -n 1)" = 9.9.9 ]; then
  ok "last line of pushed file is the bare version"
else
  bad "last line of pushed file is not 9.9.9"
fi
if [ "$(git -C "$BARE" show --name-only --format= main)" = "$APPROVED" ]; then
  ok "commit touches only the approved file"
else
  bad "commit touches other files"
fi
if grep -q "^STATE approved 9.9.9 sha=" "$T/run1.txt"; then ok "STATE line printed"; else bad "no STATE line"; fi

# 4. second run is a no-op
MID_SHA="$(git -C "$BARE" rev-parse refs/heads/main)"
(cd "$CLONE" && sh "$SCRIPT" 9.9.9 abcdef1234) >"$T/run2.txt" 2>&1
RC=$?
if [ "$RC" = 0 ]; then ok "second run exits 0"; else bad "second run exit $RC"; fi
if grep -q "9.9.9 already approved" "$T/run2.txt"; then ok "second run prints already approved"; else bad "no already-approved line"; fi
if [ "$(git -C "$BARE" rev-parse refs/heads/main)" = "$MID_SHA" ]; then
  ok "second run pushed nothing"
else
  bad "second run moved origin main"
fi
if [ "$(git -C "$CLONE" worktree list | wc -l)" = 1 ]; then ok "scratch worktree removed"; else bad "worktree left behind"; fi

# 5. listed with another kih sha -> the comment line is rewritten, nothing is added
LINES_A="$(git -C "$BARE" show "main:$APPROVED" | wc -l)"
(cd "$CLONE" && sh "$SCRIPT" 9.9.9 1234567abc) >"$T/run3.txt" 2>&1
RC=$?
NOW="$(git -C "$BARE" show "main:$APPROVED")"
if [ "$RC" = 0 ]; then ok "other sha exits 0"; else bad "other sha exit $RC"; cat "$T/run3.txt"; fi
if printf '%s\n' "$NOW" | grep -q "^# 9.9.9: kih main 1234567abc " && ! printf '%s\n' "$NOW" | grep -q "abcdef1234"; then ok "comment line names the new sha only"; else bad "comment line not rewritten"; fi
if [ "$(printf '%s\n' "$NOW" | wc -l)" = "$LINES_A" ] && [ "$(printf '%s\n' "$NOW" | tail -n 1)" = 9.9.9 ]; then ok "no line added, version line stays"; else bad "file shape changed"; fi

# 6. same sha again -> no-op
MID_SHA="$(git -C "$BARE" rev-parse refs/heads/main)"
(cd "$CLONE" && sh "$SCRIPT" 9.9.9 1234567) >"$T/run4.txt" 2>&1
RC=$?
if [ "$RC" = 0 ] && grep -q "already approved" "$T/run4.txt" && [ "$(git -C "$BARE" rev-parse refs/heads/main)" = "$MID_SHA" ]; then ok "same sha (short form) is a no-op"; else bad "same sha: exit $RC"; fi

# 7. npm serves the version -> refused, nothing pushed
echo 9.9.9 > "$T/served"
(cd "$CLONE" && sh "$SCRIPT" 9.9.9 7654321fed) >"$T/run5.txt" 2>&1
RC=$?
if [ "$RC" = 1 ] && grep -q "npm already serves" "$T/run5.txt" && [ "$(git -C "$BARE" rev-parse refs/heads/main)" = "$MID_SHA" ]; then ok "served version is refused"; else bad "served version: exit $RC"; fi

echo "RESULT $PASS/$TOTAL"
[ "$PASS" = "$TOTAL" ]
