#!/bin/sh
# Differential test for `wktools tree` against the system tree.
# Usage: sh tree.sh WKTOOLS_BINARY    (no argument: prints a PASS line and exits 0)
# Each case runs the system tree and "$1" tree on the same fixture; stdout, stderr and exit code must match byte for byte.
# Exceptions, by design: --version and --help text is clean-room, so those cases only check exit 0 and non-empty output;
# options outside the supported set are checked for exit 2 and a "not supported" message.

if [ $# -eq 0 ]; then
    echo "PASS tree.sh: no binary given, nothing to compare"
    exit 0
fi
bin=$1
if ! command -v tree >/dev/null 2>&1; then
    echo "FAIL tree.sh: system tree is not installed, cannot compare"
    exit 1
fi

work=$(mktemp -d "${TMPDIR:-/tmp}/tree-test.XXXXXX") || exit 1
trap 'rm -rf "$work"' EXIT INT TERM
fx=$work/fx
mkdir -p "$fx/a/b/c" "$fx/d/.hid" "$fx/e" "$fx/empty" "$fx/n/한글" "$fx/s2/sub" "$fx/ch" || exit 1
cd "$fx" || exit 1
touch a/x.txt a/.dot a/b/y.log a/b/z .top d/.hid/q "n/한글/파일.txt" B a file10 file2 a-b a.b "a/_x"
touch "ch/$(printf 'bs\\x')" "ch/$(printf 'tab\tx')" "ch/$(printf 'bel\a')" "ch/$(printf 'del\177x')" "ch/$(printf 'hi\303\251')"
touch "ch/h#x" "ch/dol\$r" "ch/q\"t'e" "ch/sp ace"
printf 'x' > "a/sp ace"
ln -s a/x.txt lnk && ln -s nowhere broken && ln -s a lnkdir && ln -s "sp ace" "ch/linkto"
touch s2/f

pass=0
total=0
case_result() { # name status detail
    total=$((total + 1))
    if [ "$2" = ok ]; then pass=$((pass + 1)); echo "PASS $1"
    else echo "FAIL $1: $3"; fi
}

compare() { # name args...
    name=$1; shift
    (cd "$fx" && tree "$@") >"$work/want.out" 2>"$work/want.err"; want_rc=$?
    (cd "$fx" && "$bin" tree "$@") >"$work/got.out" 2>"$work/got.err"; got_rc=$?
    if [ "$want_rc" != "$got_rc" ]; then case_result "$name" fail "exit $got_rc, system tree exit $want_rc"
    elif ! cmp -s "$work/want.out" "$work/got.out"; then case_result "$name" fail "stdout differs: $(diff "$work/want.out" "$work/got.out" | head -3 | tr '\n' ' ')"
    elif ! cmp -s "$work/want.err" "$work/got.err"; then case_result "$name" fail "stderr differs"
    else case_result "$name" ok; fi
}

unsupported() { # name args...
    name=$1; shift
    (cd "$fx" && "$bin" tree "$@") >"$work/got.out" 2>"$work/got.err"; rc=$?
    if [ "$rc" = 2 ] && [ ! -s "$work/got.out" ] && grep -q "not supported" "$work/got.err"; then case_result "$name" ok
    else case_result "$name" fail "expected exit 2 with 'not supported', got exit $rc"; fi
}

clean_text() { # name args...
    name=$1; shift
    (cd "$fx" && "$bin" tree "$@") >"$work/got.out" 2>/dev/null; rc=$?
    if [ "$rc" = 0 ] && [ -s "$work/got.out" ]; then case_result "$name" ok
    else case_result "$name" fail "exit $rc or empty output"; fi
}

compare "no arguments"
compare "-a" -a
compare "-d" -d
compare "-f" -f
compare "-f a/" -f a/
compare "-L 1" -L 1
compare "-L 2 -a" -L 2 -a
compare "-a -d" -a -d
compare "--noreport" --noreport
compare "--dirsfirst" --dirsfirst
compare "--dirsfirst -a -f" --dirsfirst -a -f
compare "-I *.txt" -I '*.txt'
compare "-I a|d" -I 'a|d'
compare "-I [ab]*" -I '[ab]*'
compare "-P *.txt" -P '*.txt'
compare "-P y[^1]" -P 'y[^1]'
compare "-a -P a*" -a -P 'a*'
compare "-N" -N
compare "-N -a n" -N -a n
compare "-a n (escapes)" -a n
compare "-a ch (special names)" -a ch
compare "-N ch" -N ch
compare "-ad (combined)" -ad
compare "-f -N -a n" -f -N -a n
compare "-a -P *.txt --noreport" -a -P '*.txt' --noreport
compare "--dirsfirst -L 1 ." --dirsfirst -L 1 .
compare "root with trailing slash" a/
compare "two roots" a d
compare "-d with several roots" -d a d e
compare "missing root" nope
compare "missing root among others" a nope s2
compare "symlinked root" lnkdir
compare "file as root" a/x.txt
compare "two roots, same" s2 s2
compare "empty root" empty
compare "-L 0 (invalid)" -L 0 .
compare "-L x (invalid)" -L x .
compare "-L without value" -L
compare "-I without value" -I
compare "-P without value" -P

unsupported "unsupported -J" -J
unsupported "unsupported -q" -q
unsupported "unsupported --matchdirs" --matchdirs
unsupported "unsupported -- separator" -- a
unsupported "unsupported -L1 attached" -L1 a
unsupported "unsupported unterminated pattern" -I '['

clean_text "--version (clean-room text)" --version
clean_text "--help (clean-room text)" --help

echo "RESULT $pass/$total"
[ "$pass" = "$total" ]
