#!/system/bin/sh
# dig on the phone. Android has no resolv.conf, so a call that names no server is given the active network's first DNS
# server, which the app puts into WK_DNS. No server of anyone else is ever filled in.
self=$(readlink -f "$0")
dig="${self%/*}/libwkt_dig.so"
for word in "$@"; do
    case "$word" in @*) exec "$dig" "$@" ;; esac
done
for server in $WK_DNS; do exec "$dig" "@$server" "$@"; done
exec "$dig" "$@"
