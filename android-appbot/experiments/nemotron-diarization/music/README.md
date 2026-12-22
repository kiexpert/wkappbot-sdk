# Matched music-mask + anonymous diarization research

This is an **opt-in host experiment**, not part of Android builds or regular CI. No model weights, binaries, sample recordings, personal data, test transcripts, or result artifacts are distributed here. The model emits anonymous activity slots, not speaker identities or separated waveforms. Keep the original signal primary; an independently gated, non-destructive candidate is for explicit review only.

## Reproduction

Use the sibling `../host/` benchmark and its manually acquired, hash-checked assets. This experiment expects `benchmark.py` and `extended.py` in that folder. It performs **no downloads**. Python 3.12, NumPy 2.3.5 and SciPy 1.17.0 were used on host CPU. From this directory, use the explicit test command. Run the actual model benchmark from a separate scratch output directory:

- `OPENBLAS_NUM_THREADS=1 python test_coupled.py --run` — deterministic synthetic/mocked tests; no model, runtime or recording loads.
- `OMP_NUM_THREADS=4 OPENBLAS_NUM_THREADS=1 python /absolute/path/to/music/coupled.py --run` — opt-in actual model benchmark. Writes a local `result.json` (do not commit or publish). Original complete-utterance/phone tests are separate.

Pinned public source assets:
- [NVIDIA NeMo-Speech.cpp v0.3.1](https://github.com/NVIDIA/NeMo-Speech.cpp/releases/tag/v0.3.1), Linux CPU archive SHA256 `3613e32436ed8a760b6faafdb70121c53fe2a39341df33182fd946685d712e68`, Apache-2.0 runtime.
- [Nemotron-3-Diarization](https://huggingface.co/nvidia/Nemotron-3-Diarization), revision `52a432672732425e4c19765b9fec9b5810e6f4ba`, Q8 GGUF SHA256 `08456d9e22cd9a323c0364d98375f3746d6e68507ebb705cd46438c534c7a3a1`, [OpenMDW 1.1](https://openmdw.ai/license/1-1/). Review all applicable model and downstream rights before redistribution; Linux glibc runtime is not Android Bionic.
- Public Korean recordings: [Bingsu/zeroth-korean](https://huggingface.co/datasets/Bingsu/zeroth-korean), Lucas Jo/Wonkyum Lee, dataset CC BY 4.0. Prior rows44/124/225/310, disjoint holdout21/99/188/404, original hashes provided by sibling host experiment. Dataset metadata has no speaker ID, so these are distinct recording proxies only.
- Periodic mask methodology inspired by [Rafii and Pardo's REPET](https://users.cs.northwestern.edu/~zra446/repet.html), independently implemented. Uses mixture-only log-spectral recurrence, minimum score .35/contrast .25, 35th-percentile power template and minimum gain .2. Exact rejected path preserves the original bytes. Synthetic pitched triads, bass and percussion; no recorded music. It is whole-window review, not a claimed streaming implementation.

## Matched results, observed on actual pinned host model

Same raw/candidate scene, same v3-streaming default model geometry, new stream per case, 320ms pushes, quiet second recording −12dB, music level +3/+10dB relative to combined speech. Source activity is an energy proxy, measured via best one-to-one assignment across the full session, **not human DER or confirmed speaker identity**.

| Set | Recordings | Music level | All-source matched activity recall % raw→candidate | Quiet-source recall % raw→candidate |
|---|---:|---:|---:|---:|
| Prior |2|clean|96.1→96.1|93.9→93.9|
| Prior |2|+3|83.4→97.2|64.7→95.1|
| Prior |2|+10|77.0→83.3|50.6→64.7|
| Prior |4|clean|67.9→67.9|79.5→79.5|
| Prior |4|+3|54.1→65.3|0.0→96.6|
| Prior |4|+10|58.5→56.0|16.5→75.0|
| Holdout |2|clean|84.8→84.8|92.6→92.6|
| Holdout |2|+3|96.1→93.4|92.9→87.9|
| Holdout |2|+10|92.8→94.0|87.9→88.8|
| Holdout |4|clean|90.8→90.8|95.3→95.3|
| Holdout |4|+3|91.0→93.6|90.0→94.4|
| Holdout |4|+10|94.3→94.6|87.9→92.1|

Four clean cases exact bypass. Prior4 +3 unmatched predicted activity 568→487 but false activity on reference-silent frames 52→66; quiet-recall gain is not universal. The cloud scratch reset after these confirmed outputs, so exact console values are retained here and source was recovered from reviewed inputs; detailed frames/timing and final music-only/silence runs were not recovered. Noisy full-utterance ASR from this coupling not verified. Do not automatically select masked audio based on reference-only metrics.

## Complementary prior research

- Independent synthetic repeated-instrument test with actual public Korean recordings 15/105 prior and 205/305 holdout, exact pinned multilingual Tiny ASR: 16 periodic cases at 0/−5/−10/−15dB speech-to-music. Holdout332 chars errors276→216, mean SI-SDR gain10.92dB; one 0dB case harmed. Stricter review gate then froze on new untouched rows19/309: clean both exact bypass, −10dB repeating music errors82→44. No claim for arbitrary non-repeating music. Whisper.cpp Tiny weights revision `fb5ed9369c26eaf08392504d8446da431e0fffb9`, multilingual artifact SHA256 `be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21`, `pywhispercpp==1.5.1` host test; not bundled or invoked here.
- Actual singing study: [VocalSet CC BY 4.0](https://zenodo.org/records/1193957), Wilkins, Seetharaman, Wahl, Pardo (2018), pinned public subset [c48ab544](https://github.com/mblackman/vocalset-vowel-voicebanks/tree/c48ab544e94e9788fec11be52b365026bb4a017c), f1/m1/f7/m7 sustained singing, Korean rows25/115/215/315. Holdout no-backing four cases194 chars, raw107→known-direction candidate69 edits; correct blind lags in3/4 subset raw96→candidate51. Actual 1905 public-domain [Auld Lang Syne](https://commons.wikimedia.org/wiki/File:Auld_Lang_Syne_-_Nelly_Melba_(1905).ogg), Nellie Melba with band, two excerpts: high waveform separation but one ASR result worsened. Singing-style, instrumental and speaker identity are distinct; never classify purely pitched sounds as speech, do not turn unknown or lyrics into target input; no automatic insertion.

Physical Fold5, actual bar recordings, all-day microphone/thermal behavior, model licensing review and Android build are separate requirements. Not a product implementation.
