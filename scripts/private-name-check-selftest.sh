#!/usr/bin/env bash
command -v wk_stopwatch_lap >/dev/null 2>&1 && wk_stopwatch_lap "name-check"
# Self-test for private-name-check.py. Uses only an invented owner and name.
# The hash is computed here, and scratch repos are removed on exit.
HERE=$(cd "$(dirname "$0")" && pwd)
CHECK="$HERE/private-name-check.py"
OWNER=acme
NAME=sample-private
HASH=$(printf '%s' "$OWNER/$NAME" | sha256sum | cut -c1-16)
SCR=$(mktemp -d "$HERE/scratch.XXXXXX")
trap 'rm -rf "$SCR"' EXIT
PASS=0
TOTAL=0
ALLOUT=""

verdict() { # verdict LABEL STATUS
  TOTAL=$((TOTAL + 1))
  if [ "$2" -eq 0 ]; then
    PASS=$((PASS + 1)); echo "ok   $1"
  else
    echo "FAIL $1"
  fi
}

new_repo() { # new_repo NAME -> path of an empty git repo
  mkdir -p "$SCR/$1"
  git init -q "$SCR/$1" 2>/dev/null
  echo "$SCR/$1"
}

run_check() { # run_check REPO -> sets RC and OUT (stdout and stderr)
  OUT=$(python3 "$CHECK" "$1" --owner "$OWNER" --hash "$HASH" 2>&1)
  RC=$?
  ALLOUT="$ALLOUT
$OUT"
}

# 1. clean tree exits 0
R1=$(new_repo clean)
printf 'no links here\nplain text 123\n' > "$R1/README.md"
git -C "$R1" add -A
run_check "$R1"
[ "$RC" -eq 0 ]; verdict "clean tree exits 0" $?

# 2. a URL that holds the name exits 1 and prints the right path:line
R2=$(new_repo url)
mkdir -p "$R2/docs"
printf 'intro\n\nsee https://github.com/%s/%s for the page\n' "$OWNER" "$NAME" > "$R2/docs/links.md"
git -C "$R2" add -A
run_check "$R2"
[ "$RC" -eq 1 ] && printf '%s\n' "$OUT" | grep -qxF 'docs/links.md:3'; verdict "URL with the name exits 1 at docs/links.md:3" $?

# 3. a .git suffix is still a hit
R3=$(new_repo gitsuffix)
printf 'git clone git@github.com:%s/%s.git\n' "$OWNER" "$NAME" > "$R3/remote.txt"
git -C "$R3" add -A
run_check "$R3"
[ "$RC" -eq 1 ]; verdict "sample-private.git exits 1" $?

# 4. a longer name that only starts with the private name is not a hit
R4=$(new_repo longer)
printf '%s/%s-2\n' "$OWNER" "$NAME" > "$R4/x.txt"
git -C "$R4" add -A
run_check "$R4"
[ "$RC" -eq 0 ]; verdict "sample-private-2 exits 0" $?

# 5. upper case spelling is still a hit
R5=$(new_repo upper)
printf 'ACME/SAMPLE-PRIVATE\n' > "$R5/up.txt"
git -C "$R5" add -A
run_check "$R5"
[ "$RC" -eq 1 ]; verdict "upper case spelling exits 1" $?

# 6. the output never holds the name (checked over every run above)
! printf '%s' "$ALLOUT" | grep -qiF "$NAME"; verdict "output never holds the name" $?

# 7. an empty repo exits 2
R7=$(new_repo empty)
run_check "$R7"
[ "$RC" -eq 2 ]; verdict "empty repo exits 2" $?

echo "RESULT $PASS/$TOTAL"
[ "$PASS" -eq "$TOTAL" ]
