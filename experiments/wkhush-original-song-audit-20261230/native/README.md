# Two original WK-Hush songs: tracker-only review

Owner-authorized exact two original release assets, #1694 (both SHA256 in input-lock.json).
48kHz stereo MP3: first synth-rock 120.288s; second trot 120.144s. No public music search, other recording, melody/timing-sequence
output, lyrics, audio, stem or DB insert. The local input was used only
for the explicitly requested internal measurement. **No lexical or instrument
accuracy is established.**

Current main `5d46006561c6bdac54d6a8fd72ecf7647f14a05f`; the actual #1614
native WkHush 0.3.2 ABI4 pipe schema1 tracker works on the scalar acoustic
event path, provisional resonance hypotheses. #1503 remains independent
song/score research, not connected product code. The earlier published
88.889s synthetic score is a different composition, not this 120.144s release.
The four release assets consist of two mixed MP3s and two cover images;
no independent stems/score/word timeline. Therefore lyrics CER/WER,
instrument precision/recall and source identity accuracy are unmeasurable here.

## Native execution proof

28 complete host runs per song, 56 total distinct conditions/runs,
plus 28 repeat runs for the second song after generalizing the tool. All
stable result fields identical to original second run, excluding explicit
host timing fields (replay-proof.json). Contiguous row IDs, exactly one terminal status,
feed duration matches all decoded PCM, exactly one onset FFT per accepted
event and no output loss. 8/8 independent chunk-configuration groups per song
byte-identical NDJSON (mono 160/511/1600/16000 samples; L/R 511/1600).
No NDJSON output persisted, only aggregate counts/digests.
Native output marks accepted syllable-like acoustic events: not actual
syllable recognition, instrument classification or voice ID.

| Second song, mono condition | duration s | accepted events default→tempo-adapt | resonance hypotheses default→adapt | active peak default→adapt |
|---|---:|---:|---:|---:|
| 1× | 120.144 | 124→157 | 2380→2698 | 53→58 |
| 1.5× | 80.095 | 120→122 | 1832→2073 | 59→66 |
| 3× chained | 40.052 | 82→97 | 1028→1136 | 65→73 |

First song (same exact generalized tool):

| Mono condition | accepted default→adapt | hypotheses default→adapt | active peak default→adapt |
|---|---:|---:|---:|
| 1× | 142→178 | 2540→2771 | 55→59 |
| 1.5× | 119→156 | 1894→2130 | 61→69 |
| 3× chained | 86→82 | 1043→1172 | 67→76 |

First song left/right 123/133 accepted. 3× tempo adapt reduces first song
accepted event count; no independent accuracy inference.

Caps evicted 0 in both original sets. One-second bins with accepted event:
80/121→94/121 at 1×  (not speech coverage). Native echo suppressions0:
not an echo detection proof without reference. Left-only/right-only 1×
118/128 accepted, different anonymous mixtures, **not separated instrument
tracks**. Host native RTF .00110–.00203, not phone latency.

## Published percussion helper

Full #1503 codec cannot be imported from published tree because
`real-human-stream-remix/remix_lib.py` is local/unpublished as documented.
This review executes the exact unchanged AST function definitions
`band_flux`, `beat_fingerprint`, `spectral_band_ratio`, `fit_grid`,
`detect_drum_hits` with their exact constants from pinned
`experiments/song-score-codec/codec_lib.py` and standard NumPy/math imports.
It is specifically a beat-grid/percussion helper, not the full WSSC1 codec.
The second mixed 1× signal produced 12,012 frame positions, periodic mode active
8,260 (68.765%), estimated global BPM 110.09, kick-like146/snare-like31/
hi-hat-like143 (320 unverified candidates); no hit times or scores exported.
The first song 12,026 frame positions, active8185 (68.061%), estimated
114.8325 BPM, kick-like101/snare-like27/hi-hat-like92 (220 candidates).
Global single-grid assumption can fail on tempo changes. Real instrument
precision/recall requires a reference event timeline or stems.

## Reproduction

Read the exact source blobs in input-lock.json from an authorized checkout.
The existing native CLI source was independently compiled in scratch:
```sh
g++ -std=c++20 -O3 -ffp-contract=off -pthread -I /path/to/wk-shorthand-cpp \
 /path/to/wk-shorthand-cpp/tools/wkhush_cli.cpp \
 /path/to/wk-shorthand-cpp/wk_shorthand_capi.cpp \
 /path/to/wk-shorthand-cpp/wk_shorthand_pipe.cpp -o wkhush
python -S measure.py   # usage only, no reads or network
python measure.py --run --audio /authorized/source.mp3 --cli ./wkhush \
 --codec /path/to/experiments/song-score-codec/codec_lib.py --out aggregate-new.json
```
Whitelists only the two original release asset SHA256 values.
Checks exact source/codec/native binary hashes; compiler/platform-specific
binary SHA must be explicitly re-reviewed if different. ffmpeg/ffprobe,
NumPy needed. Runtime timing fields are host-specific. Do not commit input
MP3, binary, duplicate codec source, or event rows. Result remains research-only,
no autoaccept or learned hits. To reach 100% goal, obtain independent score,
lyrics boundary and instrument stem/identity receipts before testing.

The original measurements precede a write-safety guard added to measure.py; the guard refuses existing output paths. The exact repeated second aggregate is now included as aggregate-second-replay.json (digest in replay-proof.json), without audio or event data.
