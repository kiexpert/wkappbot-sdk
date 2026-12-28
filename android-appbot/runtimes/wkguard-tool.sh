#!/system/bin/sh
# Some tools can start another program from an argument, which the command gate never reads. The tool's name is a link
# to this file; the ordinary forms of those arguments are refused and everything else goes to the program unchanged.
# It is a guard, not a sandbox: the program beside this file, named by its full path, is not covered.
self=$(readlink -f "$0")
name=${0##*/}
program="${self%/*}/libwkt_$name.so"
# The repository's script self-test runs this file bare, under its own name. Under a tool's name a missing program fails.
case "$name" in
    *.sh) [ $# -gt 0 ] || { echo "PASS: nothing to run here"; exit 0; } ;;
esac
[ -f "$program" ] || { echo "$name: the program is missing from the app" >&2; exit 127; }

refuse() { echo "$name: refused: $1 can start a program the command gate does not see" >&2; exit 126; }

# $1 is a cluster of short options; true when one of $2 is in it before a letter that takes a value
cluster() {
    letters=${1#-}
    while [ -n "$letters" ]; do
        case "$letters" in
            [$2]*) return 0 ;;
            [$3]*) letters=${letters#?} ;;
            *) return 1 ;;
        esac
    done
    return 1
}

for word in "$@"; do
    case "$name:$word" in
        rg:--pre | rg:--pre=* | rg:--hostname-bin* | rg:--search-zip) refuse "$word" ;;
        rg:--*) ;;
        rg:-*) cluster "$word" z '.HiLlnNoPqsuvwxFSUabcIp0' && refuse "$word" ;;
        fd:--exec* | fd:--list-details) refuse "$word" ;;
        fd:--*) ;;
        fd:-*) cluster "$word" xXl 'HIsgFauiLpq01' && refuse "$word" ;;
        fzf:*execute* | fzf:*reload* | fzf:*become* | fzf:*transform* | fzf:--preview* | fzf:--listen* | fzf:--with-shell*) refuse "$word" ;;
        zip:-TT* | zip:--unzip-command*) refuse "$word" ;;
        yq:--security-enable*) refuse "$word" ;;
        openssl:engine | openssl:-engine* | openssl:-provider* | openssl:-config*) refuse "$word" ;;
    esac
done

case "$name" in
    fzf) unset FZF_DEFAULT_OPTS FZF_DEFAULT_OPTS_FILE FZF_DEFAULT_COMMAND; exec "$program" "$@" ;;
    rg) unset RIPGREP_CONFIG_PATH; exec "$program" "$@" ;;
    *) exec "$program" "$@" ;;
esac
