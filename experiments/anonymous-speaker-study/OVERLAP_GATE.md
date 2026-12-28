# Public Korean overlap-abstention pilot (not waveform separation)

Sources: Zeroth Korean CC BY4 and public CC0 bus preview, same exact source SHA and utterance
selection as UNKNOWN_COUNT.md. Data is used transiently; no user recordings or real names,
persistent identity embeddings, audio, or segment membership outputs.

Neural model: official sherpa-onnx public release package, pyannote segmentation 3.0,
https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2
Package SHA256 24615ee884c897d9d2ba09bb4d30da6bb1b15e685065962db5b02e76e4996488.
The archive contains MIT license ©2022 CNRS. Full precision model SHA256
220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079. Official model card and
fixed output mapping: https://huggingface.co/pyannote/segmentation-3.0 ; official public distribution
https://k2-fsa.github.io/sherpa/onnx/speaker-diarization/models.html .
Related primary work: Plaquet and Bredin, Powerset multi-class cross entropy loss for neural speaker diarization,
Interspeech 2023, https://www.isca-archive.org/interspeech_2023/plaquet23_interspeech.pdf .
SepFormer model Apache-2.0 documented at https://huggingface.co/speechbrain/sepformer-wsj02mix ;
not executed: runtime unavailable and model checkpoint/dependencies not audited for tensor-only loading.
No actual source separation or SI-SDR evaluation performed here.

Actual ONNX Runtime 1.32.0 CPU inference of locally hashed model, no remote Python model code.
Model output is 7 local powerset classes: silence, 3 individual activity classes, 3 two-active classes.
Only local count>=2 is used, never a speaker ID or linking local classes between windows.
10s 16k mono windows/5s hop; shorter clips zero padded and padded-region frames ignored.
Fixed decision before execution: at least 250ms consecutive two-active argmax frames (15 frames).
Clip-level paired mixture controls (same 60 heldout queries as previous study, not fully annotated frame labels).
No threshold tuned on controls, no frame DER claim. Ambient bus stress contains other conversation; its
flag counts are descriptive, not labelled true/false positives.

| Condition | model overlap flagged | baseline unsafe single label / wrong | gated unsafe single label / wrong |
|---|---:|---:|---:|
| 60 clean heldout | 0 | 0 wrong, 58 correct | 0 wrong, 58 correct |
| 60 equal-power paired overlays | 58 | 9 unsafe single labels | 0 unsafe single labels |
| 60 bus +10dB | 0 | 2 wrong,1 correct | 2 wrong,1 correct |
| 60 bus 0dB | 5 | 0 accepted | 0 accepted |

Detector: 58/60 positive controls flagged and 0/60 clean false positives, under this small matched
synthetic overlap construction. Combined abstention rejected all 60 overlays (two unflagged clips were
already rejected by baseline), with no additional clean abstentions. This is not guaranteed in arbitrary
conversations and does not remove two bus-error accepts. Median detector host time ~43ms/full query;
not microphone-to-UI latency, no mobile runtime measured.

Reproduce:
```sh
OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1 python overlap_gate.py --parquet /path/to/pinned/test.parquet --model /path/to/pinned/model.onnx --noise /path/to/pinned/bus.mp3 --output overlap-gate-report.json
```
