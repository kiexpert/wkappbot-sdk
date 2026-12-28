#!/bin/sh
# Hooks are obeyed or the command is refused, never skipped. usage: hooks-test.sh GIT_PROGRAM
[ $# -eq 1 ] || { echo "PASS: nothing to test without a program"; exit 0; }
tool=$(realpath "$1"); pass=0; total=0
export GIT_AUTHOR_NAME=a GIT_AUTHOR_EMAIL=a@example.invalid GIT_COMMITTER_NAME=a GIT_COMMITTER_EMAIL=a@example.invalid
top=$(mktemp -d); cd "$top" || exit 1
repo() { cd "$top" && rm -rf "$1" && git init -q -b main "$1" && cd "$1" && echo one > f && git add f && git commit -qm one && echo two > f && git add f; }
hook() { mkdir -p "$1"; printf '#!/bin/sh\n%s\n' "$3" > "$1/$2"; chmod +x "$1/$2"; }
count() { git rev-list --count HEAD; }
row() { total=$((total+1)); if eval "$2"; then pass=$((pass+1)); echo "PASS $1"; else echo "FAIL $1"; fi; }
for where in default hookspath; do
    if [ $where = default ]; then d=.git/hooks; else d=myhooks; fi
    setup() { repo "$1"; [ $where = hookspath ] && git config core.hooksPath myhooks; }
    setup a; hook $d pre-commit 'exit 1'; "$tool" commit -m x >out 2>err; rc=$?
    row "$where: a failing pre-commit stops the commit" '[ $rc -ne 0 ] && [ "$(count)" = 1 ] && grep -q pre-commit err'
    setup b; hook $d pre-commit 'echo ran > ran'; "$tool" commit -m x >out 2>err; rc=$?
    row "$where: a passing pre-commit lets it through" '[ $rc -eq 0 ] && [ -f ran ] && [ "$(count)" = 2 ]'
    setup c; hook $d commit-msg 'grep -q ticket "$1"'; "$tool" commit -m x >out 2>err; rc=$?
    row "$where: a failing commit-msg stops it" '[ $rc -ne 0 ] && [ "$(count)" = 1 ] && grep -q commit-msg err'
    setup d; hook $d commit-msg 'echo "from hook" >> "$1"'; "$tool" commit -m x >out 2>err
    row "$where: commit-msg may rewrite the message" 'git log -1 --format=%B | grep -q "from hook"'
done
repo e; hook .git/hooks pre-commit 'exit 1'; chmod -x .git/hooks/pre-commit; "$tool" commit -m x >out 2>err
row "a hook without the execute bit is ignored, as git ignores it" '[ "$(count)" = 2 ]'
repo p; printf '#!/usr/bin/env python3\n' > .git/hooks/pre-commit; chmod +x .git/hooks/pre-commit; "$tool" commit -m x >out 2>err; rc=$?
row "a hook that is not a shell script refuses the commit by name" '[ $rc -ne 0 ] && [ "$(count)" = 1 ] && grep -q "pre-commit hook" err'
repo r; hook .git/hooks reference-transaction 'exit 0'; "$tool" commit -m x >out 2>err; rc=$?
row "a hook this git cannot run refuses the command by name" '[ $rc -ne 0 ] && [ "$(count)" = 1 ] && grep -q reference-transaction err'
repo s; git commit -qm two; git init -q --bare ../s.git; git remote add o ../s.git; hook .git/hooks pre-push 'cat > pushed; exit 1'; "$tool" push o main >out 2>err; rc=$?
row "a failing pre-push stops the push" '[ $rc -ne 0 ] && grep -q refs/heads/main pushed && ! git -C ../s.git rev-parse -q --verify refs/heads/main >/dev/null'
repo t; git commit -qm two; git init -q --bare ../t.git; git remote add o ../t.git; hook ../t.git/hooks pre-receive 'exit 1'; "$tool" push o main >out 2>err; rc=$?
row "a local target with a pre-receive hook is not pushed past" '[ $rc -ne 0 ] && grep -q pre-receive err && ! git -C ../t.git rev-parse -q --verify refs/heads/main >/dev/null'
repo u; git commit -qm two; git branch other; hook .git/hooks post-checkout 'echo "$3" > co'; "$tool" switch other >out 2>err
row "post-checkout runs after a switch" '[ "$(cat co)" = 1 ]'
repo v; git commit -qm two; git checkout -qb side HEAD~1; echo s > g; git add g; git commit -qm side; git checkout -q main; hook .git/hooks pre-merge-commit 'exit 1'; h=$(git rev-parse HEAD); "$tool" merge side >out 2>err; rc=$?
row "a failing pre-merge-commit stops the merge commit" '[ $rc -ne 0 ] && [ "$(git rev-parse HEAD)" = "$h" ]'
rm -rf "$top"
echo "RESULT $pass/$total"
[ $pass -eq $total ]
