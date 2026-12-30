# wkhush physical whisper synthesizer — moved to the private core (pointer only)

**Frozen reference snapshot — active development moved to private WKAppBot core; updates are not real-time.**

On 2026-12-31 the Python implementation that used to live in this folder
(`hangul_weighted.py`, `phys_whisper_synth.py`) and its tests
(`test_hangul_weighted.py`, `test_phys_whisper_synth.py`) were removed from this public
repository. They are now maintained only in the private `kiexpert/WKAppBot` repository
under `wkhush/phys-whisper-synth/`, which is the single source of truth.

What stays here:

- `SPEC.md` — the design/concept specification of the deterministic physical
  source-filter whisper synthesis model (no implementation code).

The stable token contract of the wkhush family is published as a frozen header snapshot
at [`../wk-shorthand-cpp/wk_token_spec.hpp`](../wk-shorthand-cpp/wk_token_spec.hpp)
with its contract test (`../wk-shorthand-cpp/tests/test_wk_token_spec.cpp`).

## License and history

The MIT-licensed commits that were previously published here remain in this
repository's git history and cannot be recalled or rewritten. No new implementation or
tuning will be published here; see the private core for anything beyond this pointer.
