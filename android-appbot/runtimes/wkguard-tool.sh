#!/system/bin/sh
# Some tools can start another program from an argument, which the command gate never reads. The tool's name is a link
# to this file; the ordinary forms of those arguments are refused and everything else goes to the program unchanged.
# It is a guard, not a sandbox: the program beside this file, named by its full path, is not covered.
self=$(readlink -f "$0")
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
        macs|addressfamily|exitonforwardfailure|requesttty|clearallforwardings) ;;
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
            -n|--namespace|--context|--cluster|--user|-s|--server|--token|--kubeconfig|--request-timeout|-v) skip=1 ;;
            --*=*|-n?*|--insecure-skip-tls-verify|--help|-h) ;;
            -*) unknown "$word before the command" ;;
            get|describe|logs|apply|create|delete|patch|replace|scale|rollout|label|annotate|exec|cp|port-forward|top|explain|\
            api-resources|api-versions|version|cluster-info|config|auth|wait|expose|run|set|cordon|uncordon|drain|taint|\
            autoscale|certificate|kustomize|events|proxy|attach|help|options) verb=$word; return 0 ;;
            *) unknown "the command $word" ;;
        esac
    done
    return 0
}

# A kubeconfig user may name a program that kubectl runs to get its credentials. kubectl itself reads the files the
# command will use and reports such users without running anything; a config with one, or one it cannot read, is refused.
kube_users() {
    case "$verb" in ''|config|help|options|kustomize) return 0 ;; esac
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
#
# gh also reads its own arguments the way its flag parser (pflag) does: global flags are skipped, a short flag takes
# the rest of its letters or the next word (-X DELETE, -XDELETE, -X=DELETE), a long flag takes its value after = or as
# the next word (--method DELETE, --method=DELETE). The gh policy then judges this final argv, which is what gh acts
# on after every shell expansion, pipe, child process or eval has already happened.

# true when a flag text means true the way pflag and gh's typed fields read it
gh_true() {
    case "$1" in 0|f|F|FALSE|false|False|no|NO|No) return 1 ;; esac
    return 0
}

# one field of "gh api" (-f/-F/--field/--raw-field), given as "key=value"
gh_field() {
    key=${2%%=*}
    [ "$key" != "$2" ] || return 0
    value=${2#*=}
    case "$key" in
        query) case "$value" in
                   @*) case "$1" in F|field) gh_query_file=1 ;; esac ;;
                   *mutation*) gh_mut=1 ;;
               esac ;;
        force) case "$value" in
                   @*) case "$1" in F|field) gh_force=1 ;; esac ;;
                   ''|0|f|F|FALSE|false|False|no|NO|No) ;;
                   *) gh_force=1 ;;
               esac ;;
    esac
}

# the value of one flag of "gh api": $1 the flag (short letter or long name), $2 its value
gh_api_value() {
    case "$1" in
        X|method) gh_method=$2 ;;
        F|field|f|raw-field) gh_field "$1" "$2" ;;
        input) gh_input=1 ;;
    esac
}

gh_api_arg() {
    if [ -z "$gh_ep_set" ]; then gh_ep=$1; gh_ep_set=1; sub=$1
    else gh_ep_multi=1; gh_ep_more="$gh_ep_more $1"
    fi
}

