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
  cmake --build "$work/git-$abi" --target wk_git_android -j 4
  install -D "$work/git-$abi/libwk_git_android.so" "$out/$abi/libwk_git_android.so"
done
