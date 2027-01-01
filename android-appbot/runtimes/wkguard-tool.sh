#!/system/bin/sh
# Some tools can start another program from an argument, which the command gate never reads. The tool's name is a link
# to this file; the ordinary forms of those arguments are refused and everything else goes to the program unchanged.
# It is a guard, not a sandbox: the program beside this file, named by its full path, is not covered.
# the app may start a tool with an empty PATH
self=$(PATH="$PATH:/system/bin" readlink -f "$0")
name=${0##*/}
program="${self%/*}/libwkt_$name.so"
[ "$name" = ssh-keygen ] && program="${self%/*}/libwkt_ssh_keygen.so"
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

# ssh, scp, ssh-keygen and kubectl take only the options named here: each has others that run a program or load a
# library, from the command line or from a config file it names.
unknown() { echo "$name: refused: $1 is not an option the phone allows (it could start a program the command gate does not see)" >&2; exit 126; }

# one -o value, "Key=Value" or "Key Value"
ssh_option() {
    case "$1" in *"
"*) unknown "-o with a line break" ;; esac
    key=${1%%[= ]*}
    value=${1#"$key"}
    value=${value#[= ]}
    case "$(printf '%s' "$key" | tr 'A-Z' 'a-z')" in
        batchmode|connecttimeout|connectionattempts|port|user|identitiesonly|identityfile|stricthostkeychecking|\
        userknownhostsfile|serveraliveinterval|serveralivecountmax|compression|loglevel|preferredauthentications|\
        pubkeyauthentication|passwordauthentication|hostkeyalgorithms|pubkeyacceptedalgorithms|kexalgorithms|ciphers|\
        macs|addressfamily|exitonforwardfailure|requesttty|clearallforwardings|tcpkeepalive|numberofpasswordprompts|\
        hostkeyalias|hostname|checkhostip|updatehostkeys|hashknownhosts|visualhostkey|fingerprinthash|rekeylimit|\
        bindaddress|bindinterface|ipqos|certificatefile|globalknownhostsfile|kbdinteractiveauthentication|\
        casignaturealgorithms|requiredrsasize|setenv|sendenv) ;;
        # scp passes these, only ever with these values
        permitlocalcommand|forwardagent|forwardx11|controlmaster) [ "$value" = no ] || unknown "-o $1" ;;
        remotecommand) [ "$value" = none ] || unknown "-o $1" ;;
        *) unknown "-o $key" ;;
    esac
}

# getopt the way the program reads it: $1 letters without a value, $2 letters with one, the rest are the words.
# STOP_AT: the number of non-option words after which the rest is the remote command (0: none of it is).
options() {
    flags=$1; valued=$2; stop_at=$3; shift 3
    seen=0; take=; literal=
    for word in "$@"; do
        if [ -n "$literal" ]; then
            # after "--" nothing is an option to us, but the word after the host is refused if it looks like one, so
            # that the guard does not rest on how the program reads it
            seen=$((seen + 1))
            [ "$seen" = "$stop_at" ] || continue
            case "$word" in -*) unknown "$word after --" ;; esac
            return 0
        fi
        if [ -n "$take" ]; then
            [ "$take" = o ] && ssh_option "$word"
            take=; continue
        fi
        case "$word" in
            --) [ "$stop_at" = 0 ] && return 0; literal=1 ;;
            --*) unknown "$word" ;;
            -?*)
                letters=${word#-}
                while [ -n "$letters" ]; do
                    letter=${letters%"${letters#?}"}
                    letters=${letters#?}
                    case "$valued" in
                        *"$letter"*)
                            if [ -z "$letters" ]; then take=$letter
                            elif [ "$letter" = o ]; then ssh_option "$letters"
                            fi
                            letters= ;;
                        *) case "$flags" in *"$letter"*) ;; *) unknown "-$letter" ;; esac ;;
                    esac
                done ;;
            *) seen=$((seen + 1)); [ "$seen" = "$stop_at" ] && return 0 ;;
        esac
    done
    return 0
}