gh_api_scan() {
    gh_help= gh_method= gh_ep= gh_ep_set= gh_ep_multi= gh_ep_more= gh_force= gh_mut= gh_query_file= gh_input= sub=
    take= literal=
    while [ $# -gt 0 ]; do
        word=$1; shift
        if [ -n "$take" ]; then
            gh_api_value "$take" "$word"; take=; continue
        fi
        if [ -n "$literal" ]; then
            gh_api_arg "$word"; continue
        fi
        case "$word" in
            --) literal=1 ;;
            --*=*)
                flag=${word#--}; flag=${flag%%=*}; value=${word#*=}
                case "$flag" in
                    method|field|raw-field) gh_api_value "$flag" "$value" ;;
                    input) gh_input=1 ;;
                    help) gh_true "$value" && gh_help=1 ;;
                esac ;;
            --*)
                flag=${word#--}
                case "$flag" in
                    method|field|raw-field|input|hostname|header|jq|template|preview|cache) take=$flag ;;
                    help) gh_help=1 ;;
                esac ;;
            -?*)
                letters=${word#-}
                while [ -n "$letters" ]; do
                    ch=${letters%"${letters#?}"}; letters=${letters#?}
                    case "$ch" in
                        h) case "$letters" in
                               =*) rest=${letters#=}; letters=; gh_true "$rest" && gh_help=1 ;;
                               *) gh_help=1 ;;
                           esac ;;
                        X|F|f|H|q|p|t)
                            case "$letters" in =*) letters=${letters#=} ;; esac
                            if [ -n "$letters" ]; then
                                gh_api_value "$ch" "$letters"; letters=
                            else
                                take=$ch
                            fi ;;
                        i) case "$letters" in =*) letters= ;; esac ;;
                        *) letters= ;;
                    esac
                done ;;
            *) gh_api_arg "$word" ;;
        esac
    done
}

# which value a short flag takes in this verb: val (takes a value), help, bool, or stop for one gh does not know
gh_short_kind() {
    gh_kind=stop
    case "$1" in
        h)
            case "$verb" in
                auth|config|reference) gh_kind=val ;;
                repo) case "$sub" in create|edit) gh_kind=val ;; *) gh_kind=help ;; esac ;;
                *) gh_kind=help ;;
            esac ;;
        R) gh_kind=val ;;
        *)
            case "$verb" in
                auth) case "$1" in p|s|r|u) gh_kind=val ;; a|t|c|w) gh_kind=bool ;; esac ;;
                repo) case "$1" in d|g|l|r|s|t|p) gh_kind=val ;; c) gh_kind=bool ;; esac ;;
                pr) case "$sub" in
                        merge) case "$1" in b|F|t|A) gh_kind=val ;; d|m|r|s) gh_kind=bool ;; esac ;;
                        *) case "$1" in a|B|b|F|H|l|m|p|r|T|t|s) gh_kind=val ;; c|d|e|f|w) gh_kind=bool ;; esac ;;
                    esac ;;
                release) case "$1" in n|F|t|L|q) gh_kind=val ;; y|d|p) gh_kind=bool ;; esac ;;
                ssh-key) case "$1" in t) gh_kind=val ;; y) gh_kind=bool ;; esac ;;
                secret|variable) case "$1" in a|e|o|b|f|r|v|q|t) gh_kind=val ;; u) gh_kind=bool ;; esac ;;
                issue) case "$1" in a|b|F|l|m|p|T|t) gh_kind=val ;; e|c|w) gh_kind=bool ;; esac ;;
            esac ;;
    esac
}

gh_short_value() {
    [ "$1:$verb" != s:auth ] || gh_scopes=1
}

