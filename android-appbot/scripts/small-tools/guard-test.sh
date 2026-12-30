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
# ssh, scp, ssh-keygen, kubectl: allow-lists
for n in ssh scp; do printf '#!/bin/sh\necho RAN\n' > "$T/libwkt_$n.so"; chmod +x "$T/libwkt_$n.so"; ln -s guard.sh "$T/$n"; done
printf '#!/bin/sh\necho RAN\n' > "$T/libwkt_ssh_keygen.so"; chmod +x "$T/libwkt_ssh_keygen.so"; ln -s guard.sh "$T/ssh-keygen"
HOME="$T/home"; export HOME
# the stand-in kubectl reports FAKE_USERS as the kubeconfig's credential programs
printf '#!/bin/sh\ncase "$*" in *jsonpath*) printf %%s "$FAKE_USERS"; exit ${FAKE_VIEW_RC:-0} ;; *) echo RAN ;; esac\n' > "$T/libwkt_kubectl.so"
chmod +x "$T/libwkt_kubectl.so"; ln -s guard.sh "$T/kubectl"
for w in -oProxyCommand=id -o'proxycommand id' -oLocalCommand=id -oKnownHostsCommand=id -oPKCS11Provider=x -oInclude=x \
         -oPermitLocalCommand=yes -oControlMaster=yes -oRemoteCommand=id -F/x -Jh -I/x -Sx -M -E/x -W -K; do refused ssh "$w" host; done
