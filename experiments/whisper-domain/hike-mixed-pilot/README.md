# Korean-English mixed speech & explicit loanword reference pilot

Research-only. New held-out clips from **same HiKE corpus**, not independent dataset nor speaker-disjoint. Actual human recordings: [paper §3.2](https://arxiv.org/html/2509.24613v1) describes 13 bilingual Korean-English speakers recording scripts in quiet rooms on personal devices; 29 deviations excluded, 1,121 retained. Script authors used human + LLM writing; speech was actually recorded, not TTS. [Dataset publisher](https://huggingface.co/datasets/thetaone-ai/HiKE) Apache 2.0; [peer-reviewed citation](https://aclanthology.org/2026.findings-eacl.33/). The paper distinguishes synthetic fine-tuning data from the recorded evaluation corpus. No speaker metadata in result. No unverified audio from YouTube, music, or private voices. Independent Nexdata Korean-English read-speech corpus requires commercial purchase; its public audio-only demo had no reusable reference/permission established; excluded.

Selection fixed before decoding: ordinal >=500, software development or academic category, both Korean and Latin script and >=1 publisher loanword pair present in reference; compare counts of contiguous Hangul runs and English letter runs, skip ties; first four each Korean/English dominant. This is **language-run dominance**, not duration, token language confidence or speaker nativeness. Selected ordinal 510,519,522,523,536,545,575,597; no overlap with known earlier HiKE examples 110,111,116,118 or initial small-row experiments. Complete historical prior sampling inventory unavailable, no claim of statistical independence. No holdout parameter tuning, no automatic acceptance or selection.

## Reproduce
Use Python 3.12 with pyarrow for extraction (version in report), separate Python 3.12 faster-whisper==1.2.1 ctranslate2==4.9.5 av==19.1.0 numpy==2.5.5 environment for decode. Use same pinned [Systran/faster-whisper-base](https://huggingface.co/Systran/faster-whisper-base) MIT model from #1261, revision ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66, exact four file digests checked in code.
```sh
mkdir -p assets
curl -fL 'https://huggingface.co/datasets/thetaone-ai/HiKE/resolve/255609b24005e1fcce3f8b3a452260aaf2872cc9/data/test-00000-of-00001.parquet' -o assets/hike.parquet
python -m unittest -v
set -o pipefail
python select_clips.py assets/hike.parquet | /path/to/asr-venv/bin/python evaluate.py --model /path/to/pinned/model --output rerun.json
```
Parquet SHA256 cc807d5e31c92df85a46445b28df2b239f7fb33943a35502161af61c1ee8b4d0 matched HF linked ETag. Selected audio/reference/loanword labels pass only via local process pipe, not logged in raw form; audio resampled to mono float32 16kHz if necessary, no synthesis. Immutable model hash. Four actual decode conditions forced ko and initial auto language × beam1/beam5, temperature0, VAD off, previous-text conditioning off, same CPU int8 four threads. Auto language detection chooses one global language, not per-word code-switching. Word probabilities uncalibrated. No claim model training never included dataset.

Strict MER units Hangul syllables + Latin/digit word runs; casefold, NFC, punctuation ignored. Strict CER all Unicode letters/numbers; no special numeric verbalization. Uses publisher text_normalized reference. Not official HiKE loanword-aware MER/PIER scorer, no claims of benchmark reproducibility against paper totals. Loanword **type presence per utterance**: 19 publisher-provided Korean/English pairs that occur in normalized reference, exact literal spelling; English alias bounded by non-Latin/digit characters, Korean spelling may be attached to particles (substring match, potential incidental overlap). Strict score same-script presence; equivalent score either publisher-specified form; not phonetic scoring, not all technical terms and not instance-level aligned recall. No synthesized aliases, no context prompt, no new mapping learned from these rows.

## Actual result (237 strict MER units, 706 strict chars, 19 loanword labels)

| condition | strict MER edits/rate | strict CER edits/rate | strict/equivalent loanword types |
| --- | ---: | ---: | ---: |
| forced KO greedy | 312 / 131.65% | 404 / 57.22% | 10 / 11 of 19 |
| forced KO beam5 | 198 / 83.54% | 350 / 49.58% | 9 / 10 of 19 |
| auto greedy | 94 / 39.66% | 189 / 26.77% | 12 / 13 of 19 |
| auto beam5 | 96 / 40.51% | 251 / 35.55% | 11 / 12 of 19 |

One extreme row dominates improvement: ordinal545 had 19 reference units and 221 greedy output units/errors in forced KO, beam5 105 errors; both auto EN candidates 3 errors, auto detected EN probability .980. Seven other rows selected KO and are unchanged. On four KO-dominant rows auto/forced identical errors62/114 greedy,60/114 beam5. For remaining 3 English-dominant rows auto still chose KO. This does **not** support broad language switching or adaptive per-word claim; severe excess should prioritize review. Beam5 sometimes degraded. 32 actual decodes none empty. Host median forced1.097/1.490s, auto1.738/2.036s. Small same-corpus pilot, no user/whisper/Fold5/generalized performance. MER >100% possible due to insertions, not negative accuracy. Report SHA256 5e3cfc6203ab0b245886f89fab2bfd9b6d0758eff1b21e6578cb34f49928590e.

Only local aggregate rows, public clip IDs, asset hashes, counts, language evidence, and code committed. No waveform, reference, hypothesis, loanword content, speaker identity or protected media.
