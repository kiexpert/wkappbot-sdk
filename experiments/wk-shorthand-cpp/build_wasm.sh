#!/bin/sh
# Build the WK Shorthand C++20 core as wasm32-wasi (command-line bench + C ABI reactor).
#   ZIG=/path/to/zig ./build_wasm.sh      (tested with zig 0.17.1 clang front-end; any recent zig c++ works)
# The wasm32-wasi libc++ has no <thread>, so bench.cpp is built with -DWK_NO_MULTI (multi is a stub)
# and reads RSS as 0 (no /proc). Flags match build.sh: -O3 -std=c++20 -ffp-contract=off (parity-safe FP).
set -e
cd "$(dirname "$0")"
ZIG="${ZIG:-zig}"
if ! command -v "${ZIG%% *}" >/dev/null 2>&1 && [ ! -x "$ZIG" ]; then
  echo "[build_wasm] no zig compiler '${ZIG}' found - install zig or set ZIG" >&2
  exit 0
fi
mkdir -p build
COMMON="-std=c++20 -ffp-contract=off -fno-exceptions --target=wasm32-wasi -Wl,--strip-all"

# 1) command-style bench wasm (-O3, stripped): 164,647 bytes (160.8 KiB)
$ZIG c++ -O3 $COMMON -DWK_NO_MULTI \
  -o build/wk_shorthand_bench.wasm bench.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp

# 2) size-optimised variant (-Os, stripped): 145,992 bytes
$ZIG c++ -Os $COMMON -DWK_NO_MULTI \
  -o build/wk_shorthand_bench_os.wasm bench.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp

# 3) reactor (library) wasm: C ABI only, no bench main: 103,398 bytes
$ZIG c++ -O3 -std=c++20 -ffp-contract=off -fno-exceptions \
  --target=wasm32-wasi -mexec-model=reactor -Wl,--no-entry -Wl,--strip-all -Wl,--export-memory \
  -Wl,--export=wk_runner_create -Wl,--export=wk_runner_destroy -Wl,--export=wk_runner_feed \
  -Wl,--export=wk_runner_get_stats -Wl,--export=wk_runner_set_callback -Wl,--export=wk_runner_set_lang \
  -Wl,--export=wk_runner_reset -Wl,--export=wk_runner_flush_partial -Wl,--export=wk_config_default \
  -Wl,--export=wk_shorthand_version -Wl,--export=wk_shorthand_abi_version \
  -Wl,--export=wk_runner_set_pipe_fingerprints \
  -Wl,--export=wk_runner_set_resonance_enabled -Wl,--export=wk_runner_get_resonance_stats \
  -Wl,--export=wk_runner_get_resonance_candidate \
  -Wl,--export=wk_runner_set_ortho -Wl,--export=wk_runner_ortho \
  -Wl,--export=wk_runner_set_pipe_ortho -Wl,--export=wk_runner_flush_ortho \
  -Wl,--export=wk_runner_ortho_count -Wl,--export=wk_runner_last_ortho \
  -Wl,--export=wk_pipe_set_ortho -Wl,--export=wk_pipe_ortho_enabled \
  -Wl,--export=wk_pipe_push_event_ortho \
  -o build/wk_shorthand_capi_reactor.wasm wk_shorthand_capi.cpp wk_shorthand_pipe.cpp

ls -l build/*.wasm
