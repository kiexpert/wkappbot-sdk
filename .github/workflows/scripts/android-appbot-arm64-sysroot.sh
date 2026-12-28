#!/usr/bin/env bash
# Puts the arm64 bionic linker, libraries, sh and toybox of Google's API 34 arm64 system image at /system and /apex, so that
# qemu-user can run the APK's arm64 programs on this (throwaway CI) machine. It only adds: it stops if either path exists.
# Usage: android-appbot-arm64-sysroot.sh --install [ELF...]   (with no arguments it does nothing)
# Each ELF named brings the system libraries it needs; libraries that sit beside it are its own and are left alone.
set -euo pipefail
if [ "${1:-}" != --install ]; then echo "usage: $0 --install (nothing done)"; exit 0; fi
here="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d "${RUNNER_TEMP:?}/arm64.XXXXXX")"; root="$work/root"; tmp="$work/tmp"
mkdir -p "$root/apex/com.android.runtime/bin" "$root/apex/com.android.runtime/lib64/bionic" "$root/system/bin" "$root/system/lib64" "$tmp"

curl -fsSL --retry 3 -o "$tmp/image.zip" https://dl.google.com/android/repository/sys-img/android/arm64-v8a-34_r04.zip
echo "d9f2011131919abe952814e041f16f317242c3fa  $tmp/image.zip" | sha1sum -c --quiet
unzip -q "$tmp/image.zip" arm64-v8a/system.img -d "$tmp"
python3 -I "$here/android-appbot-lp-extract.py" "$tmp/arm64-v8a/system.img" system "$tmp/system.ext4"

dump() { debugfs -R "dump $2 $3" "$1" >/dev/null 2>&1; [ -s "$3" ]; }
dump "$tmp/system.ext4" /system/apex/com.android.runtime.apex "$tmp/runtime.apex"
unzip -q "$tmp/runtime.apex" apex_payload.img -d "$tmp"
dump "$tmp/apex_payload.img" /bin/linker64 "$root/apex/com.android.runtime/bin/linker64"
for lib in libc libm libdl libdl_android; do
  dump "$tmp/apex_payload.img" "/lib64/bionic/$lib.so" "$root/apex/com.android.runtime/lib64/bionic/$lib.so"
  ln -s "../../apex/com.android.runtime/lib64/bionic/$lib.so" "$root/system/lib64/$lib.so"
done
ln -s ../../apex/com.android.runtime/bin/linker64 "$root/system/bin/linker64"
for bin in sh toybox; do dump "$tmp/system.ext4" "/system/bin/$bin" "$root/system/bin/$bin"; done
ln -s toybox "$root/system/bin/cat"
chmod +x "$root/system/bin/sh" "$root/system/bin/toybox" "$root/apex/com.android.runtime/bin/linker64"
# the libraries those two need, and theirs, and the same for the files named on the command line
shift
queue=("$root/system/bin/sh" "$root/system/bin/toybox" "$@")
while [ ${#queue[@]} -gt 0 ]; do
  file="${queue[0]}"; queue=("${queue[@]:1}")
  for lib in $(readelf -d "$file" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p'); do
    [ -e "$root/system/lib64/$lib" ] && continue
    [ -e "$(dirname "$file")/$lib" ] && continue
    dump "$tmp/system.ext4" "/system/lib64/$lib" "$root/system/lib64/$lib" || { echo "::error::no $lib in the image"; exit 1; }
    queue+=("$root/system/lib64/$lib")
  done
done
if [ -e /system ] || [ -e /apex ]; then echo "::error::/system or /apex already exists"; exit 1; fi
sudo cp -a "$root/system" /system
sudo cp -a "$root/apex" /apex
echo "arm64 bionic ready: $(/system/bin/toybox uname -m)"
