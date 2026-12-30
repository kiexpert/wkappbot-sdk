# WK-Shorthand C++20 Core — frozen header only (moved to the private core)

**Frozen reference snapshot — active development moved to private WKAppBot core; updates are not real-time.**

On 2026-12-31 the wkhush / WK-Hush 1024 implementation sources that used to live in this
folder (C++20 core headers, C ABI/JNI bridge, NDJSON pipe, CLI, bench, WASM build,
bridges, contract tests, measurement results and release scripts) were removed from this
public repository. They are now maintained only in the private `kiexpert/WKAppBot`
repository under `wkhush/shorthand-cpp/`, which is the single source of truth.

What remains here is the frozen, stable reference snapshot:

| Path | What it is |
|---|---|
| `wk_token_spec.hpp` | Single-header token specification (Rank15 16-bit word with bit 15 `non_t0_resonance`, `B2_drop7_rank` 32,768-entry LUT, ortho 5-bit syllable token, three-tier join weights and hit helpers). C++20, header-only, `constexpr`, zero heap allocation. |
| `tests/test_wk_token_spec.cpp` | Contract test for the header (90 checks). Standalone: includes only `wk_token_spec.hpp`, no other file in this repository is needed. |

Both files are the content of PR #1688 (commit `6da69f81`, 2026-12-30) with only a
freeze notice prepended as a comment; the code itself is unchanged.

## Build and run the contract test

```sh
cd experiments/wk-shorthand-cpp
c++ -std=c++20 -O2 -pthread -I. tests/test_wk_token_spec.cpp -o wk_token_spec_test
./wk_token_spec_test
# wk_token_spec_test: checks=90 failed=0 -> PASS
```

`c++` can be g++, clang++ or `zig c++` (any C++20 compiler). The same command is what
the public CI workflow `.github/workflows/wkhush-release.yml` runs; it is the only
wkhush job that remains public.

## License and history

The code that was previously published in this folder stays available in this
repository's git history under the MIT license; that history cannot be recalled or
rewritten. No new implementation, tuning, data or release will be published here — see
the private core for anything beyond this frozen snapshot.
