# Korean ordinary speech confidence & disagreement pilot

**Research-only, no automatic acceptance, no production changes.** Eight existing Korean read-speech test recordings from Google FLEURS, not Korean whisper, not user audio. The recording/test corpus is licensed CC BY 4.0 and released by the dataset creators; cite Conneau et al. (2022), [paper](https://arxiv.org/abs/2205.12446), [dataset](https://huggingface.co/datasets/google/fleurs). Recorded native read-speech with dataset transcription, not spontaneous or noisy speech. Corpus-level test/train speakers are documented distinct, but public rows lack speaker IDs; our eight distinct sentence IDs and files do **not** establish eight independent speakers. No claim this model never saw FLEURS in its pretraining.

## Reproduce

Install CPython 3.12 environment: `pip install faster-whisper==1.2.1 ctranslate2==4.9.5 av==19.1.0 numpy==2.5.5`. The model is [Systran/faster-whisper-base](https://huggingface.co/Systran/faster-whisper-base), MIT listed by publisher (OpenAI Whisper converted to CTranslate2). Download pinned public files into ignored assets:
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
python evaluate.py --output reproduced-report.json
```
File digests enforced; archive SHA matches original HTTP linked ETag. Eight deterministic files from 382 rows selected before decode by sorting SHA256('wk-fleurs-ko-pilot-v1'+NUL+filename), first unique sentence IDs, no selection using audio or ASR results. Tar only selected members read into memory, no extraction of other recordings. Public clip IDs, full WAV-file SHA256 (field historically named pcm_sha256), duration, metrics only in report; no audio, references, hypotheses, identities, metadata about individuals, or tokens in Git. Raw TSV field 2 is the provided nonnormalized reference; NFC casefold and retain Unicode letters/numbers, removing spaces and punctuation, same for outputs. CER is total Levenshtein edits/total normalized reference characters. Numeric verbalization is not normalized; this strict metric is not identical to every FLEURS scoring protocol.

One multilingual model, forced Korean, offline CPU int8, 4 threads, temperature zero, VAD off, word timestamps enabled, no previous text conditioning. Greedy beam1 versus beam5 are two configurations of the same model, not independent engines. Mean word probability and log probability are model evidence, **not calibrated confidence**. Fixed review-priority rule before decode: either empty, disagreement edit/max(hypothesis lengths,1) >0.1, mean greedy word probability missing or <0.6. Other rows are merely routine review candidates, never accepted. No thresholds tuned on these rows, no generalization claim. Public data may have minor transcription mismatches; no additional manual relabeling performed.

## Actual results

8 rows, 401 normalized reference characters. Greedy 53 errors (13.22% CER), beam5 50 (12.47%). Five differing outputs; review-priority 2 rows, 6 routine candidates. The latter still had 40 greedy errors/318 chars, 41 beam5 errors/318, and 5/6 were not exact. Row3 same output from both decodes and 10/38 errors, row7 18/90 versus 20/90 despite mean greedy word probability 0.787. Thus agreement/high model probabilities cannot justify automatic acceptance. Row4 4/36 greedy errors versus zero beam5 errors, rule identified review. No threshold tuning or replacement of observed results. Host model load 1.557s, median decode 0.829s/1.030s; not phone performance, no external system comparison. No inference about Korean whispers or 9x improvement.

Model loader's latest PyAV dependency changed API; decode validated 16kHz mono finite float32 directly before inference. This preserves existing WAV samples, not synthesis. Actual report SHA and model hashes in report. Atomic checkpoint after each completed row is ignored locally.
