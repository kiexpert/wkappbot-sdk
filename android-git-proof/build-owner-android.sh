#!/usr/bin/env bash
set -euo pipefail
if [[ "${1:-}" == "" ]]; then echo "usage: $0 ABSOLUTE_NDK_DIRECTORY ABSOLUTE_OUTPUT_DIRECTORY"; exit 0; fi
[[ $# == 2 && "$1" == /* && "$2" == /* ]]
ndk="$1"
out="$2"
root="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
curl --fail --silent --show-error --location --proto '=https' \
  https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-3.6.8/mbedtls-3.6.8.tar.bz2 -o "$work/mbedtls.tar.bz2"
printf '%s  %s\n' bc54b818e87f49c0b3281dd85d24adaede0e63b4e822e3fbd49c005a38b9595b "$work/mbedtls.tar.bz2" | sha256sum -c
tar xf "$work/mbedtls.tar.bz2" -C "$work"
notices="$out-notices/native-git"
mkdir -p "$notices"
mbed="$work/mbedtls-3.6.8"
cp "$mbed/LICENSE" "$notices/mbedtls-LICENSE"
cp "$mbed/3rdparty/everest/README.md" "$notices/everest-NOTICE.md"
cp "$mbed/3rdparty/p256-m/README.md" "$notices/p256-m-NOTICE.md"
cat > "$notices/SOURCE.txt" <<'SOURCES'
WKAppBot includes these unmodified upstream libraries:
libgit2 1.9.7 — libgit2 contributors; GPL-2.0-only with the upstream linking exception.
  Source (pinned 49e408b3208bc3093757a1c2db938d3590f3f412):
  https://codeload.github.com/libgit2/libgit2/tar.gz/49e408b3208bc3093757a1c2db938d3590f3f412
  SHA-256: 173c45822177d73bb1a97555d864ad04a3e0486eb0bc3455443a4669a35d8aa2
  Its COPYING includes bundled zlib, PCRE2, SHA1 collision detection and other upstream terms.
Mbed TLS 3.6.8 — The Mbed TLS Contributors; distributed here under Apache-2.0 (upstream dual license).
  https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-3.6.8/mbedtls-3.6.8.tar.bz2
  SHA-256: bc54b818e87f49c0b3281dd85d24adaede0e63b4e822e3fbd49c005a38b9595b
  Project Everest includes Copyright 2016-2018 INRIA and Microsoft Corporation (Apache-2.0).
  Bundled p256-m by Manuel Pégourié-Gonnard is included under Apache-2.0.
SOURCES
if [[ "${GITHUB_SHA:-}" =~ ^[a-f0-9]{40}$ ]]; then
  printf '\nCorresponding build scripts and integration source:\nhttps://github.com/kiexpert/wkappbot-sdk/tree/%s/android-git-proof\n' "$GITHUB_SHA" >> "$notices/SOURCE.txt"
fi
for abi in arm64-v8a x86_64; do
  common=(-DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_ABI="$abi"
          -DANDROID_PLATFORM=android-26 -DCMAKE_BUILD_TYPE=Release -DCMAKE_POSITION_INDEPENDENT_CODE=ON)
  prefix="$work/mbed-install-$abi"
  cmake -S "$work/mbedtls-3.6.8" -B "$work/mbed-$abi" "${common[@]}" \
    -DENABLE_PROGRAMS=OFF -DENABLE_TESTING=OFF -DUSE_SHARED_MBEDTLS_LIBRARY=OFF \
    -DCMAKE_INSTALL_PREFIX="$prefix"
  cmake --build "$work/mbed-$abi" --target install -j 4
  cmake -S "$root" -B "$work/git-$abi" "${common[@]}" \
    -DWK_GIT_NATIVE_HTTPS=ON -DCMAKE_PREFIX_PATH="$prefix" \
    -DMBEDTLS_INCLUDE_DIR="$prefix/include" -DMBEDTLS_LIBRARY="$prefix/lib/libmbedtls.a" \
    -DMBEDX509_LIBRARY="$prefix/lib/libmbedx509.a" -DMBEDCRYPTO_LIBRARY="$prefix/lib/libmbedcrypto.a"
  if [[ "$abi" == arm64-v8a ]]; then
    cp "$work/git-$abi/_deps/libgit2-src/COPYING" "$notices/libgit2-COPYING"
    cp "$work/git-$abi/_deps/libgit2-src/AUTHORS" "$notices/libgit2-AUTHORS"
  fi
  cmake --build "$work/git-$abi" --target wk_git_android -j 4
  install -D "$work/git-$abi/libwk_git_android.so" "$out/$abi/libwk_git_android.so"
done
