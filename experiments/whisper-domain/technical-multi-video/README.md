# Multi-source technical video speech pilot

Three independent conference talks/subjects from FOSDEM Jan31–Feb1 2026. Licensed official recorded versions have corresponding YouTube videos; actual test **did not access or capture YouTube streams**. [Speaker manual](https://archive.fosdem.org/2026/manuals/program/speaker/) explicitly records speaker consent for CC BY-SA distribution. The event pages' own content is CC BY 4.0; recording treated as CC BY-SA. [FOSDEM recording archive](https://video.fosdem.org/2026/). Source details and creator credits in manifest.

- WebAssembly on Kubernetes, Fabrizio Lazzaretti / Linus Basig (whole-program credit): [presenter post with matching YouTube](https://lazzaretti.me/post/talks/2026/fosdem-wasm-on-kubernetes/), [YouTube](https://www.youtube.com/watch?v=udKx11-ho7s). 15.600–79.120s.
- Git complexity with Rust and Gitoxide, Kiril Videlov: [FOSDEM](https://archive.fosdem.org/2026/schedule/event/EQAECR-rust-gitoxide/), [matching YouTube](https://www.youtube.com/watch?v=iSAMvE3yzfc). 30–76s.
- Rust Coreutils in Ubuntu, Sylvestre Ledru: [FOSDEM links YouTube](https://archive.fosdem.org/2026/schedule/event/DTYYL9-rust-coreutils/), [YouTube](https://www.youtube.com/watch?v=12lA5GyZSZo). 26–71s.

Preferred Korean channels 엔지니어TV, 잡식왕, 안될공학 no verified direct licensed speech download/reference located. [FOSS for All Korea Nov28 2026](https://forum.fossforall.org/t/foss-for-all-conference-2026/226) official 29 CC BY4 YouTube recordings but no authorized downloadable speech segment/reference located. None retrieved. This English fallback is not Korean media or an actual YouTube-stream test.

Preselected three speaking intervals after inspecting official caption cues, before ASR (no marked music in these segments, no human listening/music classifier verification). No protected music sought. Only official direct bounded HTTP206 prefixes, never whole videos: WASM 9MiB/93983742 bytes, Gitoxide 5MiB/78012919, Coreutils 3MiB/43744247. Initial WASM/Git prefixes were insufficient; extended precise byte ranges before decoding without changing intervals. FFmpeg extraction confirmed full 63.52/46/45 seconds; some truncated WebM diagnostic is expected and not incomplete selected WAV. Raw assets ignored. Test data not provided here, no raw captions or hypothesis copies stored in Git. Credit source license and publisher.

## Reproduce
Python 3.12, faster-whisper==1.2.1 ctranslate2==4.9.5 av==19.1.0 numpy==2.5.5, FFmpeg 7.1.6. Pinned MIT [Systran/faster-whisper-base](https://huggingface.co/Systran/faster-whisper-base) revision ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66, exact four model file digests enforced. With empty ignored assets dir:
```sh
python fetch.py
python -m unittest -v
python evaluate.py --model /path/to/pinned/model --output rerun.json
```
Fetch exact bounded media, require HTTP206 and exact Content-Range/digest before decode. Official VTTs exhibit obvious automatic transcription errors, especially Coreutils proper names. **No human validated accuracy/CER/WER claim.** Normalized lowercase alphanumeric words (internal apostrophe retained), whole cue intervals selected, exact alignment minimizes edit distance then maximizes exact match count. Caption agreement=matched reference words/ref words; edit ratio=edits/ref. Technical phrase types preselected from caption and official topic (two to five per clip, not exhaustive actual recall); literal presence only with punctuation normalization. No inferred "correct" spelling if caption itself is wrong.
Retiming uses FFmpeg atempo 1.5, pitch-preserving algorithm not resampling speed; not YouTube's actual implementation, pitch preservation not independently measured. Normal and edited rate both forced English, beam1 and beam5, temperature0, VAD off, previous-text conditioning off, CPU int8 four threads. No subsequent auto acceptance, no actual phone timing. Model pretraining exposure unknown.

## Actual 154.52s/416 caption words total

| rate/config | matching words / caption agreement | caption edits | phrase types present | median decode / RTF |
| :--- | ---: | ---: | ---: | ---: |
| 1x greedy | 372/416 = 89.42% | 51 | 9/11 | 3.668s / .082 |
| 1x beam5 | 378/416 = 90.87% | 45 | 9/11 | 5.316s / .118 |
| 1.5x greedy | 370/416 = 88.94% | 57 | 9/11 | 2.677s / .089 |
| 1.5x beam5 | 376/416 = 90.38% | 48 | 10/11 | 3.968s / .116 |

All three included, micro-aggregate on denominator 416, 12 actual decodes, zero empty. Host model setup .750s. RTF decode/input duration excludes setup and transform. Beam5 improves agreement for this sample; worse/better per clip and unknown caption correctness. Not ground truth accuracy, natural fast talk, phone, Korean or whisper, no broad competitor comparison or product claim.

Report SHA256 a4086fa0f45b3fa2c7b37e7c3d5c36e65967c512a4b5e55b62139ef31f58bd22; manifest SHA256 36c59c01bde58455c8575f1cf901cf3ab7a32cb482c3dcc2f0f50745ae50734e.
