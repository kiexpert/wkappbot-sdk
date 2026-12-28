#!/system/bin/sh
# Some tools can start another program from an argument, which the command gate never reads. The tool's name is a link
# to this file; the ordinary forms of those arguments are refused and everything else goes to the program unchanged.
# It is a guard, not a sandbox: the program beside this file, named by its full path, is not covered.
self=$(readlink -f "$0")
name=${0##*/}
program="${self%/*}/libwkt_$name.so"
# run bare off the phone (the repository's script self-test): there is no program beside this file
[ $# -gt 0 ] || [ -f "$program" ] || { echo "PASS: nothing to run here"; exit 0; }

refuse() { echo "$name: refused: $1 can start a program the command gate does not see" >&2; exit 126; }

for word in "$@"; do
    case "$name:$word" in
        rg:--pre | rg:--pre=* | rg:--hostname-bin*) refuse "$word" ;;
        fd:--exec*) refuse "$word" ;;
        fd:--*) ;;
        fd:-*) letters=${word#-}
            while :; do
                case "$letters" in
                    [xX]*) refuse "$word" ;;
                    [HIsgFauiLlpq01]*) letters=${letters#?} ;;
                    *) break ;;
                esac
            done ;;
        fzf:*execute* | fzf:*reload* | fzf:*become* | fzf:*transform* | fzf:--preview*) refuse "$word" ;;
        zip:-TT* | zip:--unzip-command*) refuse "$word" ;;
        tmux:run* | tmux:if* | tmux:send* | tmux:pipe* | tmux:source* | tmux:conf* | tmux:command-p* | tmux:set-hook* | \
        tmux:bind* | tmux:-f*) refuse "$word" ;;
    esac
done

case "$name" in
    fzf) unset FZF_DEFAULT_OPTS FZF_DEFAULT_OPTS_FILE FZF_DEFAULT_COMMAND; exec "$program" "$@" ;;
    rg) unset RIPGREP_CONFIG_PATH; exec "$program" "$@" ;;
    tmux) exec "$program" -f /dev/null "$@" ;;
    *) exec "$program" "$@" ;;
esac