gh_other_scan() {
    gh_help= gh_vis= gh_admin= gh_showtoken= gh_scopes= sub=
    take= literal=
    while [ $# -gt 0 ]; do
        word=$1; shift
        if [ -n "$take" ]; then
            case "$take" in
                s:*) gh_short_value "${take#s:}" "$word" ;;
                vis) gh_vis=$word ;;
                admin) if gh_true "$word"; then gh_admin=1; else gh_admin=; fi ;;
                showtoken) if gh_true "$word"; then gh_showtoken=1; else gh_showtoken=; fi ;;
                scopes) gh_scopes=1 ;;
            esac
            take=; continue
        fi
        if [ -n "$literal" ]; then
            [ -n "$sub" ] || sub=$word
            continue
        fi
        case "$word" in
            --) literal=1 ;;
            --*=*)
                flag=${word#--}; flag=${flag%%=*}; value=${word#*=}
                case "$flag" in
                    help) gh_true "$value" && gh_help=1 ;;
                    visibility) [ "$verb" = repo ] && gh_vis=$value ;;
                    admin) [ "$verb" = pr ] && { if gh_true "$value"; then gh_admin=1; else gh_admin=; fi; } ;;
                    show-token) [ "$verb" = auth ] && { if gh_true "$value"; then gh_showtoken=1; else gh_showtoken=; fi; } ;;
                    scopes) [ "$verb" = auth ] && gh_scopes=1 ;;
                esac ;;
            --*)
                flag=${word#--}
                case "$flag" in
                    help) gh_help=1; continue ;;
                    repo|hostname) take=val; continue ;;
                esac
                case "$verb" in
                    auth) case "$flag" in
                              user|remove-scopes|git-protocol|json|jq|template) take=val ;;
                              scopes) gh_scopes=1; take=val ;;
                              show-token) gh_showtoken=1 ;;
                          esac ;;
                    repo) case "$flag" in
                              visibility) take=vis ;;
                              description|homepage|default-branch|add-topic|remove-topic|squash-merge-commit-message|gitignore|license|source|remote|team) take=val ;;
                              template) [ "$sub" = create ] && take=val ;;
                          esac ;;
                    pr) case "$flag" in
                            admin) gh_admin=1 ;;
                            body|body-file|subject|match-head-commit|author-email|base|head|title|label|assignee|author|reviewer|milestone|project|recover|attach|json|jq|template|state|search|limit|branch|color|add-label|remove-label|add-assignee|remove-assignee) take=val ;;
                        esac ;;
                    release) case "$flag" in
                                 title|notes|notes-file|target|discussion-category|notes-start-tag|json|jq|template|limit) take=val ;;
                             esac ;;
                    ssh-key) case "$flag" in title|type|json|jq|template) take=val ;; esac ;;
                    secret|variable) case "$flag" in
                                         app|env|org|body|env-file|repos|visibility|json|jq|template) take=val ;;
                                     esac ;;
                    issue) case "$flag" in
                               body|body-file|label|milestone|project|template|title|assignee|json|jq|attach|parent|type|recover|blocked-by|blocking) take=val ;;
                           esac ;;
                esac ;;
            -?*)
                letters=${word#-}
                while [ -n "$letters" ]; do
                    ch=${letters%"${letters#?}"}; letters=${letters#?}
                    gh_short_kind "$ch"
                    case "$gh_kind" in
                        help)
                            case "$letters" in
                                =*) rest=${letters#=}; letters=; gh_true "$rest" && gh_help=1 ;;
                                *) gh_help=1 ;;
                            esac ;;
                        val)
                            case "$letters" in =*) letters=${letters#=} ;; esac
                            if [ -n "$letters" ]; then
                                value=$letters; letters=
                                gh_short_value "$ch" "$value"
                            else
                                take="s:$ch"
                            fi ;;
                        bool)
                            case "$ch:$verb" in
                                t:auth) gh_showtoken=1 ;;
                            esac
                            case "$letters" in
                                =*) rest=${letters#=}; letters=
                                    case "$ch:$verb" in
                                        t:auth) if gh_true "$rest"; then gh_showtoken=1; else gh_showtoken=; fi ;;
                                    esac ;;
                            esac ;;
                        *)
                            letters= ;;
                    esac
                done ;;
            *) [ -n "$sub" ] || sub=$word ;;
        esac
    done
}

gh_command() {
    verb= sub= gh_help= gh_method= gh_ep= gh_ep_set= gh_ep_multi= gh_ep_more= gh_force= gh_mut= gh_query_file= gh_input= \
    gh_vis= gh_admin= gh_showtoken= gh_scopes=
    # the words before the command: only the selectors some commands inherit and help/version
    while [ $# -gt 0 ]; do
        case "$1" in
            --help) gh_help=1; shift ;;
            --help=*) value=${1#--help=}; gh_true "$value" && gh_help=1; shift ;;
            --version|--version=*) shift ;;
            -h) gh_help=1; shift ;;
            --repo|--hostname|-R|-H) shift; [ $# -gt 0 ] && shift ;;
            --repo=*|--hostname=*|-R?*|-H?*) shift ;;
            --) unknown "the -- before the command" ;;
            -*) unknown "the flag $1 before the command" ;;
            *) verb=$1; shift; break ;;
        esac
    done
    case "$verb" in
        api) gh_api_scan "$@" ;;
        '') ;;
        *) gh_other_scan "$@" ;;
    esac
    case "$verb" in
        ''|accessibility|actions|api|auth|browse|cache|completion|config|discussion|environment|exit-codes|formatting|\
        gist|gpg-key|help|issue|label|licenses|mintty|org|pr|project|reference|release|repo|ruleset|run|search|secret|\
        ssh-key|status|telemetry|variable|version|workflow) ;;
        *) unknown "the command $verb" ;;
    esac
}

