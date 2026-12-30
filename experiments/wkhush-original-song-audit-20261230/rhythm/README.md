# Two original-song instrument tracker aggregate review

**No accuracy claim or product change.** Both source assets are the user's
original WK-Hush theme songs on the authorized
[SDK release](https://github.com/kiexpert/wkappbot-sdk/releases/tag/theme-song-wkhush-1024-v1),
not third-party music. Exact asset SHA256 and size are pinned by label in
audit.py. No raw audio, lyrics, note or event/timestamp sequence is distributed.
The release has only MP3s/covers, no independent stems or score; actual
instrument, pitch, syllable and lexical recognition accuracy is unknown.
PR #1694 requested independent references; existing synthetic-song
214/214 MIDI-note result does not apply. No full WSSC1 benchmark was run:
the legacy codec module imports unpublished remix_lib. We execute only the
exact independent source AST definitions for beat/drum analysis, from codec
blob 7567f4d20d4daf10d79326ca9f51d1d69912e958 (no synthesis or decoding of score).

## File map

Baseline: result.json (first) and result-second.json (second). Scaled known-rate parameter probe: tempo-probe.json and tempo-probe-second.json. review-status.json annotates the unchanged historical receipts.

## Executed aggregate baseline
Rates use unchanged, pitch-preserving FFmpeg atempo=1.5 or chained
atempo=1.5,atempo=2 for 3x. Same time-normalized candidate matching tolerance
80 ms, one-to-one by predicted percussion class, not independent correctness.
The 1x mix is a diagnostic self-reference, not gold labels.

| Song | Rate | Original-grid active % | Drum hypotheses | CLI syllable events | Android-config provisional records |
|---|---:|---:|---:|---:|---:|
| First |1|68.06|220|142|2771|
| First |1.5|30.88|431|119|2130|
| First |3|3.75|96|86|1172|
| Second |1|68.76|320|124|2698|
| Second |1.5|38.40|179|120|2073|
| Second |3|4.37|66|82|1136|

CLI configuration is default lattice5_echo_on, tempo-adapt **off**, phase0
and fingerprints on. Separate C API reader uses actual Android JNI config
n_words5, max tracks/echo tracks1024, echo_shadow1, tempo_adapt **on**,
collect_events0, 320-sample feeds. Counts cannot be compared as equivalent
configuration or counted as separate speakers/instruments. Exact CLI EOF
ledger and reader count validated every run; CLI terminal row in all six.

## Controlled known-rate parameter probe (no rate inference)
Exact existing beat_fingerprint knobs only: scale lag bounds 30..100,
window400, step5 and grid tolerance2 by known playback factor, leave
threshold9 unchanged, preserve 1x parameters. No reverse resampling.

| Song | Rate | Baseline self-F1 | Scaled self-F1 | Baseline active % | Scaled active % |
|---|---:|---:|---:|---:|---:|
| First |1.5|53.15%|49.17%|30.88|8.01|
| First |3|12.03%|28.24%|3.75|0|
| Second |1.5|37.27%|25.95%|38.40|10.90|
| Second |3|0.00%|36.71%|4.37|0|

**Do not promote.** Both songs' 1x outputs are unchanged. Scaled search
raises 3x self-agreement but zero active confidence, and degrades 1.5x.
fit_grid can return a period from unqualified rolling hypotheses. At scaled
3x, 389/301 drum candidates respectively are fallback hypotheses only.
Keep data, tag unknown; do not accept or discard based on this metric.
A deterministic numeric no-music fixture confirms zero active still produces
23 candidates, normal/-O PASS. review-status.json attaches these reporting
tags and configuration semantics to exact historical hashes, without
rewriting executed result files.

## Reproduce (explicit local authorized inputs only)
Dependencies Python/NumPy and FFmpeg; actual source-based native CLI and
C API reader binaries verified by SHA256 in audit.py. Native SDK source
main 5d46006561c6bdac54d6a8fd72ecf7647f14a05f key blobs were identical
to the earlier source-built CLI: lattice_runner.hpp9493bf1a,
wk_shorthand_capi.cpp b70e2a5b, wk_shorthand_pipe.cpp133fe1ea,
tools/wkhush_cli.cpp c5924d44, resonance_candidates.hpp8e9ebf4f.
Exact SDK reader source is
experiments/human-resonance-evidence-20261230/adapter/native_candidate_reader.cpp
(#1682), source SHA256 aa00b2ede16fae8dba404ddbcea999a1ba2975b70d59116310a3c7ba66034a41.
Reader compile command used locally (no shipped executable):

```sh
g++ -std=c++20 -O2 -Wall -Wextra -Werror -pthread -I SDK_CPP \
  native_candidate_reader.cpp SDK_CPP/wk_shorthand_capi.cpp \
  SDK_CPP/wk_shorthand_pipe.cpp -o READER
python -S audit.py # help only
python audit.py --run --asset first --song LOCAL_AUTHORIZED_MP3 \
  --codec SDK_CODEC_LIB_PY --cli CLI --reader READER --output NEW_RESULT
python tempo_probe.py --run --asset first --song LOCAL_AUTHORIZED_MP3 \
  --codec SDK_CODEC_LIB_PY --output NEW_PROBE
python test_grid_contract.py --test SDK_CODEC_LIB_PY
```

Use --asset second for the second pinned original. Executed numbers are
host diagnostics only. Final reporting-only tags and generalized two-asset
input handling are separate from historical original execution hashes.
Both temporary original MP3s were removed after all established readers completed.
Only aggregate JSON/source documentation/scripts need retention.
