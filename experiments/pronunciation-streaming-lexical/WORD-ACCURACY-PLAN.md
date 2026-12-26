# Real word accuracy on the existing token path (plan, nothing activated)

Scope: the current Whisper small Q5_1, fixed-ko, greedy path. No engine or model swap and no default change.

## Measured baselines (host only, no phone)

Run 51968672321 (main 785713c6), 12 eSpeak news-like sentences: 6 normal, 6 pseudo-whisper.
Recomputed from the raw rows of its evidence artifact.

| Arm | CER | Word edits / ref words | Ref words kept in order | Total RTF |
|---|---|---|---|---|
| Existing path, repeated 1 s prefix decode + final | 230/287 = 80.1% | 92/95 = 96.8% | 9/95 | 2.74 (final only, median 0.32) |
| Streaming Zipformer (rejected) | 286/287 = 99.7% | 95/95 = 100% | 0/95 | 0.105 (about 9.4x real time) |

Real read speech already measured in experiments/whisper-domain (CER only, other revisions):

- App native path, this model, 2 FLEURS ko_kr clips: 5/78 = 6.41% at 1x, 9/78 at 1.5x, 14/78 at 2x.
- faster-whisper base (not the app model), 8 Zeroth clips: greedy 36/274 = 13.14%, beam5 31/274 = 11.31%.

Inference: 80% CER on eSpeak against 6% on two real clips says the synthetic set mostly measures
the synthesizer. It cannot rank small accuracy changes. Real word accuracy for the app path is NOT MEASURED.

## Step 1: measure word accuracy on real speech

- Data: FLEURS ko_kr test (CC BY 4.0), revision 70bb2e84b976b7e960aa89f1c648e09c59f894dd. 60 clips picked by a
  fixed seed before any decode: 20 to tune, 40 held out. Exclude clips earlier experiments used.
- Path: the app's own Silero endpoint and native bridge (native-host-speech/build_host.sh).
- Metrics: exact words in order / reference words (primary), WER, CER, inserted words, blank and silence
  false accepts, RTF. Conditions: 1x, 1.5x, 15 dB noise. Report per clip.
- Output: the baseline table. No candidate is run until it exists.

## Step 2: split the errors before changing anything

For each tuning clip (never a held-out one), decode the whole clip once and compare with the endpointed result.
Classify lost words as: cut at an endpoint, spacing only (CER 0, word differs), numbers or Latin spelling,
or a real recognition error. Pick the largest class.

## Step 3: one change at a time, on the tuning set

Candidates, matched to the class found: endpoint padding and minimum silence; scoring-only normalization of
spacing and numbers (reported separately, never counted as a recognition gain); audio context length;
beam size at final decode only.

## Gate, declared now

Held-out exact-word count rises by at least 3 percentage points, no condition gets worse, silence false accepts
do not rise, final-decode p95 RTF is at most 1.2x baseline. Passing does not change a default: it needs
independent review and a handset measurement first. A failed gate is recorded in the research journal.
