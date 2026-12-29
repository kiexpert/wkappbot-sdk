#!/usr/bin/env bash
# A release tag must be wkhush-v<version> of the program it ships.
# usage: tag_check.sh TAG WKHUSH_BINARY    (no argument: self-test with a stand-in program, makes no tag)
set -eu
if [ $# -eq 0 ]; then
    d=$(mktemp -d); trap 'rm -rf "$d"' EXIT
    printf '#!/bin/sh\necho "wkhush 1.2.3 (stand-in)"\n' > "$d/wkhush"; chmod +x "$d/wkhush"
    bash "$0" wkhush-v1.2.3 "$d/wkhush" > /dev/null || { echo "FAIL: the right tag is refused"; exit 1; }
    for wrong in wkhush-v1.2.4 wkhush-v1.2 v1.2.3 wkhush-v1.2.3-rc1; do
        ! bash "$0" "$wrong" "$d/wkhush" > /dev/null || { echo "FAIL: $wrong is accepted"; exit 1; }
    done
    ! bash "$0" wkhush-v1.2.3 "$d/absent" > /dev/null 2>&1 || { echo "FAIL: a missing program is accepted"; exit 1; }
    echo "PASS: only wkhush-v1.2.3 is accepted for a program of version 1.2.3"
    exit 0
fi
version=$("$2" --version | awk 'NR==1 && $1=="wkhush" {print $2}')
[ -n "$version" ] || { echo "STOP: '$2 --version' printed no wkhush version"; exit 1; }
if [ "$1" != "wkhush-v$version" ]; then
    echo "STOP: the tag is '$1', the built program is version $version: the tag must be wkhush-v$version"
    exit 1
fi
echo "tag $1 matches the built program"