kube() {
    for word in "$@"; do
        case "$word" in
            --) break ;;
            --exec-command*|--exec-arg*|--exec-env*|--auth-provider*|--enable-alpha-plugins*|--enable-exec*|--enable-helm*|--helm-command*)
                unknown "$word" ;;
        esac
    done
    # the verb: kubectl runs kubectl-NAME from PATH for a word it does not know, and edit and diff run another program
    skip=
    for word in "$@"; do
        if [ -n "$skip" ]; then skip=; continue; fi
        case "$word" in
            -n|--namespace|--context|--cluster|--user|-s|--server|--token|--kubeconfig|--request-timeout|-v|--v|--as|\
            --as-group|--as-uid|--as-user-extra|--cache-dir|--certificate-authority|--client-certificate|--client-key|\
            --tls-server-name|--username|--password|--proxy-url|--vmodule|--log-flush-frequency) skip=1 ;;
            --*=*|-n?*|-s?*|-v?*|--insecure-skip-tls-verify|--disable-compression|--warnings-as-errors|--help|-h) ;;
            -*) unknown "$word before the command" ;;
            get|describe|logs|apply|create|delete|patch|replace|scale|rollout|label|annotate|exec|cp|port-forward|top|explain|\
            api-resources|api-versions|version|cluster-info|config|auth|wait|expose|run|set|cordon|uncordon|drain|taint|\
            autoscale|certificate|kustomize|events|proxy|attach|debug|completion|help|options) verb=$word; return 0 ;;
            *) unknown "the command $word" ;;
        esac
    done
    return 0
}

# A kubeconfig user may name a program that kubectl runs to get its credentials. kubectl itself reads the files the
# command will use and reports such users without running anything; a config with one, or one it cannot read, is refused.
kube_users() {
    case "$verb" in ''|config|help|options|kustomize|completion) return 0 ;; esac
    file=; previous=
    for word in "$@"; do
        [ "$previous" = --kubeconfig ] && file=$word
        case "$word" in --kubeconfig=*) file=${word#*=} ;; --) break ;; esac
        previous=$word
    done
    found=$("$program" ${file:+"--kubeconfig=$file"} config view \
        -o 'jsonpath={.users[*].user.exec.command}{.users[*].user.auth-provider.name}' 2>/dev/null) ||
        refuse "a kubeconfig that cannot be read"
    [ -z "$found" ] || refuse "a kubeconfig user with a credential program ($found), which"
}

# gh runs a program it finds for a word it does not know (an extension or an alias), and its --web and --editor flags
# and its browser, editor and pager settings each name a program. Only the verbs listed here run; everything else
# (extension, copilot, codespace, alias, skill, ...) is refused.
gh_command() {
    verb= sub=
    for word in "$@"; do
        case "$word" in
            --help|--help=*|--version|--version=*) ;;
            --) [ -n "$verb" ] || unknown "the -- before the command"
                break ;;
            -*) [ -n "$verb" ] || unknown "the flag $word before the command" ;;
            *) if [ -z "$verb" ]; then verb=$word
               elif [ -z "$sub" ]; then sub=$word
               fi ;;
        esac
    done
    case "$verb" in
        ''|accessibility|actions|api|auth|browse|cache|completion|config|discussion|environment|exit-codes|formatting|\
        gist|gpg-key|help|issue|label|licenses|mintty|org|pr|project|reference|release|repo|ruleset|run|search|secret|\
        ssh-key|status|telemetry|variable|version|workflow) ;;
        # It reads and verifies. For a container image gh asks docker's credential programs, so only files are taken.
        attestation)
            for word in "$@"; do
                case "$word" in oci://*|--bundle-from-oci*) refuse "$word, a container registry, which" ;; esac
            done ;;
        # Only "gh event listen", and only as the first two words: gh takes the word after a flag it does not know yet as
        # that flag's value, so "event --x listen subscription" runs subscription.
        event) [ "${1-}:${2-}" = event:listen ] || unknown "the command event, other than gh event listen," ;;
        *) unknown "the command $verb" ;;
    esac
}

