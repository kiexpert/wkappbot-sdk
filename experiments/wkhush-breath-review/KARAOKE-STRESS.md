# Karaoke stress: independent vocal/instrument controls (2026-12-29)

Research only; no media, lyrics, dictionary changes, speaker identity, app install or runtime changes.
Use pinned host C++ WkHush source 4d10fadc36c4aaed044d443f49afd257c7b929c2;
binary SHA-256 a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b.
The linked Commons records document the original recordings and public-domain status.
Three archived recordings were derived from YouTube by Commons uploaders: 1918 solo, 1922 quartet, 1914 piano-only.
Two separate US-government public-domain performances of traditional Arirang are vocal/chorus and tenor/string accompaniment.
No live YouTube or Fold recording claim. Five files, 683.159 s of original audio. See karaoke-inputs.json.

## Results

102 condition runs across four vocal recordings and one instrumental recording, 1/1.5/3x pitch-preserving tempo, default/tempo-adaptive arms, plus independent piano overlay at +10/0/-5 dB global RMS SNR.
Total transformed audio 8589.457 s (143.16 min); host CLI processing 9.602 s in pass 1 (excludes decoding, augmentation and phone/runtime overhead). 102/102 contiguous seq, monotonic time, exactly one ended event. Two executions matched all result fields except wall-time.
No lexical fields or decoded words emitted in any run. The tested CLI produces acoustic/token tracking fields only; lyric CER/WER is NOT_MEASURED, not 0% or 100%. No isolated vocal waveform output, hence source-separation SDR/SI-SDR is NOT_MEASURED.

Timing repeatability is one-to-one matching within 75ms after scaling timestamps back to the corresponding configuration's own 1x recording. Not actual syllable boundaries or lyric accuracy. Different configurations have different clean references; cross-arm comparison is descriptive only.

| Vocal conditions pooled | default events / own-reference F1 | tempo-adapt events / own-reference F1 |
|---|---:|---:|
| 1x | 291 / 100% | 333 / 100% |
| 1.5x | 225 / 42.64% | 258 / 42.64% |
| 3x | 152 / 7.67% | 196 / 14.74% |
| 1x, piano 0 dB | 466 / 22.46% | 446 / 26.44% |
| 1.5x, piano 0 dB | 398 / 17.13% | 423 / 19.58% |
| 3x, piano 0 dB | 142 / 7.39% | 263 / 10.74% |
| 3x, piano -5 dB | 193 / 9.09% | 395 / 10.99% |

Instrument-only control (195.117 s): default 389, tempo-adapt 374 active syllable-candidate events at 1x. A candidate is not a recognized word. Do not write these as lyric/correct-label DB records.
Previously proposed strict review supplement fails this new domain: at 3x piano-only, 250→258 candidates; vocal 3x+0dB overlay 263→283 candidates, common reference matches 32→33, F1 10.74→10.71%. Not adopted. See karaoke-fusion-results.json.
Next: independent genuinely aligned lyrics with acoustic-to-lexical interface, instrument-only negative controls and separate vocal source recovery when stems are available; never infer true labels from the timing reference. No DB writes.

## Reproduce

Run from this directory with Python, NumPy, SciPy and FFmpeg, and the above exact binary.

```sh
python karaoke_acquire.py --output /tmp/wk-karaoke
python karaoke_stress.py --cli /path/to/wkhush --input /tmp/wk-karaoke --out /tmp/wk-karaoke/result1.json
python karaoke_stress.py --cli /path/to/wkhush --input /tmp/wk-karaoke --out /tmp/wk-karaoke/result2.json
python karaoke_fusion.py --cli /path/to/wkhush --input /tmp/wk-karaoke --out /tmp/wk-karaoke/fusion.json
```

Compare the two result JSON structures after removing rows' wall_s. Verify all source and PCM hashes; original audio stays in the designated private scratch directory. Do not commit original recordings or transformed sound.

Run 1 result SHA-256: 2a9d16bc89b3290dc7be2069208ddb9eef2eda73ff205b9c3da8af568c9d4723.
Run 2 result SHA-256: f31fcfbc318bc9f06519b4ffbb072d117bb35c9ff0278abaf79141b5b581abc8.
Fusion result SHA-256: 7d0d7abc5c46e4213ba7dcae8ee50d39e90bcda4be3f687d31a20a448f099157.
