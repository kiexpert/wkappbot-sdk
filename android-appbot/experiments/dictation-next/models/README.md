# Dictation-next model experiments (host-only)

Source-only reproduction package for genuine native streaming multilingual ASR and human-annotated AMI room diarization. No app integration, default activation, Gradle task, implicit download, model weights, PCM, transcript content, personal identities, or device access. No-argument scripts print usage; explicit run only. Use a disposable working directory or copy this tree to scratch before running, preserving measured snapshots.

* `asr/`: pinned NVIDIA NeMo-Speech.cpp v0.3.1 Q8 multilingual ASR, genuine partials on four public clips plus zero, comparison against current Tiny endpoint and prior Korean Zipformer evidence. Quantization inventory analyzes actual pinned Q8 header only, **no Q4/Q5 inference claims**. See KNOWLEDGE and QUANTIZATION_KNOWLEDGE. Native runtime Apache-2.0; model OpenMDW1.1.
* `ami/`: pinned official NVIDIA Nemotron-3-Diarization Q8 activity probabilities on two real public meeting spans, manual AMI CC BY4.0 word-time proxy compared against phase-only. Not standard DER, personal identity or waveform separation. See KNOWLEDGE. Companion phase results included for exact comparison.

Explicit ASR reproduction: obtain native archive at https://github.com/NVIDIA/NeMo-Speech.cpp/releases/tag/v0.3.1 and manually verify SHA in KNOWLEDGE. Extract in /tmp/wk-nemo-asr. Get official Q8 artifact at exact pinned revision ea30d66debe3740a08b573244286791d423d6b3e, verify SHA, save as /tmp/wk-nemo-asr/model.gguf. Acquire public rows through dataset viewer https://datasets-server.huggingface.co/rows?dataset=Bingsu%2Fzeroth-korean&config=default&split=test&offset=81&length=1 (vary row 81/216), and https://datasets-server.huggingface.co/rows?dataset=thetaone-ai%2FHiKE&config=default&split=test&offset=110&length=1 (vary row110/116). See pinned aggregate metadata for dataset identifiers and exact hashes. Save returned audio under ko81.audio, ko216.audio, hike110.audio, hike116.audio; companion JSON with dataset,row,reference text from the same public row, held only in local scratch. Do not include text or audio in published results. Tiny baseline uses pinned official multilingual tiny at /tmp/wk-adaptive-prefix/ggml-tiny.bin, pywhispercpp1.5.1. All outputs here are sanitized aggregates; prior snapshots had per-event text available only in private validation.

```
cd asr
OMP_NUM_THREADS=2 OPENBLAS_NUM_THREADS=1 taskset -c 0-1 python asr_stream.py --run
OMP_NUM_THREADS=2 OPENBLAS_NUM_THREADS=1 taskset -c 0-1 python asr_stream.py --run 6
OMP_NUM_THREADS=4 OPENBLAS_NUM_THREADS=1 taskset -c 0-3 python timed_check.py --run 6
OMP_NUM_THREADS=2 OPENBLAS_NUM_THREADS=1 taskset -c 0-1 python tiny_baseline.py --run
python quantization_inventory.py --run /tmp/wk-nemo-asr/model.gguf
python -m unittest test_results test_quantization_inventory
```

Explicit AMI reproduction: see ami/KNOWLEDGE; manually fetch exact annotation ZIP https://groups.inf.ed.ac.uk/ami/AMICorpusAnnotations/ami_public_manual_1.6.2.zip into cache/manual.zip, verify hash; `python fetch.py --run` explicitly fetches only public PCM ranges and stores locally in cache. Native model artifact https://huggingface.co/nvidia/Nemotron-3-Diarization/resolve/52a432672732425e4c19765b9fec9b5810e6f4ba/Nemotron-3-Diarization.q8_0.gguf, save at /tmp/nemotron-cpu/nemotron-q8.gguf and verify documented hash; extract exact CPU archive alongside.
```
cd ami
python score.py --run
OMP_NUM_THREADS=4 OPENBLAS_NUM_THREADS=1 taskset -c 0-3 python evaluate.py --run
python -m unittest test_evaluate
```
No physical Android benchmark or production release implied.