case "$name" in
    ssh)
        options 46CNTVnqvxastyGk plLRDbcmioQB 2 "$@"
        unset SSH_ASKPASS SSH_ASKPASS_REQUIRE SSH_SK_PROVIDER
        mkdir -p "$HOME/.ssh"
        # no config file is read; OpenSSH takes its home from the password database, so the key places are named here
        exec "$program" -F none -o "UserKnownHostsFile=$HOME/.ssh/known_hosts" -o "IdentityFile=$HOME/.ssh/id_ed25519" \
            -o "IdentityFile=$HOME/.ssh/id_ecdsa" -o StrictHostKeyChecking=accept-new "$@" ;;
    scp)
        options 346BCpqrvTOR PilcoX 0 "$@"
        unset SSH_ASKPASS SSH_ASKPASS_REQUIRE SSH_SK_PROVIDER
        # scp connects through the ssh beside this file, so the same guard holds for it
        exec "$program" -S "${0%/*}/ssh" "$@" ;;
    ssh-keygen)
        # -D and -w load a library, -K and -U talk to a key device or agent: not listed
        options qylpHBveicLhkuQ tbfNCmEPRFanrIsVzYZO 0 "$@"
        unset SSH_ASKPASS SSH_ASKPASS_REQUIRE SSH_SK_PROVIDER
        exec "$program" "$@" ;;
    kubectl)
        verb=
        kube "$@"
        unset KUBECTL_EXTERNAL_DIFF KUBE_EDITOR EDITOR KUBECTL_PLUGINS_PATH_ENV
        kube_users "$@"
        exec "$program" "$@" ;;
    gh)
        verb= sub= browse=
        gh_command "$@"
        # -w is --workflow, --wiki and --allow-write in these three. Read from the first words as they stand: a flag
        # between them can select another subcommand.
        own_w=
        case "${1-}:${2-}:${3-}" in run:list:*|browse:*|repo:deploy-key:add) own_w=1 ;; esac
        for word in "$@"; do
            case "$word" in
                --web|--web=*) refuse "the browser flag $word, which" ;;
                -w|-w=*) [ -n "$own_w" ] || refuse "the browser flag $word, which" ;;
                --editor|--editor=*) refuse "the editor flag $word, which" ;;
                -e|-e=*) case "$verb:$sub" in
                    issue:create|issue:comment|pr:create|pr:comment) refuse "the editor flag $word, which" ;;
                esac ;;
                --no-browser|--no-browser=*|-n) browse=1 ;;
            esac
        done
        [ "$verb" != browse ] || [ -n "$browse" ] || refuse "browse without --no-browser, which"
        # no program from the environment or gh's config file: a missing "true" only makes the command fail
        unset EDITOR VISUAL GIT_EDITOR GH_EDITOR GH_BROWSER BROWSER PAGER GH_PAGER
        export GH_EDITOR=true GH_BROWSER=true GH_PAGER=cat
        # no usage statistics and no daily look for a newer gh: the app decides what leaves the phone and what it runs
        export GH_TELEMETRY=false GH_NO_UPDATE_NOTIFIER=1
        exec "$program" "$@" ;;
esac

previous=
for word in "$@"; do
    case "$name:$word" in
        rg:--pre | rg:--pre=* | rg:--hostname-bin* | rg:--search-zip) refuse "$word" ;;
        rg:--*) ;;
        rg:-*) cluster "$word" z '.HiLlnNoPqsuvwxFSUabcIp0' && refuse "$word" ;;
        fd:--exec* | fd:--list-details) refuse "$word" ;;
        fd:--*) ;;
        fd:-*) cluster "$word" xXl 'HIsgFauiLpq01' && refuse "$word" ;;
        # a word that is no option is a query, a prompt or a file, unless it is what --bind takes
        fzf:[!-]*) [ "$previous" != --bind ] || case "$word" in
            *execute*|*reload*|*become*|*transform*) refuse "$word" ;; esac ;;
        fzf:*execute* | fzf:*reload* | fzf:*become* | fzf:*transform* | fzf:--preview* | fzf:--listen* | fzf:--with-shell*) refuse "$word" ;;
        zip:-TT* | zip:--unzip-command*) refuse "$word" ;;
        yq:--security-enable*) refuse "$word" ;;
        openssl:-providers) ;; # only lists them
        openssl:engine | openssl:-engine* | openssl:-provider* | openssl:-config*) refuse "$word" ;;
    esac
    previous=$word
done

case "$name" in
    fzf) unset FZF_DEFAULT_OPTS FZF_DEFAULT_OPTS_FILE FZF_DEFAULT_COMMAND; exec "$program" "$@" ;;
    rg) unset RIPGREP_CONFIG_PATH; exec "$program" "$@" ;;
    *) exec "$program" "$@" ;;
esac
