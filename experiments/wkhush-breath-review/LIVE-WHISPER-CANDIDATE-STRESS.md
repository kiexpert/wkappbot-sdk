# Live WkHush v0.3.2: real whisper / breath hard stress

Actual production candidate C ABI from PR #1614 commit a4d86725b11404b08208cc21fb6abb8e4efe27c8; the earlier runtime source 6e20e09 is unchanged by the two test-only clean-checkout fixes. Compile a host scanner with wk_shorthand_capi.cpp and wk_shorthand_pipe.cpp. For each input, feed identical 10ms PCM hops into enabled and disabled candidate bank runners, comparing every existing event's meaningful fields, not padding. Default theta/lattice5/echo/tempo settings identical, cap 1024. Record causal decision t0 and evidence mask of each newly created candidate. Scanner is research-only, not part of PR #1614.

Sources: Expresso read/dev parquet exact SHA256 5887c0ec016800797faffc45776e73fe14f7bd0a6ab75973e859e1d2bf5e9087, CC BY-NC 4.0 (76 whisper-style clips, 61 same-text ordinary speech; previously used utterances and four speaker groups, not blind test). Nine HFA nonlexical breath recordings with exact public source and decoded PCM hashes in respiration-inputs.json; existing research licenses apply. No raw audio or transcripts included. Each clip truncated to <=3 seconds, digital entry at 250ms; 11 conditions: clean, -12dB, 1.5x,3x pitch-preserving, breath at 10/0dB, echo, worst 3x+breath0+echo, and three standardized whole-fixture RMS level cases -50/-65/-65+echo dBFS. Reference is digital clip insertion, not a human phoneme boundary. Background-alone control measured for noise cases; unique means not within ±30ms of a background candidate.

## Results

1,507 source fixtures, 3,816.174s (63.60min) with 16,106 legacy event rows exactly unchanged when candidates enabled vs disabled. Additional background-alone and nine breath-only checks also compare old events. Highest concurrent candidate tracks 68; cap evictions0; p95 processing RTF 0.001657 enabled and 0.001440 disabled (~15% relative overhead, sequential host microbenchmark, excludes decoding/OS FGS/display). The engine remains bounded in these tests; this is not 1024 simultaneous occupancy nor a Fold5 benchmark.

Whisper digital entry within 120ms (76 denominator, hit / unique):

| condition | all candidates | strict shape | existing confirmed |
|---|---:|---:|---:|
| clean | 76/76 | 23/23 | 3 |
| -50dBFS | 76/76 | 21/21 | 0 |
| -65dBFS | 59/59 | 12/12 | 0 |
| -65dBFS + echo | 63/63 | 11/11 | 0 |
| breath +10dB | 68/37 | 36/28 | 7 |
| breath 0dB | 64/23 | 26/18 | 7 |
| 3x+breath0+echo | 73/45 | 51/43 | 8 |

All candidates clean p95 decision20ms, -65dBFS p95 80ms, worst 84ms; confirmed results delayed or absent, so early candidate path is useful but not recognition accuracy. Nine pure breath controls (47.59s) generated 634 provisional candidates, including strict22 and old theta254; old confirmed26 unchanged. Strong breath controls prove candidates must remain provisional. No phoneme/CER/WER claim; no acoustic learning or DB mutation. Reproduction uses prior whisper_phase_stress.py source loaders and verified PCM, the scanner and live_stress.py:

    g++ -O3 -std=c++20 -pthread -ffp-contract=off -I/pinned/wkhush -o /tmp/scanner live_candidate_stress.cpp /pinned/wkhush/wk_shorthand_capi.cpp /pinned/wkhush/wk_shorthand_pipe.cpp
    OPENBLAS_NUM_THREADS=1 PYTHONPATH=experiments/wkhush-breath-review python live_stress.py --scanner /tmp/scanner --data /private/dev.parquet --breath /private/pcm --manifest experiments/wkhush-breath-review/respiration-inputs.json --out /tmp/results.json

Aggregate live-stress-summary.json; numeric evidence SHA256 66b22642a345a144d53059f9f6cef4ed67cdce5b84c6be1277e4ce6481a6465d.
