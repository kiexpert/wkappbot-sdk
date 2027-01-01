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
# options that only print, or only tune a connection
runs ssh -Q cipher; runs ssh -G host; runs ssh -k host; runs ssh -o TCPKeepAlive=yes -o HostKeyAlias=a -oNumberOfPasswordPrompts=0 host
refused ssh -oIdentityAgent=x host; refused ssh -A host; refused ssh -X host; refused ssh -Q cipher -oProxyCommand=id
runs scp -3 a:x b:y; runs scp -R a:x b:y; runs scp -X nrequests=8 a h:b; refused scp -3A a:x b:y; refused scp -X nrequests=8 -S /x a h:b
runs ssh-keygen -e -f k; runs ssh-keygen -i -f k; runs ssh-keygen -c -C note -f k; runs ssh-keygen -L -f k-cert.pub
runs ssh-keygen -Y verify -n file -I me -f allowed -s sig; runs ssh-keygen -s ca -I id -n user -V +1d -z 1 k.pub; runs ssh-keygen -r host -f k
runs ssh-keygen -k -f krl -s ca k.pub; runs ssh-keygen -Q -f krl k.pub
refused ssh-keygen -s ca -D /x -I id k.pub; refused ssh-keygen -eD /x; refused ssh-keygen -Y sign -w /x -f k; refused ssh-keygen -U -s ca k.pub
runs kubectl completion bash; runs kubectl debug p --image=busybox
runs kubectl -v=6 get pods; runs kubectl -v6 get pods; runs kubectl --as x --as-group g get pods; runs kubectl --certificate-authority ca --client-certificate c --client-key k get pods
runs kubectl --tls-server-name n --proxy-url u --cache-dir d get pods; runs kubectl --disable-compression --warnings-as-errors get pods
refused kubectl --as get foo; refused kubectl --as x edit cm y; refused kubectl -v=6 plugin list; refused kubectl kuberc view; refused kubectl --as x kustomize . --enable-helm
runs openssl list -providers; refused openssl list -provider x; refused openssl list -providers -provider-path /x
# a search word is not an action: only an option's own text and the word after --bind can hold one
runs fzf -f transform; runs fzf -f x --query 'reload execute'
refused fzf --bind=a:become:id; refused fzf --bind a:transform:id -f x; refused fzf --prompt --bind 'a:execute(id)'; refused fzf --prompt -f '--bind=a:execute(id)'
# gh: only listed verbs, no extension/alias/copilot, no browser or editor flag, and its own editor/browser/pager
printf '#!/bin/sh\necho RAN\n' > "$T/libwkt_gh.so"; chmod +x "$T/libwkt_gh.so"; ln -s guard.sh "$T/gh"
runs gh --version; runs gh pr list; runs gh api repos/x/y; runs gh browse -n; runs gh browse --no-browser
runs gh issue create -t t -b b; runs gh pr diff -e '*.md'; runs gh auth status; runs gh --help; runs gh exit-codes
refused gh extension install cli/cli; refused gh extension list; refused gh copilot suggest x; refused gh co
refused gh alias set --shell x id; refused gh alias list; refused gh codespace ssh; refused gh skill install x
refused gh pr view 1 --web; refused gh pr list -w; refused gh browse; refused gh browse -R o/r
refused gh pr create --editor; refused gh pr create -e; refused gh issue comment 1 -e; refused gh -- repo list
# gh event: only "event listen", as the first two words; a flag before or between them can make gh read another command
runs gh event listen --resource https://github.com/o/r/pull/1 --event com.github.pull_request.state.changed.v1 --timeout 20s
runs gh event listen --help
refused gh event; refused gh event --help; refused gh event other; refused gh event subscription list
refused gh event subscription delete x; refused gh event subscription listen
refused gh event --resource listen subscription delete x; refused gh event -x listen subscription list
refused gh event -- listen; refused gh -x event listen; refused gh --repo o/r event listen
# -w is --workflow, --wiki and --allow-write in these three, not the browser
runs gh run list -w build.yml; runs gh run list -L 3 -w build.yml; runs gh browse -w --no-browser; runs gh repo deploy-key add k.pub -w
refused gh run view 1 -w; refused gh run list --web; refused gh browse -w; refused gh repo deploy-key list -w; refused gh run -R list view -w
# attestation reads and verifies; an OCI image or registry makes gh run docker's credential programs
runs gh attestation verify f -o github; runs gh attestation download f -R o/r; runs gh attestation trusted-root
refused gh attestation verify oci://h/i -o github; refused gh attestation verify f --bundle-from-oci; refused gh attestation download f --bundle-from-oci=true
refused gh at verify f; refused gh agent-task list; refused gh preview prompter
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
