#!/bin/bash
# usage: dotsrc.txt SHELL -- prints one block per case; compare two shells by diff
S=$1; D=$(mktemp -d); cd "$D" || exit 1
mkdir "a b"
printf 'X=lib; f() { echo "f:$1:$X"; }; echo "args:$#:$1"\n' > lib.sh
printf 'return 7\necho never\n' > ret.sh
printf 'cd /; Y=moved\n' > cdlib.sh
printf 'echo "src:${BASH_SOURCE[0]##*/} line:$LINENO"\n' > who.sh
printf '. ./lib.sh in\nZ=nested\n' > nest.sh
printf 'if then\n' > bad.sh
cp lib.sh "a b/lib.sh"
printf '#!/bin/bash\n. ./lib.sh one\nf two\necho "sb:${0##*/}:$#:$2"\n' > sb1.sh
printf '#!/usr/bin/env bash\nset -euo pipefail\nq() { local v=$1; echo "q:$v"; }\nq hi\nfalse || echo or\nexit 5\n' > sb2.sh
printf '#!/bin/sh\necho "sh:$1"\n' > sb3.sh
printf '#!/usr/bin/env python3\nimport sys\nprint("py", sys.argv[1])\n' > sb4
printf '#!/bin/bash\ntrap "echo bye" EXIT\nread -r l; echo "in:$l"\n' > sb5.sh
printf '#!/bin/bash -e\nfalse\necho never\n' > sb6.sh
printf '#!/bin/bash\n[ -z "$NOEXP" ] && echo clean; echo "exp:$EXP"\n' > sb7.sh
chmod +x sb*
c() { echo "== $1"; "$S" -c "$2" < /dev/null 2>&1 | sed -e "s#$D#D#g" -e 's#^[^ ]*\(bash\|wksh\): #SH: #'; echo "rc ${PIPESTATUS[0]}"; }
c "dot sets var and function" '. ./lib.sh; f 1; echo $X'
c "source with args, own args back" 'set -- p q; source ./lib.sh A B; echo "$1 $#"'
c "return code from file" '. ./ret.sh; echo rc=$?'
c "cd and variable stay" '. ./cdlib.sh; pwd; echo $Y'
c "BASH_SOURCE" '. ./who.sh'
c "nested" '. ./nest.sh; f n; echo $Z'
c "space in path" '. "a b/lib.sh"; f s'
c "missing file" '. ./nope.sh; echo rc=$?'
c "found on PATH" 'PATH="$PWD:$PATH"; . lib.sh; f p'
c "process substitution" '. <(echo "P=ps"); echo $P'
c "in subshell" '( . ./lib.sh; echo $X ); echo "out:$X"'
c "in pipe" 'echo x | { . ./lib.sh; cat; f pipe; }'
c "with redirect" '. ./lib.sh > out.txt; cat out.txt; f r'
c "syntax error in file" '. ./bad.sh 2>/dev/null; echo "rc=$?"'
c "set -e file fails" 'set -e; . ./ret.sh; echo never'
c "shebang bash" './sb1.sh a b'
c "shebang env bash, exit code" './sb2.sh; echo rc=$?'
c "shebang sh" './sb3.sh a'
c "shebang python" './sb4 z'
c "shebang stdin and trap" 'echo hello | ./sb5.sh'
c "shebang option -e" './sb6.sh; echo rc=$?'
c "shebang env: exported only" 'NOEXP=1; export EXP=2; ./sb7.sh'
c "bash FILE" 'bash sb1.sh a b'
c "bash < FILE" 'bash < sb3.sh'
c "bash -lc" 'bash -lc "echo l"'
c "20 scripts" 'for i in $(seq 20); do ./sb3.sh $i; done | tail -n 1'
c "background script" './sb3.sh bg & wait; echo done'
c "not executable" 'chmod -x sb3.sh; ./sb3.sh; echo rc=$?; chmod +x sb3.sh'
