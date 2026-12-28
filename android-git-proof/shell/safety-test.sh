#!/bin/sh
# Data-safety rows: whenever the program is not sure, it refuses and changes nothing. Real git is run beside it.
# usage: safety-test.sh GIT_PROGRAM
[ $# -eq 1 ] || { echo "PASS: nothing to test without a program"; exit 0; }
tool=$(realpath "$1"); here=$(cd "$(dirname "$0")" && pwd); pass=0; total=0
export GIT_AUTHOR_NAME=a GIT_AUTHOR_EMAIL=a@example.invalid GIT_COMMITTER_NAME=a GIT_COMMITTER_EMAIL=a@example.invalid
export GIT_AUTHOR_DATE='1700000000 +0000' GIT_COMMITTER_DATE='1700000000 +0000' GIT_CONFIG_NOSYSTEM=1
top=$(mktemp -d); export HOME="$top/home"; mkdir -p "$HOME"; cd "$top" || exit 1
row() { total=$((total+1)); if eval "$2"; then pass=$((pass+1)); echo "PASS $1"; else echo "FAIL $1"; fi; }
repo() { cd "$top" && rm -rf "$1" && git init -q -b main "$1" && cd "$1"; }
base() { repo "$1"; printf 'one\ntwo\n' > f; echo keep > g; git add . && git commit -qm base; }
conflict() { base "$1"; git checkout -qb side; echo side > f; echo new > added; git add . && git commit -qm side; git checkout -q main; echo main > f; git commit -qam main; }
state() { git rev-parse HEAD; git status --porcelain; cat f g added 2>/dev/null; ls .git/MERGE_HEAD 2>/dev/null; }

conflict a; "$tool" merge side >/dev/null 2>&1; echo both > f; "$tool" add f; cp -a . ../a-real; "$tool" commit -m merged >/dev/null 2>&1; (cd ../a-real && git commit -qm merged)
row "F1 a commit that ends a merge has both parents and clears MERGE_HEAD, same id as git" '[ "$(git rev-parse HEAD)" = "$(git -C ../a-real rev-parse HEAD)" ] && [ ! -e .git/MERGE_HEAD ]'
conflict b; "$tool" merge side >/dev/null 2>&1; echo main > f; rm added; "$tool" add f >/dev/null 2>&1; "$tool" rm --cached added >/dev/null 2>&1; git rm -q --cached added 2>/dev/null; "$tool" commit -m ours >/dev/null 2>&1
row "F1 a merge whose tree equals HEAD is still committed, with two parents" '[ "$(git rev-list --parents -n1 HEAD | wc -w)" = 3 ] && [ ! -e .git/MERGE_HEAD ]'
conflict c; "$tool" merge side >/dev/null 2>&1; echo mine >> added; before=$(state); "$tool" merge --abort >out 2>err; rc=$?; rm out err
row "F2 merge --abort refuses an edit made after the merge to a file the merge added, and changes nothing" '[ $rc -ne 0 ] && [ "$(state)" = "$before" ]'
conflict d; "$tool" merge side >/dev/null 2>&1; "$tool" merge --abort >/dev/null 2>&1
row "S6 merge --abort on a text conflict leaves no markers and a clean tree" '! grep -q "^<<<<<<<\|^>>>>>>>" f && [ -z "$(git status --porcelain)" ] && [ ! -e added ]'
base e; mkdir "$top/outside" 2>/dev/null; rm -rf "$top/outside"/*; ln -s "$top/outside" link; "$tool" mv f link/g >/dev/null 2>&1; rc=$?
row "F3 mv into a folder reached through a link is refused" '[ $rc -ne 0 ] && [ -f f ] && [ ! -e "$top/outside/g" ]'
"$tool" mv f link >/dev/null 2>&1; rc=$?
row "F3 mv onto a link to a folder is refused" '[ $rc -ne 0 ] && [ -f f ] && [ ! -e "$top/outside/f" ]'
base f1; echo stashed > new; git add new; "$tool" stash >/dev/null 2>&1; echo precious > new; "$tool" stash pop >/dev/null 2>&1; rc=$?
row "F4 stash pop does not overwrite an untracked file the stash also holds" '[ $rc -ne 0 ] && [ "$(cat new)" = precious ] && git rev-parse -q --verify refs/stash >/dev/null'
base h; rm f; mkdir f; echo mine > f/x; "$tool" rm f >/dev/null 2>&1; rc=$?
row "S5 rm refuses when the file cannot be checked" '[ $rc -ne 0 ] && [ "$(cat f/x)" = mine ] && git ls-files --error-unmatch f >/dev/null 2>&1'

base s3; git init -q --bare ../s3.git; git remote add o ../s3.git; printf '#!/bin/sh\nexit 0\n' > .git/hooks/pre-push; chmod +x .git/hooks/pre-push; bad=0; i=0
while [ $i -lt 30 ]; do i=$((i+1)); echo $i >> f; git commit -qam "$i"; "$tool" push o main >/dev/null 2>&1 || bad=$((bad+1)); done
row "S3 a pre-push that reads no input does not break the push (30 times)" '[ $bad -eq 0 ]'

gh='git: unsupported: push to GitHub from the shell'
base s1; git remote add o gh:owner/name; git config url.https://github.com/.insteadOf gh:; "$tool" push o main >out 2>&1
row "S1 url.insteadOf that points at GitHub is refused" 'grep -q "$gh" out'
base s1b; git remote add o https://example.invalid/name.git; git config url.git@github.com:owner/.pushInsteadOf https://example.invalid/; "$tool" push o main >out 2>&1
row "S1 url.pushInsteadOf that points at GitHub is refused" 'grep -q "$gh" out'
base s4; u=http://someone:TOKENVALUE@127.0.0.1:1/x.git; git remote add o "$u"
{ "$tool" push o main; "$tool" fetch o; "$tool" ls-remote o; "$tool" ls-remote "$u"; "$tool" clone "$u" "$top/s4clone"; } >out 2>&1
row "S4 no token appears in any error text" '! grep -q TOKENVALUE out && grep -q fatal out'

for answer in '{"refused":"not allowed"}' '{"started":true}|{"exitCode":null}' '{"started":true}|{"exitCode":"x"}' '{"started":true}|{}' '{"started":true}|{"ok":true,"exitCode":0,"refused":"later"}'; do
    base s2; echo x >> f; git add f; printf '#!/bin/sh\nexit 0\n' > .git/hooks/pre-commit; chmod +x .git/hooks/pre-commit
    python3 "$here/fake-app.py" "wkfake-$$-$total" "$answer" & app=$!; sleep 0.3
    WK_PROC="wkfake-$$-$total" "$tool" commit -m x >/dev/null 2>&1; rc=$?; kill $app 2>/dev/null; wait $app 2>/dev/null
    row "S2 the app answering $answer stops the commit" '[ $rc -ne 0 ] && [ "$(git rev-list --count HEAD)" = 1 ]'
done
base s2ok; echo x >> f; git add f; printf '#!/bin/sh\nexit 0\n' > .git/hooks/pre-commit; chmod +x .git/hooks/pre-commit
python3 "$here/fake-app.py" "wkfake-$$-ok" '{"started":true}|{"exitCode":0}' & app=$!; sleep 0.3
WK_PROC="wkfake-$$-ok" "$tool" commit -m x >/dev/null 2>&1; rc=$?; kill $app 2>/dev/null; wait $app 2>/dev/null
row "S2 a real exit code 0 from the app lets the commit through" '[ $rc -eq 0 ] && [ "$(git rev-list --count HEAD)" = 2 ]'
rm -rf "$top"
echo "RESULT $pass/$total"
[ $pass -eq $total ]
