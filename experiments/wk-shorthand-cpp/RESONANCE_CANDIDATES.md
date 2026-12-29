# Live provisional resonance candidates (v0.3.2)

WkHush's C ABI runner enables the new candidate bank by default. The actual executable (native and WASI build path) observes every eligible rolling FFT frame and the existing theta rhythm boundary; it deduplicates simultaneous evidence by OR-ing flags at the same hop and retains a provisional track. No LLM, dictionary, renderer, or confirmed syllable changes. No existing C ABI struct size, ABI number, or NDJSON event schema changed.

- 24 relative-energy bands from the existing FFT; Hellinger novelty, loose and strict candidate thresholds.
- Band parity: Hellinger `shape`/`strict` use the same 24 log-spaced 200–7800 Hz bands as #1613; only `rise`/`flux` differ in band definition from #1613 (`rise` used 17 linear 200 Hz bands 300–3700 Hz and `flux` used 80–7000 Hz amplitude flux there).
- Reuse the established FFT above its floor; below it, run the same FFT in the independent branch down to -75 dBFS mean-square floor. Original `has_be` remains unchanged.
- Two-second lifetime and 1024-slot cap, no heap allocation in the candidate hot path. Each candidate can record subsequent compatible acoustic evidence. This is not an echo-removal claim; echo-specific lifetime evidence is future work.
- `wk_runner_get_resonance_stats` and `wk_runner_get_resonance_candidate` query live provisional state on the same caller thread. Evidence bit mask 1 rise, 2 flux, 4 shape, 8 strict shape, 16 existing rhythm. `wk_runner_set_resonance_enabled(h,0)` disables/reset this isolated path. CLI stderr prints `wkhush-resonance:` counts; normal stdout is unchanged.

The research experiment that simply admitted every candidate into the original vote path generated extra nonlexical accepts and perturbed natural whisper results. Therefore the new tracks do **not** vote in the old lattice yet. No candidate is a recognized syllable and no database record is promoted. This is the user's approved live candidate collection upgrade, not validated word accuracy.

## Host checks

Run `bash build.sh`, which includes `wk_resonance_candidate_test`. Test covers fixed-energy transition, weak-level transition, carry/chunk parity, expiry/reset, disabled state and exact original event fields. Differential test against a pinned old CLI:

    python tests/test_resonance_cli_parity.py --before /path/to/old/wkhush --after ./wkhush --out /tmp/parity.json

72 synthetic source/config comparisons, 963 exact original NDJSON rows, 2,215 provisional candidates, peak 51 and zero cap evictions on the pre-version-bump final algorithm. Host p95 whole-process ~9.3→10.7ms (short generated clips; process launch included). Not actual Fold latency or natural syllable accuracy. Previous research PR #1613 contains real whisper splice/controlled stress evidence. Build and distribution proceed via wkhush-release workflow; Android APK is a separate product path.

Portable self-test follow-up: no NumPy dependency and no required arguments for the auto-discovered Windows script self-test. `python -S tests/test_resonance_cli_parity.py` passes 25 legacy rows / 53 candidates; optional stdlib-only differential uses independently generated fixed-seed fixtures and passes 72 comparisons / 979 exact rows, 2225 candidates, peak53, cap0. The earlier NumPy-fixture metric remains a separate historical test.

Clean-checkout self-test compiles the native CLI in a temporary directory if the binary is absent; no dependency on the preceding build job. Verified with the executable removed and Python site-packages disabled.