refused ssh -o ProxyCommand=id host; refused ssh -o 'ProxyCommand id' host; refused ssh -Tvo ProxyCommand=id host
refused ssh host -oProxyCommand=id; refused ssh -p 22 host -F /x
refused ssh -- host -oProxyCommand=id; refused ssh -T -- host -F /x; runs ssh -- host ls -l
runs ssh -V; runs ssh -T -o BatchMode=yes git@example.com; runs ssh -p22 -i key host; runs ssh -o ConnectTimeout=5 host 'ls -F'
runs ssh host cmd -oProxyCommand=id; runs ssh -x -oPermitLocalCommand=no -oClearAllForwardings=yes -oRemoteCommand=none -oRequestTTY=no -oControlMaster=no -oForwardAgent=no -l u -p 22 -s host sftp
refused scp -S /x a h:b; refused scp -D /x a h:b; refused scp -J h a h:b; refused scp -F x a h:b; refused scp -o ProxyCommand=id a h:b
refused scp a h:b -oProxyCommand=id; refused scp -rS/x a h:b
runs scp -r -P 22 -i key d h:d; runs scp -O a h:b
refused ssh-keygen -D /x; refused ssh-keygen -w /x; refused ssh-keygen -K; refused ssh-keygen -yD /x
runs ssh-keygen -q -t ed25519 -N '' -f k; runs ssh-keygen -y -f k; runs ssh-keygen -l -f k
refused kubectl edit cm x; refused kubectl diff -f x; refused kubectl plugin list; refused kubectl foo; refused kubectl -n a foo
refused kubectl config set-credentials u --exec-command=sh; refused kubectl kustomize . --enable-alpha-plugins; refused kubectl kustomize . --enable-helm
refused kubectl --match-server-version get pods
runs kubectl version --client; runs kubectl -n ns get pods; runs kubectl --kubeconfig f --context=c get pods
runs kubectl exec p -- ls --exec-command; runs kubectl create configmap c --from-file=a=b --dry-run=client -o yaml; runs kubectl
export FAKE_USERS=/bin/sh
refused kubectl get pods; refused kubectl --kubeconfig f apply -f x; refused kubectl exec p -- ls
runs kubectl config view
FAKE_USERS=; export FAKE_VIEW_RC=1; refused kubectl get pods; unset FAKE_VIEW_RC
# gh: only listed verbs, no extension/alias/copilot, no browser or editor flag, and its own editor/browser/pager
printf '#!/bin/sh\necho RAN\n' > "$T/libwkt_gh.so"; chmod +x "$T/libwkt_gh.so"; ln -s guard.sh "$T/gh"
runs gh --version; runs gh pr list; runs gh api repos/x/y; runs gh browse -n; runs gh browse --no-browser
runs gh issue create -t t -b b; runs gh pr diff -e '*.md'; runs gh auth status; runs gh --help; runs gh exit-codes
refused gh extension install cli/cli; refused gh extension list; refused gh copilot suggest x; refused gh co
refused gh alias set --shell x id; refused gh alias list; refused gh codespace ssh; refused gh skill install x
refused gh pr view 1 --web; refused gh pr list -w; refused gh browse; refused gh browse -R o/r
refused gh pr create --editor; refused gh pr create -e; refused gh issue comment 1 -e; refused gh -- repo list
# gh policy on the final argv: credentials, destroying commands, gh api pflag forms, graphql mutations, force=true
refused gh auth token; refused gh auth token --hostname github.com; refused gh --hostname github.com auth token
refused gh auth -h github.com token; refused gh auth git-credential get; refused gh auth setup-git
refused gh auth status -t; refused gh auth status --show-token; refused gh auth status -at; refused gh auth status -th github.com
refused gh auth refresh --scopes repo,delete_repo; refused gh auth refresh --scopes=repo; refused gh auth refresh -s repo
refused gh repo delete octo/demo --yes; refused gh repo delete octo/demo
refused gh repo edit octo/demo --visibility public; refused gh repo edit octo/demo --visibility=public
refused gh repo edit --visibility public octo/demo; refused gh repo edit --description x --visibility public
refused gh release delete v1 --yes; refused gh release delete v1; refused gh ssh-key delete 123 --yes
refused gh pr merge 1638 --admin --squash; refused gh pr merge --admin 1638; refused gh pr merge 1638 --admin=true
refused gh secret list; refused gh secret set ACTIONS_TOKEN --body x; refused gh secret delete FOO
refused gh variable list; refused gh variable set X --body y; refused gh variable delete X --yes; refused gh variable get X
refused gh api -X DELETE repos/octo/demo; refused gh api -X=DELETE repos/octo/demo; refused gh api -XDELETE repos/octo/demo
refused gh api --method DELETE repos/octo/demo; refused gh api --method=DELETE repos/octo/demo; refused gh api -X delete repos/octo/demo
refused gh api -X DELETE /repos/octo/demo/; refused gh api -X DELETE https://api.github.com/repos/octo/demo
refused gh api -X DELETE repos/octo/demo/git/refs/heads/x; refused gh api -X DELETE repos/octo/demo/branches/main
refused gh api --method DELETE repos/octo/demo/git/refs/heads/x; refused gh api -XDELETE repos/octo/demo/branches/main
refused gh api -X DELETE repos/octo/demo/contents/README.md -f message=x -f sha=abc
refused gh api -X DELETE repos/octo/demo/environments/production; refused gh api -X DELETE repos/octo/demo/releases/1
refused gh api -X DELETE repos/octo/demo/issues/../contents/README.md; refused gh api -X DELETE repos/octo/demo/issues/%2e%2e/contents/x
refused gh api -X DELETE repos/octo/demo/contents/issues/x
refused gh api -X PATCH repos/octo/demo/git/refs/heads/x -Fforce=true -F sha=abc
refused gh api -X PATCH repos/octo/demo/git/refs/heads/x -F force=true -F sha=abc
refused gh api -X PATCH repos/octo/demo/git/refs/heads/x --field=force=true --field=sha=abc
refused gh api -X PATCH repos/octo/demo/git/refs/heads/x --raw-field=force=true
refused gh api -X PATCH repos/octo/demo/git/refs/heads/x -f force=true; refused gh api -X PATCH repos/octo/demo/git/refs/heads/x -F force=1
refused gh api -X PATCH repos/octo/demo/git/refs/heads/x -F force=@f
refused gh api graphql -f 'query=mutation { deleteRepository(input: {repositoryId: "x"}) { clientMutationId } }'
refused gh api graphql -fquery=mutation_deleteRef; refused gh api graphql --field='query=mutation { deleteRef }'
refused gh api graphql -F query=@q.graphql; refused gh api graphql --input q.json; refused gh api --input q.json graphql
refused gh api -X POST graphql -f query='mutation { deleteRepository }'
refused gh api graphql -f 'query=query { viewer { login } }' -f 'query=mutation { x }'; refused gh api -X DELETE graphql --input q.json
refused gh -R octo/demo api -X DELETE repos/octo/demo; refused gh --repo=octo/demo api --method DELETE repos/octo/demo
refused gh api -X DELETE repos/octo/demo --hostname x; refused gh api --hostname x -X DELETE repos/octo/demo
refused gh api -X GET -X DELETE repos/octo/demo; refused gh api -i -X DELETE repos/o/r; refused gh auth token --help=false
runs gh pr list --json number; runs gh pr list --repo octo/demo --json number; runs gh --repo octo/demo pr list --json number
runs gh -R octo/demo pr list; runs gh issue view 1432; runs gh pr diff 7 --repo octo/demo
runs gh api repos/x/y; runs gh api -X GET repos/octo/demo; runs gh api repos/octo/demo/issues/7/comments
runs gh api -X DELETE repos/octo/demo/issues/7/labels/bug; runs gh api -X DELETE repos/octo/demo/labels/bug
runs gh api -X DELETE repos/octo/demo/pulls/comments/9; runs gh api -X DELETE repos/octo/demo/milestones/2
runs gh api -X DELETE repos/o/r/issues/7/labels/bug; runs gh api -X DELETE repos/{owner}/{repo}/issues/7/labels/bug
runs gh api -X PATCH repos/octo/demo/git/refs/heads/x -F sha=abc; runs gh api -X PATCH repos/octo/demo/git/refs/heads/x -F force=false -F sha=abc
runs gh api -X PATCH repos/octo/demo/git/refs/heads/x -F sha=abc -X GET
runs gh api graphql -f 'query=query { viewer { login } }'; runs gh api graphql -f query='{ viewer { login } }'
runs gh api graphql --field query='query { viewer { login } }'; runs gh api --field=query='query { viewer { login } }' graphql
runs gh api -X DELETE repos/octo/demo/issues/7/labels/bug --help
runs gh auth status --show-token=false; runs gh auth status --hostname github.com; runs gh auth status -h github.com
runs gh auth status -t --show-token=false; runs gh auth token --help; runs gh auth setup-git --help
runs gh repo edit --visibility private octo/demo; runs gh repo edit octo/demo --visibility internal
runs gh repo delete --help; runs gh repo delete octo/demo --help; runs gh repo delete -h
runs gh release list; runs gh release delete --help; runs gh release delete v1 -y --help
runs gh pr merge 1638 --squash; runs gh pr merge 1638 --admin=false; runs gh pr merge 1638 -m --admin=false
runs gh secret list --help; runs gh variable list --help; runs gh variable set X --body y --help
runs gh ssh-key list; runs gh ssh-key delete --help; runs gh --version
row "a gh refusal names the command, never the argument value" \
    'out=$(sh "$T/gh" secret set ACTIONS_TOKEN --body SUPERSECRET123 2>&1); rc=$?; [ $rc -ne 0 ] && case "$out" in *SUPERSECRET*|*ACTIONS_TOKEN*) false ;; *) true ;; esac'
