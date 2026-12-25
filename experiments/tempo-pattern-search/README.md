# Research-only tempo-stable pronunciation candidate search
An isolated portable C++17 search core for Korean Hangul candidate ranking. It accepts normalized acoustic reference vectors and MAD-derived weights from the tempo TTS experiment, not raw audio. It ranks all 96-value landmarks, keeps a 32-row shortlist plus boundary ties, re-ranks 288-value time-normalized MFCC vectors and landmarks, and returns top candidates including boundary ties. No automatic text commitment. No production linkage or device capture.

Reference installation validates unique modern Hangul codepoints, finite features, nonnegative normalized weights, and inventory bounds. Query validation rejects nonfinite inputs. Scratch arrays are reusable and worker-local; not a thread-safe shared mutable instance.

## Evidence (local Linux host)
* Prior 399 actual synthetic common-tempo references, new 1.25x same-source query: 354/399 guaranteed Top1, 396/399 Top5, shortlist/full 399/399 first-candidate agreement and 1.0 Top5 overlap. Python search-only median 0.097635ms vs 0.552502ms full, feature extraction median 3.191305ms separately.
* The validated native header compiled with C++17 -O3 against the actual 399 normalized 1.5x synthetic query fixtures: Python/native Top1 parity 399/399 for full and shortlist. Median search 22.627 microseconds, p95 67.772 microseconds, full median 82.796 microseconds. Host timing only; not Fold5 end-to-end latency.
* Deterministic non-audio CI tests exercise 399 ranking queries, tie retention and invalid inputs. Public repository contains no private or recorded audio. Local actual-evidence artifact is separate from the CI fixtures.
* Independent CC0 human holdout, 4 known labels and 1 OOV: 0/4 Top1 or Top5 in both short/full candidate search. No generalization claim. All reference rows are synthetic-only.

## Knowledge and next validation
The full initial TTS runner produced 33,516 records (11,172 codepoints x 3 modes), exact set verified. Unique token counts normal695, synthetic whisper variant357, fast243; many collisions, all synthetic-only. eSpeak whisper voice is a variant, not verified real whispered speech.

Common six-speed pilot (0.75,1,1.5,2,3,4) valid 397/399 all tempos, 2 with unavailable extreme-speed features; total2392/2394 valid. Same-source unseen 2.5x Top1 compares baseline 342, +3x 350, +4x 352, all six372/399; 3.5x 219/236/246/282. 1.25x six modest regression362→360, so speed-aware weighting merits evaluation rather than automatic promotion. 3x/4x FFmpeg chains preserve pitch approximately; not natural rapid articulation.

Primary literature: Davis & Mermelstein (1980) https://doi.org/10.1109/TASSP.1980.1163420; Ko et al. (2015) https://www.isca-archive.org/interspeech_2015/ko15_interspeech.html; FLEURS https://huggingface.co/datasets/google/fleurs (CC BY 4.0 spelling prior); FFmpeg atempo https://ffmpeg.org/ffmpeg-filters.html#atempo; actual whisper-recognition research https://arxiv.org/abs/2005.01972 and https://arxiv.org/abs/2311.05179. The latter motivate frequency-weighted input and domain adaptation but are not this system's results.

Before product integration, evaluate diverse licensed/consented normal and actual whisper speech, separate speakers for training and test, explicit OOV/false acceptance, and Fold5 full pipeline latency. No automatic text acceptance or recognition accuracy inferred from synthetic speed stability.

## CI ownership
Registered research directories under experiments/ use their dedicated Ubuntu workflow for real fixture/dependency-aware tests on PRs and main pushes. Both generic Windows Script Self-Test workflows retain Python/PowerShell/shell syntax checks for those registered paths without executing argument-dependent research CLIs or loading research libraries. Unknown directories and production scripts retain the prior generic execution behavior. The shared PowerShell router has a self-test and exact path-boundary cases; this is CI routing only, not application activation. Actual optional licensed audio/model tests still require explicit local assets.

CI inventory: `test_inventory.py` checks every test-named Python/C++/shell/PowerShell file beneath registered experiment roots has an explicit dedicated CI command or a documented actual-asset command. The `anonymous-unit` Linux job executes clustering/permutation and overlap duration/padding fixture tests with pinned dependencies but no licensed speech or model assets. Asset-dependent continuity, v3 integration and packet-edge cases are listed individually; archived aggregates do not replace their actual local execution.
