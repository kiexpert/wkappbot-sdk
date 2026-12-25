# Explicit language modes: exact AppBot host JNI, research only
Parent baseline research f0e2e3f36256c494de3501b95c90fe4b7f74af69 (report SHA0db85a0e423d2372f4734b64d09aaa56a298f85fc0cc4981f285b49c2e1a8764). Official AppBot main faeed6a467eb1053ba832203d338df4c3afd59a4 remains clean and unchanged. This is a separate host-only experiment, no Android device, permissions, live queue, speaker routing, or default changes.

`build_candidate.sh` checks the original host JNI binary SHA ff356d8417780d160dc33b97322ee2cdc4695c065ba19e972ae5423acb7979a5. It compiles two separate, isolated host JNI libraries changing only the literal `p.language="ko"` to `en` or `auto`. No production code edited. Same official bridge, same pinned whisper.cpp v1.9.6 upstream static libraries, compiler flags, baseline CPU architecture, same existing JNI API, exact official Q5_1 and Silero models, Kotlin host classes. Upstream `whisper_full_with_state` supports literal auto via per-utterance language detection, then normal transcription (`detect_language` remains false); extra encoder work may cost latency. The English explicit mode is an oracle-style control on known English, not deployable inference of unknown language. Neither uses text replacement.

Candidate SHA256:
- EN bridge cbf59b8a0f6edea8f92836df0b465384ab4093f75e115b60fc6461c36f4d7e6a; binary e765d83b4aebaa9988e88625d4df137b5922db7eb60e7e756680cd747a56e789.
- AUTO bridge 7e841a7ddcabe7816996771e38168a81a0cd3ec054f47c2448e1a7dc237642b4; binary ad513f4066f5455807fdf1f8e959edde03c73c9b8a28cbe76f0ff0ba8cc063b2.

`run_language_review.py` uses the existing parent host benchmark, classes, models and verified public speech source files; identical retimed input SHA is asserted for each of 18 matched candidate runs comparing prior fixed-ko baseline. Korean controls the same two FLEURS clips (CC BY4, ordinals2/3, 1×/1.5×/2×). English same FOSDEM licensed speech subset 17.720–27.400, three speeds. Additional temporal holdout 27.400–40.920 (four complete official cues), same original talk and speaker, not independent source or human ground truth; all three modes 1× including freshly executed fixed-ko. Artist/music content not requested or used. No YouTube media retrieved. Source provenance, data and dependency pinning, metrics and limits are in parent's README and verified by runner. No true English WER: normalized English caption-word disagreement, excluding non-English outputs; Korean CER normalized letters/digits. `hyp` is metric token count, not raw character count; empty spans are lexical calls without a nonblank result. All endpoint results concatenated in order; no cherry picking. Model setup per fresh JVM separate from host detector/decoder compute and max single JNI decode; RTF excludes setup/playback and uses actual input seconds. No claim of physical device speed, competitor speed or universal language selection.

Run `bash build_candidate.sh` then `python run_language_review.py` from this folder in the existing parent proof project. Bounded 150s per host process; fail/timeout preserved as such, no silently omitted rows. Final aggregate-only report contains no transcripts, audio, model, binaries, source speaker identity beyond public attribution. Original fixed-ko baseline timing from previous run, candidate timing can vary by host state; compare with caution.

## Complete measurements (30 rows, 36 lexical endpoints, 0 empty spans)

English fixed conference subset: identical PCM SHA and VAD spans within each rate. Caption disagreement is not independently verified word error rate.

| Rate | Mode | Edits / 28 caption words | Metric hypothesis words | Host seconds / RTF | Longest JNI call seconds |
|---|---|---:|---:|---:|---:|
| 1× | KO | 16 | 13 | 50.529 / 5.220 | 37.711 |
| 1× | EN | 7 | 25 | 3.450 / .356 | 1.888 |
| 1× | AUTO | 7 | 25 | 13.410 / 1.385 | 7.099 |
| 1.5× | KO | 28 | 1 | 20.942 / 3.241 | 15.940 |
| 1.5× | EN | 7 | 26 | 3.562 / .551 | 1.821 |
| 1.5× | AUTO | 7 | 26 | 12.231 / 1.893 | 6.365 |
| 2× | KO | 28 | 0 | 15.632 / 3.217 | 15.569 |
| 2× | EN | 10 | 25 | 14.124 / 2.906 | 14.078 |
| 2× | AUTO | 10 | 25 | 18.119 / 3.728 | 18.014 |

English holdout, same-talk nonoverlap, 13.52s/43 caption words, one identical 13.8s retained endpoint (padding included): KO 41 edits, 4 normalized English words, 11.646s / RTF .861; EN 3 edits, 44 words, 3.925s / .290; AUTO 3 edits, 44 words, 13.056s / .966. Caption-word disagreement falls from 95.35% to 6.98% in both candidate modes; actual word accuracy is unverified.

Korean controls, two clips / 78 reference characters per speed. CER may exceed 100% when insertions exceed reference count.

| Rate | KO errors / host seconds / RTF | EN errors / host seconds / RTF | AUTO errors / host seconds / RTF |
|---|---|---|---|
| 1× | 5 / 8.197 / .473 | 192 / 9.769 / .563 | 5 / 16.289 / .939 |
| 1.5× | 9 / 4.948 / .427 | 215 / 6.462 / .558 | 9 / 15.871 / 1.370 |
| 2× | 14 / 3.461 / .399 | 195 / 5.501 / .634 | 14 / 13.904 / 1.602 |

Korean normalized output length KO/AUTO 76 characters at each rate; EN 195/218/198 respectively. All matched VAD endpoint spans and counts unchanged. Setup per fresh JVM .537–2.147s separately. Exact per-row results in language-metrics.json, SHA256 2a4c45f7bbece0efc68848343cd3e33193a27db88a7e0e8aebebf67d71d4a32a.

**Conclusion:** English explicit mode markedly improves English caption agreement and one matched 1× clip's measured host speed (14.6×), but explicit English destroys Korean accuracy. AUTO matches each control's best aggregate accuracy here but costs Korean ~2–4× host compute and still lags for faster English. Equal error/count does not prove equal transcripts. No automatic language promotion. Next research should evaluate low-cost calibrated language evidence / explicit review routing against genuinely independent bilingual and noise controls and bounded live queue policy; these tests do not establish a reliable detector or an operational threshold.
