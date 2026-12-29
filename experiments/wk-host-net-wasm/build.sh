#!/bin/sh
# Reproducible build: github_info_guest.cpp -> github_info_guest.wasm
#   (wasm32-freestanding, ONE import: wk_host.host_fetch, export memory + wk_* ABI)
#   ZIG=/path/to/zig ./build.sh     (tested with zig 0.17.1 clang front-end)
# The .wasm binary is gitignored (*.wasm); the sha256 pin lives in manifest.json.
set -eu
cd "$(dirname "$0")"
ZIG="${ZIG:-zig}"
if ! command -v "${ZIG%% *}" >/dev/null 2>&1 && [ ! -x "$ZIG" ]; then
  # No-arg script self-test standard: healthy exit 0 when zig is not installed (e.g. CI runners).
  echo "[build] no zig compiler '${ZIG}' found - install zig or set ZIG (skipping build)"
  exit 0
fi
"$ZIG" c++ -std=c++20 -Os -target wasm32-freestanding -nostdlib -fno-exceptions -fno-rtti -s \
  -Wl,--gc-sections -Wl,--no-entry -Wl,--export-memory \
  -Wl,--export=wk_abi_version -Wl,--export=wk_inbuf -Wl,--export=wk_inbuf_cap \
  -Wl,--export=wk_outbuf -Wl,--export=wk_outbuf_cap \
  -Wl,--export=wk_repo_info -Wl,--export=wk_fetch_raw \
  -o github_info_guest.wasm github_info_guest.cpp
sha256sum github_info_guest.wasm
ls -l github_info_guest.wasm
