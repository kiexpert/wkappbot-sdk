#!/system/bin/sh
# ssh on the phone. OpenSSH takes the home folder from the password database, which is not the app's HOME, so the key
# and known_hosts places are named here. No config file is read: a config file can run programs (ProxyCommand) that the
# command text does not show.
self=$(readlink -f "$0")
# run bare off the phone (the repository's script self-test): there is no program beside this file
[ $# -gt 0 ] || [ -f "${self%/*}/libwkt_ssh.so" ] || { echo "PASS: nothing to run here"; exit 0; }
# options that start a program, or a config file that may hold them, are not read by the command gate
previous=
for word in "$@"; do
    case "$previous$word" in
        -o*[Cc][Oo][Mm][Mm][Aa][Nn][Dd]* | -F*) echo "ssh: refused: $word can start a program the command gate does not see" >&2; exit 126 ;;
    esac
    case "$word" in -o | -F) previous=$word ;; *) previous= ;; esac
done
mkdir -p "$HOME/.ssh"
exec "${self%/*}/libwkt_ssh.so" -F /dev/null -o "UserKnownHostsFile=$HOME/.ssh/known_hosts" \
    -o "IdentityFile=$HOME/.ssh/id_ed25519" -o StrictHostKeyChecking=accept-new "$@"