# Whose final argv reached gh after shell expansion. A message names the command, never an argument or its value.
block() { echo "$name: refused: $1" >&2; exit 126; }

# gh api: force=true is refused; a graphql mutation is refused; a DELETE is normal only for the issue, pull request,
# label and milestone sub-resources of a repository, while a repository, git ref, content, environment, release ...
# DELETE is refused.
gh_api_policy() {
    [ -z "$gh_force" ] || block "gh api with force=true changes a ref or an object by force"
    if [ -n "$gh_ep_multi" ]; then
        # gh api takes one endpoint; another word means a flag value this guard did not read as one, so read all of
        # them as the endpoint: a graphql query that cannot be read is refused and so is any DELETE
        case " $gh_ep $gh_ep_more " in
            *[Gg][Rr][Aa][Pp][Hh][Qq][Ll]*)
                if [ -n "$gh_input" ] || [ -n "$gh_query_file" ] || [ -n "$gh_mut" ]; then
                    block "gh api graphql with a query the guard cannot read"
                fi ;;
        esac
        case "$gh_method" in [Dd][Ee][Ll][Ee][Tt][Ee]) block "gh api DELETE on an endpoint that can delete repository data" ;; esac
    fi
    p=$gh_ep
    case "$p" in *\?*) p=${p%%\?*} ;; esac
    case "$p" in *://*) p=${p#*://}; case "$p" in */*) p=${p#*/} ;; *) p= ;; esac ;; esac
    while [ -n "$p" ]; do case "$p" in /*) p=${p#/} ;; *) break ;; esac; done
    while [ -n "$p" ]; do case "$p" in */) p=${p%/} ;; *) break ;; esac; done
    case "$p" in
        ''|*/*) ;;
        [Gg][Rr][Aa][Pp][Hh][Qq][Ll])
            if [ -n "$gh_input" ] || [ -n "$gh_query_file" ]; then
                block "gh api graphql with a query the guard cannot read"
            fi
            [ -z "$gh_mut" ] || block "gh api graphql mutation changes GitHub data"
            return 0 ;;
    esac
    case "$gh_method" in [Dd][Ee][Ll][Ee][Tt][Ee]) ;; *) return 0 ;; esac
    case "$p" in *..*|*%2[eE]*) block "gh api DELETE on an endpoint that can delete repository data" ;; esac
    r=$p
    case "$r" in */*) s1=${r%%/*}; r=${r#*/} ;; *) s1=$r; r= ;; esac
    case "$r" in '') s2= ;; */*) s2=${r%%/*}; r=${r#*/} ;; *) s2=$r; r= ;; esac
    case "$r" in '') s3= ;; */*) s3=${r%%/*}; r=${r#*/} ;; *) s3=$r; r= ;; esac
    case "$r" in '') s4= ;; */*) s4=${r%%/*}; r=${r#*/} ;; *) s4=$r; r= ;; esac
    srest=$r
    case "$s1" in [Rr][Ee][Pp][Oo][Ss]) ;; *) block "gh api DELETE on an endpoint that can delete repository data" ;; esac
    if [ -z "$s2" ] || [ -z "$s3" ] || [ -z "$s4" ] || [ -z "$srest" ]; then
        block "gh api DELETE on an endpoint that can delete repository data"
    fi
    case "$s4" in
        [Ii][Ss][Ss][Uu][Ee][Ss]|[Pp][Uu][Ll][Ll][Ss]|[Ll][Aa][Bb][Ee][Ll][Ss]|[Mm][Ii][Ll][Ee][Ss][Tt][Oo][Nn][Ee][Ss]) ;;
        *) block "gh api DELETE on an endpoint that can delete repository data" ;;
    esac
}

