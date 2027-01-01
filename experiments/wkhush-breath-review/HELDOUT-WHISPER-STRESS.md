# Independent real whispered-speech stress (no lexical recognizer claim)

Frozen T-zero candidate/stabilization algorithm from PR #1613 commit `92574b2`. New recordings not used in the preceding Mandarin/breath candidate tuning. Test on exact rebuilt WkHush Linux host CLI SHA256 `a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b`. CLI returns acoustic events, not words. These are event self-consistency and overlap with a baseline reference, **not** annotated syllable boundary accuracy, CER/WER, source separation, speaker verification or device performance.

## Sources and condition matrix
- [EXPRESSO Nguyen et al., Interspeech 2023](https://arxiv.org/abs/2308.05725), four speakers, 75 labelled whispered test utterances plus 69 corresponding same-speaker, equal-text default read utterances, 246.87+191.47 s. [Read test mirror](https://huggingface.co/datasets/shangeth/expresso) pinned `4e771845a19bf9a97f585fa07fef791ccfd535f7/read/test-00000-of-00001.parquet`, SHA256 `d23b70a5ffd8fdf3da2a4efa3a3d84ce87944508fb56275cb73a1bb785fc4ec5`. The file contains 588 rows in seven speech styles (no singing); only whisper and default were decoded. CC BY-NC 4.0; **noncommercial research only**. No audio or transcripts committed.
- [Hey Lemon streaming dictation](https://huggingface.co/datasets/hey-lemon/streaming-dictation-asr), all 16 consented in-house real whispered messages, single speaker, 666.027 s (11.10 min), pinned revision `1aa347ee84acd5f8c83e8d0e23532c2e170062b6`, CC BY 4.0. Prior separate project research may have used this corpus; not used in the specific previous candidate tuning. No exact normal pairs selected here.
- 160 recordings, 1104.366375 s (18.41 min), 91 whispers 912.897 s. Seven conditions per clip: native 1× / 1.5× / 3×, −12 dB, actual nonlexical HFA breath mixed at 10 dB and 0 dB full-clip RMS SNR, 0 dB +3×. Speed via FFmpeg `atempo=1.5` and chained `atempo=1.5,atempo=2`. Breath selected deterministically from eight pinned clips, seam tapered and cycled, no music mixed. Bound amplitude if necessary. 1,120 clip-condition executions, 5,892.9730625 seconds processed (~98.22 minutes) per full pass. Real utterances/new speakers were not used to tune the prior code; later fusion variants below are exploratory on this same set, not held-out for those variants.

## Fixed 1× own-arm acoustic reference, ±75 ms
Micro one-to-one matching against each method's clean 1× event series after nominal rate mapping. Reference is not truth; higher density can inflate the proposed arm comparison. 3× local FFmpeg warp is not exact. Count is number of candidates, not syllables correctly recognized.

| Whisper totals (91 clips) | Existing accepted | Proposed strong shape candidates | Existing F1 | Shape F1 | Unknown retained |
|---|---:|---:|---:|---:|---:|
| 1× (own reference) | 1988 | 4845 | 100.00% | 100.00% | 424 |
| 1.5× | 1584 | 3874 | 58.62% | 81.75% | 168 |
| 3× | 893 | 2246 | 26.03% | 50.71% | 73 |
| −12 dB | 1978 | 4842 | 97.48% | 99.87% | 415 |
| breath +10 dB | 1723 | 4232 | 62.89% | 85.18% | 678 |
| breath 0 dB | 1389 | 3381 | 42.94% | 72.57% | 1130 |
| breath 0 dB +3× | 745 | 1654 | 18.59% | 38.90% | 304 |

Worst condition has 7/91 recordings with zero existing accepted events, 0/91 with zero strong shape candidates. That is candidate survival, not corrected transcript. Excess candidates at clean speech disallow replacing existing recognizer. Typical median of per-clip p95 evidence-decision delay 154 ms at native speed and 117.5 ms under worst condition, from timestamps (not runtime CPU latency).

## Fairer common reference: fixed existing clean 1× timestamps (1,988)
| Whisper condition | Existing anchor coverage / F1 | Proposed shape anchor coverage / F1 |
|---|---:|---:|
| 1× | 100.00 / 100.00 | 80.18 / 46.66 |
| 1.5× | 52.67 / 58.62 | 76.01 / 51.55 |
| 3× | 18.86 / 26.03 | 50.35 / 47.28 |
| −12 dB | 97.23 / 97.48 | 80.23 / 46.71 |
| breath +10 dB | 58.70 / 62.89 | 73.49 / 46.98 |
| breath 0 dB | 36.47 / 42.94 | 59.15 / 43.81 |
| breath 0 dB +3× | 12.78 / 18.59 | 37.17 / 40.58 |

At the worst condition, common-anchor precision of candidate series is 34.09% existing / 44.68% proposed. This is not precision against human labels. At native 1× it is 32.90% proposed, reflecting overinclusion. The second full execution reproduced **every previous field** in 1,120 rows exactly, and added common-reference metrics. SHA256 original result `2280ca802be9617a65f60689bb48d3e2dcb9a51fb3c3e546b696b06db25ffbdf`; second `5fe596796ede85268bd66125e4fac2b498e9e91ce7da5e1446e42d931130d01c`.

## Exploratory sparse review supplement (not promoted)
Keep every original accepted event. Extra shape candidates enter a review-only shadow list when recent raw onset density is high, existing accepted events sparse and no existing event within 70 ms as of bounded evidence decision. Initial arm: 4 recent starts, median interval≤120 ms, min added spacing120 ms. Strict arm: ≥5, ≤95 ms, 150 ms spacing. The implementation is offline timing simulation (does not guarantee live callback event arrival). Both variants tuned after observing previous metrics, so need a new independent validation. No decoder text, DB or runtime changes.

| condition, 91 actual whisper clips | Existing F1 | Initial union F1 | Strict union F1 | Strict additional anchor matches |
|---|---:|---:|---:|---:|
| 1× | 100.00% | 89.89% | 97.98% | 0 |
| 3× | 26.03% | 31.57% | 28.21% | 43 |
| breath 0 dB | 42.94% | 44.85% | 43.17% | 11 |
| breath 0 dB +3× | 18.59% | 23.01% | 19.85% | 21 |

Strict adds 38 candidates in the worst condition (21 more existing reference anchors), retains all original events and adds 82 at clean 1× (no reference gain). Initial adds 161 in worst condition (79 anchor gain) but adds one false event on 9 real breath-only controls. Strict adds zero on these nine, still confounded by existing 26 false events. Strict normal clean1 524→527 (F1 100→99.71%). All 640 existing counters and matched anchors in both fusion variants exactly match the frozen stress run. Fusion result hashes initial `023e1119b04c7c4cd2f9c258ab4691b68043a7cc20fc8e8b0c8659525206c38f` and strict `127f5719e778259b584373def3585e29e74a5def2bb1fda1b2877296bd67d917`. Reject production promotion; candidate-only follow-up requires new actual Korean whisper/transcribed alignment with breath negatives, real utterance timing, false accept bounds, and real device latency. This test does not establish that added candidates are phonetic segments.

## Reproduction
Use exact speech-only parquet (download from pinned HF read/test URL), `heldout_acquire.py` to decode manifest-selected bytes into a fresh local workspace. It validates the seven permitted speech styles, source SHA256 and each decoded PCM SHA256. Retrieve earlier HFA `respiration-inputs.json` files only under their stated license; no source audio or data placed in production DB. Same exact CLI build recipe as earlier README. Set `OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1` if using multiple workers. Example:

```
python heldout_acquire.py --expresso-parquet /local/test.parquet --output-dir /fresh/heldout
python heldout_whisper_stress.py --cli /exact/wkhush --manifest /fresh/heldout/expresso/manifest.json --manifest /fresh/heldout/heylemon/manifest.json --breath-dir /local/breath-pcm --output /tmp/stress.json
python tzero_review_fusion.py --cli /exact/wkhush --manifest /fresh/heldout/expresso/manifest.json --manifest /fresh/heldout/heylemon/manifest.json --breath-dir /local/breath-pcm --output /tmp/fusion.json --strict
```