row "a gh api refusal repeats no endpoint" \
    'out=$(sh "$T/gh" api -X DELETE repos/octo/demo 2>&1); rc=$?; [ $rc -ne 0 ] && case "$out" in *repos/*|*octo*) false ;; *) true ;; esac'
printf '#!/bin/sh\necho "$GH_EDITOR|$GH_BROWSER|$GH_PAGER"\n' > "$T/libwkt_gh.so"
row "gh gets its own editor, browser and pager, not the environment's" \
    '[ "$(EDITOR=vim GH_EDITOR=vim GH_BROWSER=xdg-open GH_PAGER=less sh "$T/gh" pr list)" = "true|true|cat" ]'
printf '#!/bin/sh\necho "$GH_TELEMETRY|$GH_NO_UPDATE_NOTIFIER"\n' > "$T/libwkt_gh.so"
row "gh sends no usage data and looks for no new version, whatever the environment says" \
    '[ "$(GH_TELEMETRY=log GH_NO_UPDATE_NOTIFIER= sh "$T/gh" pr list)" = "false|1" ]'
rm "$T/libwkt_rg.so"
row "a missing program with no argument is a failure, not a pass" '! sh "$T/rg" >/dev/null 2>&1'
row "the script run under its own name off the phone does nothing and exits 0" 'sh "$here/wkguard-tool.sh" >/dev/null'
rm -rf "$T"
echo "RESULT $pass/$total"
[ $pass -eq $total ]
