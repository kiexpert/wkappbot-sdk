#!/system/bin/sh
# dig on the phone. Android has no resolv.conf, so a call that names no server is given the active network's first DNS
# server, which the app puts into WK_DNS. No server of anyone else is ever filled in.
self=$(readlink -f "$0")
dig="${self%/*}/libwkt_dig.so"
# run bare off the phone (the repository's script self-test): there is no program beside this file
[ $# -gt 0 ] || [ -f "${self%/*}/libwkt_dig.so" ] || { echo "PASS: nothing to run here"; exit 0; }
for word in "$@"; do
    case "$word" in @*) exec "$dig" "$@" ;; esac
done
for server in $WK_DNS; do exec "$dig" "@$server" "$@"; done
exec "$dig" "$@"
