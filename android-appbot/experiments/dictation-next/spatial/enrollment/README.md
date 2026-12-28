# Dual-window voiced enrollment (review-only experiment)

This isolated host experiment proposes a stereo review candidate when a known target-only 2.4s introductory span stays directionally stable despite bus noise. It does not activate recording, identify people, change the original signal, replace ASR output, or alter production. Call `enrollment(x, p)` or `review_candidate(x, p)` with finite normalized 16 kHz stereo and 75 fresh native Silero 512-sample scores covering the intro. None means abstain and keep original; never automatic switching. Bounded experiment up to 288000 samples, not a product limit. Whole-span STFT/lookahead is not a realtime or phone result.

Run `python -m unittest -v test_enrollment` (Python with NumPy and SciPy); synthetic fixtures, no network/device/files. Two disjoint intervals each require ≥5 VAD-positive windows, phase score≥.50, margin≥.08, lag agreement≤.5 sample; bounded lag tracker and local loaded covariance MVDR. Inspired by [Souden et al. IEEE 2010](https://ieeexplore.ieee.org/abstract/document/5089420).

## Recorded independent native host evaluation (not the unit test)
Three fresh public Korean Zeroth test rows28/65/260, speakers105/126/149, dataset revision 1fe937899f828af822293d05e086200946088bdf. Actual DEMAND TBUS public SPARCO mirror revision 9494656cfa837f881a718db97111c35d331a6e5b, blocks36/38/48 and controls50/52. Synthetic stereo reflection, target-only first 2.4s except bus, SIR −5dB and bus SNR +5/0/−5. Actual host native Whisper Small multilingual Q5_1 SHA ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb, native Silero v6.2 SHA 2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987. Whisper.cpp v1.9.6 archive SHA7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445. Nine full-utterance native decodes; no recording, model, or transcripts shipped. Source hash pins in pins.json; aggregate and per-case metrics in results.jsonl.

|Case|Reference chars|Raw edits|Prior edits|New edits|Raw/old/new SI-SDR (dB)|
|---|---:|---:|---:|---:|---|
|Fixed reflected|55|51|51|19|−5.891/−19.499/−0.077|
|Forward crossing|36|37|18|22|−7.074/−5.364/−5.540|
|Reverse nonlinear crossing|39|23|15|13|−8.369/−8.170/−8.285|
|Total|130|111 (85.4%)|84 (64.6%)|54 (41.5%)|n/a|

All three enrollment pairs agreed; two real bus-only controls abstained; independent synthetic −3/+3 direction-disagreement control also abstained despite strong individual evidence. Improvement mostly fixed geometry; moving old 33/75 vs new 35/75 is not superiority. No real phone, natural crowd or whisper evidence; target intro may not exist. No product default and no user audio retention. Unit tests verify formula and abstention; they are not a standalone CER replay harness. The actual native full-speech fixture and decoder were run separately; no claims of real-time or device proof.

Data attribution: Zeroth-Korean [OpenSLR40](https://openslr.org/40), CC BY 4.0; DEMAND [official dataset record](https://zenodo.org/records/1227121), CC BY-SA 3.0, pinned public mirror used for audio. Whisper/whisper.cpp MIT. No original recording or model weights in this source-only contribution.