gh_policy() {
    [ -z "$gh_help" ] || return 0
    case "$verb" in
        auth) case "$sub" in
                  token) block "gh auth token prints the GitHub credential" ;;
                  git-credential) block "gh auth git-credential hands out the GitHub credential" ;;
                  setup-git) block "gh auth setup-git installs a git credential helper" ;;
                  status) [ -z "$gh_showtoken" ] || block "gh auth status --show-token prints the GitHub credential" ;;
                  refresh) [ -z "$gh_scopes" ] || block "gh auth refresh --scopes changes the credential's permissions" ;;
              esac ;;
        repo) case "$sub" in
                  delete) block "gh repo delete removes a repository" ;;
                  edit) case "$gh_vis" in
                            [Pp][Uu][Bb][Ll][Ii][Cc]) block "gh repo edit --visibility public makes a repository public" ;;
                        esac ;;
              esac ;;
        release) [ "$sub" != delete ] || block "gh release delete removes a release" ;;
        ssh-key) [ "$sub" != delete ] || block "gh ssh-key delete removes an SSH key" ;;
        pr) case "$sub" in
                merge) [ -z "$gh_admin" ] || block "gh pr merge --admin merges without the required checks" ;;
            esac ;;
        secret) case "$sub" in
                    list|set|delete|remove) block "gh secret handles repository secrets, which the guard does not allow" ;;
                esac ;;
        variable) case "$sub" in
                      list|set|delete|get|remove) block "gh variable handles repository variables, which the guard does not allow" ;;
                  esac ;;
        api) gh_api_policy ;;
    esac
    return 0
}

case "$name" in
    ssh)
        options 46CNTVnqvxasty plLRDbcmio 2 "$@"
        unset SSH_ASKPASS SSH_ASKPASS_REQUIRE SSH_SK_PROVIDER
        mkdir -p "$HOME/.ssh"
        # no config file is read; OpenSSH takes its home from the password database, so the key places are named here
        exec "$program" -F none -o "UserKnownHostsFile=$HOME/.ssh/known_hosts" -o "IdentityFile=$HOME/.ssh/id_ed25519" \
            -o StrictHostKeyChecking=accept-new "$@" ;;
    scp)
        options 46BCpqrvTO Pilco 0 "$@"
        unset SSH_ASKPASS SSH_ASKPASS_REQUIRE SSH_SK_PROVIDER
        # scp connects through the ssh beside this file, so the same guard holds for it
        exec "$program" -S "${0%/*}/ssh" "$@" ;;
    ssh-keygen)
        options qylpHBv tbfNCmEPRFan 0 "$@"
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
        for word in "$@"; do
            case "$word" in
                --web|--web=*|-w|-w=*) refuse "the browser flag $word, which" ;;
                --editor|--editor=*) refuse "the editor flag $word, which" ;;
                -e|-e=*) case "$verb:$sub" in
                    issue:create|issue:comment|pr:create|pr:comment) refuse "the editor flag $word, which" ;;
                esac ;;
                --no-browser|--no-browser=*|-n) browse=1 ;;
            esac
        done
        [ "$verb" != browse ] || [ -n "$browse" ] || refuse "browse without --no-browser, which"
        gh_policy
        # no program from the environment or gh's config file: a missing "true" only makes the command fail
        unset EDITOR VISUAL GIT_EDITOR GH_EDITOR GH_BROWSER BROWSER PAGER GH_PAGER
        export GH_EDITOR=true GH_BROWSER=true GH_PAGER=cat
        # no usage statistics and no daily look for a newer gh: the app decides what leaves the phone and what it runs
        export GH_TELEMETRY=false GH_NO_UPDATE_NOTIFIER=1
        exec "$program" "$@" ;;
esac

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
