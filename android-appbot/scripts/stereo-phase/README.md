# Stereo relative-delay hints (experimental; no speaker count/identity)
Algorithm reference: Knapp & Carter, "The generalized correlation method for estimation of time delay", IEEE TASSP 1976, DOI https://doi.org/10.1109/TASSP.1976.1162830 ; and noisy/reverberant direction limits discussed in https://ksp.etri.re.kr/ksp/article/file/62818.pdf . This implementation is an independent bounded GCC/PHAT-like estimator, not a reproduction of the diffuseness-mask paper.

16k signed stereo PCM, 1024-sample Hann window every 512 samples, zero-padded 2048 FFT, 250–7000 Hz cross phase with weak-bin weighting. Default ±8 samples (~17 cm path differential at 343 m/s), maximum configurable ±12; microphone geometry of Fold5 has NOT been measured/verified. Negative/positive mean relative channel delay, not physical azimuth. Eight-window averaging (warm-up four), primary strength ≥0.22 and support ≥0.5; second strength ≥max(0.15, 0.30*primary), separation ≥3 samples, per-frame support/co-presence ≥0.375. Spectral coherence veto ≥0.90 suppresses a coherent reflection as a false secondary. Thresholds exploratory, not calibrated. Dead/quiet, near-identical gain-scaled, central/ambiguous or poor signal abstention. Route verifier must provide genuine separate stereo channels and call reset on disruption. No WAV retention or external calls; in-memory overlapping PCM and bounded short spectra are cleared on reset. Output coincidentLagPeaks is strictly a correlation-peak observation, not a speaker overlap claim. Independent speech segmentation and/or track confidence must confirm any separation; no speaker identity, automatic diarization assignment or source reconstruction.

## Host proof
The public Chinese mono sample `0-four-speakers-zh.wav` is from the official sherpa-onnx diarization example (https://k2-fsa.github.io/sherpa/onnx/speaker-diarization/models.html), SHA256 bedf036caed208386c67b4ef4b11f83d74dd0d420b102163a1c33cd09cde7010. No fixture audio is committed. Construct reproducible 3s spatial mixes:
```
python android-appbot/scripts/stereo-phase/mix_public_sample.py /path/to/sample.wav /tmp/phase-mixes
```
Compile `StereoPhaseEstimator.kt`, `StereoPhaseEstimatorTest.kt`, and `StereoPhaseBench.kt` with Kotlin JVM 2.0.20, JVM target 17, JUnit 4.13.2; run JUnitCore and the benchmark class `kr.kivilab.appbot.ui.StereoPhaseBenchKt /tmp/phase-mixes`. Final independent host run on x86_64, OpenJDK 21.0.13.1: 7/7 JUnit tests; 1288 windows of public speech mixtures; median 0.317ms, p95 1.064ms per completed 32ms-hop window (not Fold5). Source mix first 1–4s and 8–11s, not independent recorded microphone tracks. Public bench deliberately includes strong short reflection and alternating voices, not only favorable synthetic cases.

|3s fixture|all truth lags present ±1 sample /92 windows|false lag windows|coincident peaks|
|---|---:|---:|---:|
|single +4/-4|89 each|0|0|
|single +15dB|55|0|0|
|overlap|59|0|59|
|overlap +15dB|41|0|41|
|weak second source (25% amplitude)|11|0|11|
|single echo|89|0|0|
|single strong coherent echo|89|0|0|
|overlap + echo|61|0|61|
|alternating (not true overlap)|4|0|4 false co-presences|
|zero lag, duplicate, dead, unrelated channels|0 each|0|0|

Coherence veto tested against same benchmark: prior no-veto strong echo had second lag in 89/92, now 0/92, with recall trade-off (clean overlap 71→59; weak 25→11). Alternating voices still trigger four coincident-peak windows and untested real rooms may generate false spatial peaks. This is not production accuracy or speaker-overlap validation. Neither this veto nor a second peak is evidence of separate speaker identities. The code must stay advisory, no microphone or actual phone tested, no vector or recognition changes.
