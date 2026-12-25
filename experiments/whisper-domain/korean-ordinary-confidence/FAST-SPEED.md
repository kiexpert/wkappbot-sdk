# Korean read-speech speed stress (research only)

Eight real ordinary Korean read-speech clips from the exact #1261 FLEURS test pilot, pinned by baseline SHA256 717fd74433ce6aa2d3c905588d04c6c4b81ebc8742595ba21a08c8eaf3800c29. Dataset creators' [Google FLEURS](https://huggingface.co/datasets/google/fleurs), [paper](https://arxiv.org/abs/2205.12446), CC BY 4.0. [Systran/faster-whisper-base](https://huggingface.co/Systran/faster-whisper-base) model MIT. No user data, YouTube, music, whisper or microphone/device capture; no actual rapid-speaker benchmark. Derived retiming of original recorded speech, not synthesized speech. No identifiable speaker data, waveforms, transcripts or hypotheses committed. Distinct public clip/sentence IDs, not proven distinct speakers. All code research-only.

Reproduce with Python 3.12, `pip install faster-whisper==1.2.1 ctranslate2==4.9.5 av==19.1.0 numpy==2.5.5`, FFmpeg 7.1.6 (version recorded). Download exact pinned sources to ignored assets:
```sh
mkdir -p assets/model
D=https://huggingface.co/datasets/google/fleurs/resolve/70bb2e84b976b7e960aa89f1c648e09c59f894dd/data/ko_kr
curl -fL "$D/test.tsv" -o assets/test.tsv
curl -fL "$D/audio/test.tar.gz" -o assets/test.tar.gz
M=https://huggingface.co/Systran/faster-whisper-base/resolve/ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66
for f in config.json model.bin tokenizer.json vocabulary.txt; do
  curl -fL "$M/$f" -o "assets/model/$f"
done
python -m unittest -v
python fast_eval.py --output rerun.json
```
The helper `evaluate.py` is the official #1261 ordinary pilot module in this directory; the pinned baseline is `report.json`. Source archive, TSV, model and baseline digest enforced. The same 8 preselected clips are matched by public ID and original WAV digest. Only selected speech extracted to memory. FFmpeg atempo=1.5 or 2.0 uses a pitch-preserving time-stretch algorithm, not resampling by changing sample rate; no measured pitch preservation guarantee. Output fixed 16kHz mono float32 WAV, duration checked against nominal rate. At 2x also fixed inverse atempo=.5 and beam5, a diagnostic candidate only. No post hoc best-of selection, no auto slowing or acceptance. Decode config exact prior forced Korean greedy1/beam5, temperature0, no VAD, no previous text conditioning, CPU int8 four threads. All output text and original dataset raw reference (TSV field2) normalized NFC casefold and retain Unicode letters/numbers; aggregate CER via total edit count / total normalized reference length. Word probabilities uncalibrated. Original 1x scores carried from previous run; host variation prevents timing superiority claims. RTF = actual wall-clock decode/fast input duration; total RTF additionally includes speed transform and inverse transform where used, excludes model load. Slowback denominator is original fast input duration, not expanded output. No noise-only rows.

## Actual measurements

| speed | greedy errors / CER | beam5 errors / CER | median greedy / beam5 decode RTF |
|---|---:|---:|---:|
| 1x prior | 53/401 (13.22%) | 50/401 (12.47%) | .083 / .084 |
| 1.5x | 81/401 (20.20%) | 65/401 (16.21%) | .105 / .125 |
| 2x | 120/401 (29.93%) | 107/401 (26.68%) | .148 / .166 |
| 2x inverse-slow candidate | not tested | 110/401 (27.43%) | .192 beam5 |

Zero empty outputs in 40 actual decodes. Beam5 reduced aggregate errors vs greedy at both edited speeds but did not restore original accuracy. Slowback improved four of eight and worsened four; net +3 errors vs direct 2x beam5. It is not a supported default. Model load host 1.006s; median 1.5x greedy/beam5 .870s/1.115s, 2x .884s/1.026s, inverse beam5 1.118s. Slowback total median RTF .226. These are small same-source read-speech measurements, not natural 1.5x/2x articulation, Korean whisper, YouTube's proprietary algorithm, Fold5 performance or generalized accuracy. No new model trained. Keep uncertain results as review candidates only.

Report SHA256 1d3f0ef0b1977562067934ad879482629ed087d404ecef54fbb6a16baddf9b8f.
