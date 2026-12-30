# Two original WK-Hush 1024 songs: tracker and identity review

Scope: the two original recordings identified by the repository owner in PR #1694 and the release `theme-song-wkhush-1024-v1`. Exact asset SHA-256 values and current native source pins are in the receipts. No MP3, stems, lyrics, notes, event stream, reconstructive data, or DB entries are included.

## Results

- Native WkHush 0.3.2 ABI4 (main 5d460065): 56 complete runs across two songs and 28 repeat runs for the second. All 16 chunk-configuration groups produced byte-identical JSONL and all accepted events had exactly one onset FFT. The byte-pinned second replay aggregate is included for independent stable-field comparison. These are output integrity checks, not syllable accuracy.
- Same configuration, 1x default: 2,540 / 2,380 provisional resonance candidates and 142 / 124 accepted acoustic events; tempo-adapt: 2,771 / 2,698 and 178 / 157. Peak 55 / 53 default and 59 / 58 adapted. No capacity eviction. Peak across the tested conditions reached 76, not 1,024 concurrent tracks.
- Existing #1503 percussion helper produces 220 / 320 unverified hypotheses at 1x, not confirmed instruments. Full WSSC1 needs unpublished dependencies and this release contains no independent stems/score/timing. No lexical CER/WER or instrument precision/recall is measurable.
- Fixed held-out closed-set song identity: 98/176 (55.68%) -> 142/176 (80.68%) versus the balanced two-label 50% chance level, 22 disjoint original held windows and eight dependent perturbations. At 3x 14/22 -> 17/22; clean 12/22 -> 19/22. No test set tuning. This is a two-recording classification experiment, not unfamiliar-song, instrument, or lyric accuracy.
- Known-rate drum-grid parameter probe did not validate (baseline: rhythm/result.json and result-second.json; scaled: tempo-probe.json and tempo-probe-second.json). First song 1.5x self-F1 53.15% -> 49.17%, 3x 12.03% -> 28.24%; second 37.27% -> 25.95%, 0% -> 36.71%. In both 3x probes active grid confidence fell to zero: fallback hypotheses only, not a positive identification. No default changes.
- A deterministic zero-active-grid fixture demonstrates the existing helper can still emit 23 hypotheses. Retain candidates with an explicit fallback tag, do not mint verified hits.

All files are review-only. No production changes, trained database or verified hit counts. Independent reference timing/lyric/track information was requested in #1694 comment 8223036899; await reference before claiming 100% instrument/lyric recognition.

## Reproduction

Native: see native/README.md and input-lock.json. Build the native CLI at pinned commit with the named flags, then provide the authorized local audio; output to a new filename. Identity: see identity/README.md. Rhythm probe uses exact codec source blob and local audio; example `python rhythm/tempo_probe.py --run --asset first --song <authorized-local-file> --codec <repo>/experiments/song-score-codec/codec_lib.py --output <new-json>`. Zero-active fixture: `python rhythm/test_grid_contract.py --test <repo>/experiments/song-score-codec/codec_lib.py`.

Optional full C ABI reader reproduction of rhythm/audit.py uses the already reviewed native_candidate_reader.cpp from #1682 (SHA-256 aa00b2ede16fae8dba404ddbcea999a1ba2975b70d59116310a3c7ba66034a41), built against native sources pinned in native/input-lock.json. It uses Android-like opt-in tempo adaptation, not the default CLI configuration; only its aggregate counts are retained. The native default and tempo-adapt arms are separately measured in native/aggregate*.json.

The four original rhythm receipts are immutable; review-status.json annotates their grid confidence and distinct CLI/reader config after the reporting check was added. No automatic acquisition: all explicit runs require local authorized originals. Both temporary inputs were deleted after their measurements.
