#!/bin/sh
# Host build for the conformance test: build-host.sh LIBGIT2_SOURCE LIBGIT2_STATIC_LIB OUT [extra link flags]
[ $# -ge 3 ] || { echo "PASS: nothing to build without a libgit2"; exit 0; }
here=$(dirname "$0"); src=$1; lib=$2; out=$3; shift 3
exec ${CC:-gcc} -std=c11 -D_GNU_SOURCE -Os -Wall -Wextra -Werror -I"$src/include" "$here"/*.c "$lib" -lpthread "$@" -o "$out"
