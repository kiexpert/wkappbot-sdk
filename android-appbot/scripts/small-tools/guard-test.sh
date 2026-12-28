#!/bin/sh
# Rows for the argument guard (runtimes/wkguard-tool.sh) with stand-in programs, no device needed.
# usage: guard-test.sh run        (no argument: nothing to do)
[ "$1" = run ] || { echo "PASS: nothing to run without 'run'"; exit 0; }
here=$(cd "$(dirname "$0")/../../runtimes" && pwd); T=$(mktemp -d); pass=0; total=0
cp "$here/wkguard-tool.sh" "$T/guard.sh"
for n in rg fd fzf zip yq openssl; do printf '#!/bin/sh\necho RAN\n' > "$T/libwkt_$n.so"; chmod +x "$T/libwkt_$n.so"; ln -s guard.sh "$T/$n"; done
row() { total=$((total+1)); if eval "$2"; then pass=$((pass+1)); echo "PASS $1"; else echo "FAIL $1"; fi; }
refused() { total=$((total+1)); n=$1; shift; out=$(sh "$T/$n" "$@" 2>&1); rc=$?
    if [ $rc -ne 0 ] && ! echo "$out" | grep -q RAN; then pass=$((pass+1)); echo "PASS $n refuses $*"; else echo "FAIL $n refuses $*"; fi; }
runs() { total=$((total+1)); n=$1; shift; out=$(sh "$T/$n" "$@" 2>&1); if [ "$out" = RAN ]; then pass=$((pass+1)); echo "PASS $n runs $*"; else echo "FAIL $n runs $*: $out"; fi; }
refused rg --pre cat x; refused rg -z x; refused rg --search-zip x; refused rg -iz x
refused fd -x cat; refused fd -HX cat; refused fd --exec-batch cat; refused fd -l; refused fd --list-details
refused fzf --bind 'a:execute(id)'; refused fzf --listen; refused fzf --listen=6000; refused fzf --with-shell 'sh -c'
refused zip -TT id a; refused zip -T --unzip-command=id a
refused yq --security-enable-system-operator '.a' f
refused openssl engine dynamic; refused openssl dgst -engine x f; refused openssl list -provider-path /x; refused openssl req -config c
runs rg needle .; runs fd -e xml; runs fzf -f x; runs zip -q a b; runs yq '.a' f; runs openssl dgst -sha256 f
rm "$T/libwkt_rg.so"
row "a missing program with no argument is a failure, not a pass" '! sh "$T/rg" >/dev/null 2>&1'
row "the script run under its own name off the phone does nothing and exits 0" 'sh "$here/wkguard-tool.sh" >/dev/null'
rm -rf "$T"
echo "RESULT $pass/$total"
[ $pass -eq $total ]
