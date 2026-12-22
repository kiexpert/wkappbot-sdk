# NVIDIA Nemotron-3-Diarization local C ABI review
Official model card https://huggingface.co/nvidia/Nemotron-3-Diarization, citation Medennikov et al. arXiv:2611.12246, native runtime https://github.com/NVIDIA/NeMo-Speech.cpp/releases/tag/v0.3.1. 99.2M parameter 8 anonymous output slots, 10ms probabilities; not waveform separation, identity or ASR. Official CPU release Linux x86_64 archive 9,620,111 bytes SHA256 3613e32436ed8a760b6faafdb70121c53fe2a39341df33182fd946685d712e68; official model Q8 GGUF 107,012,128 bytes, revision 52a432672732425e4c19765b9fec9b5810e6f4ba, SHA256 08456d9e22cd9a323c0364d98375f3746d6e68507ebb705cd46438c534c7a3a1 verified. Runtime license Apache2.0, model OpenMDW1.1 https://openmdw.ai/license/1-1/ (retain agreement and notices in redistribution, clear third-party rights/consents), public Korean Zeroth project Lucas Jo/Wonkyum Lee, dataset card CC BY4.0 https://huggingface.co/datasets/Bingsu/zeroth-korean/blob/main/README.md. Rows44/124/225 hashes in results. No audio/model/identity vectors distributed.
Actual native C ABI on Intel Xeon Platinum 8573C CPU affinity4, 320ms pushes, 13s sequential, 12s overlap, 2s silence. Synthetic source slots from recordings, energy activity proxy and best permutation across session, not human DER or verified identities.
| Model card buffer | First frames after input | RTF sequential/overlap | max RSS KiB | Proxy precision/recall seq; overlap |
|---|---:|---:|---:|---|
|1.04s default|1.28s|.312/.276|167568|93.9/87.6%;92.2/96.7%|
|.64s(6+2 frames)|.96s|.618/.708|179816|88.5/91.7%;86.9/91.3%|
|.32s(3+1 frames)|.64s|1.328/1.147|197312|85.2/85.6%;86.8/90.8%|
No computation timing in buffer numbers; CPU p95 push default436/374ms vs ultra875/785ms. Silence zero slots all. .32s exceeds RTF1, default headroom preferred; .64s candidate after physical proof. Model create 4–5ms likely lazy map not startup compute. Separate tests not comparable to earlier SI-SDR/phase accuracy.
Verified official AArch64 archive SHA256 8d419001d733b0bda8611b38be3f4db13df2efe01d7f56c9be75f140877afdb5; readelf AArch64, interpreter /lib/ld-linux-aarch64.so.1, libc.so.6 and libstdc++.so.6. Linux glibc not Android Bionic. Need NDK source/JNI C++17 CMake>=3.26 SentencePiece dependencies, physical Fold5 concurrent Whisper/Silero thermal endurance proof. C ABI compacts raw frame probabilities older than ~20min but preserves segments; product must close/reset session on stop, no voiceprint persistence, generic labels only, uncertainty stays unknown.
## Competitor features (not accuracy benchmarks)
| Product | Idea to learn |
|---|---|
| [CLOVA Note](https://naver.worksmobile.com/products/clovanote/) / [speaker edits](https://help.naver.com/service/24269/contents/12829?osType=PC)| Korean corporate vocabulary, minutes/actions, per-segment correction |
|[Otter](https://otter.ai/)|Live transcript search/follow-ups|
|[Fireflies](https://fireflies.ai/notetaker)|Keyword/speaker/time search|
|[PLAUD Note Pro](https://www.plaud.ai/pages/plaud-note-pro)|4 MEMS beamforming, advertised 50h specific mode not benchmark|
|[Pixel Recorder](https://support.google.com/pixelphone/answer/16269004)|Ephemeral on-device speaker models, US English labels|
|[Notta](https://support.notta.ai/hc/en-us/articles/4403163792027-Does-Notta-support-speaker-identification)|Japanese-only real-time mic speaker ID, upload supported languages up to 10|
|[Samsung Transcript Assist](https://www.samsung.com/us/support/answer/ANS10000942/)|Korean recorded audio, not live|
|[MacWhisper](https://goodsnooze.gumroad.com/l/macwhisper)|Local M-series Nemotron support|
AppBot differentiation offline KO/EN mixed live whisper/normal, compact per-speaker IME tracks, no retained PCM, confirmed corrections only, optional decisions/owner searchable links to original. No competitor comparative accuracy claimed.

## Extended synthetic 4/8-recording stress test
Same exact official C ABI default 1.04s geometry and verified model/runtime reacquired after environment reset. Eight public Korean recordings from rows44/124/225/310/21/99/188/404, known distinct recordings only (dataset row audio/text, no speaker ID metadata). Source slots could represent same real speaker, so recording-proxy matching can incorrectly penalize model's true same-speaker merging; do not call this 4/8 speaker DER. Staggered arrival with partial overlap, recurrence of first two recordings at end, quiet second recording −12dB; other levels 0/−3/−6dB; synthetic instrumental harmonic pluck music +3dB relative to entire speech RMS, no sampled song or vocals. Energy proxy threshold .25 of source RMS, best one-to-one recording assignment across **full session**.
| Synthetic scenario | proxy precision/recall | used anonymous slots | quiet source matched recall | overlap proxy frames hit | RTF |
|---|---|---:|---:|---|---:|
|4 recordings clean|74.0/71.5%|3|90.3%|97/188|.324|
|4+music|54.1/53.5%|2|0%|173/188|.291|
|8 recordings clean|53.2/39.2%|4|77.1%|82/308|.449|
|8+music|50.6/31.7%|3|0%|134/308|.439|
|music only|0 predicted slots|0|N/A|N/A|.151|
|silence only|0 predicted slots|0|N/A|N/A|.154|

Overlap hits indicate >1 active predictions during >1 active reference recordings, not right identity. Music overlap hits rising while matched source accuracy declines implies overlap evidence alone insufficient. Quiet-slot zero means no assignment matched the source under best global permutation; not proof that every individual quiet waveform was muted, model does not output waveforms. This single synthetic instrumental negative case cannot generalize to music/vocals. Throughput passes host only; p95 408–693ms calls. Generic slot probabilities useful only as advisory time evidence, preserve unknowns and primary ASR. Strongest-first and independently validated separation/denoise candidates remain necessary for loud interfering music and multiple active speakers. No model promotion; actual human-annotated multi-speaker Korean meetings and physical Android omitted.
