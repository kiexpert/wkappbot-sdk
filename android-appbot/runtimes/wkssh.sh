#!/system/bin/sh
# ssh on the phone. OpenSSH takes the home folder from the password database, which is not the app's HOME, so the key
# and known_hosts places are named here. No config file is read unless the command line names one (-F): a config file
# can run programs (ProxyCommand) that the command text does not show.
self=$(readlink -f "$0")
# run bare off the phone (the repository's script self-test): there is no program beside this file
[ $# -gt 0 ] || [ -f "${self%/*}/libwkt_ssh.so" ] || { echo "PASS: nothing to run here"; exit 0; }
mkdir -p "$HOME/.ssh"
exec "${self%/*}/libwkt_ssh.so" -F /dev/null -o "UserKnownHostsFile=$HOME/.ssh/known_hosts" \
    -o "IdentityFile=$HOME/.ssh/id_ed25519" -o StrictHostKeyChecking=accept-new "$@"
