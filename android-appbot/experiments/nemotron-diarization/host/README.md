# Host-only Nemotron diarization experiment (not product code)

These files reproduce independent CPU experiments of NVIDIA NeMo-Speech.cpp v0.3.1 with the official Nemotron-3-Diarization Q8 GGUF. No normal SDK build, APK, Gradle, runtime permission, network operation, or device state is modified. The model provides anonymous 10ms speaker-slot probabilities, not speech waveforms, transcription, or personal identities. See [KNOWLEDGE.md](KNOWLEDGE.md) for exact results, license and competitor feature comparisons, source links, and Fold5/Android limitations.

All Python entry points are deliberately inert with no arguments: print usage and return 0 without importing numerical dependencies, reading inputs, downloading data, or executing native inference. Explicit execution needs Python with numpy, scipy, ffmpeg, a compatible Linux x86_64 CPU (not Android), and inputs in an isolated manual test directory. The scripts do **not** download any runtime/model/audio themselves. Acquire from the documented public URLs only if needed, validate exact hashes before execution, and do not copy model/audio into this repository. See KNOWLEDGE.md and the result snapshots for the runtime/model and clip hashes.

Explicit manual reproduction:

1. Place verified NVIDIA model `nemotron-q8.gguf` and extract verified `nemo-speech-0.3.1-linux-x86_64-cpu/` archive in `/tmp/nemotron-cpu`; acquire public dataset Bingsu/zeroth-korean test rows 44,124,225,310,21,99,188,404 from the Hugging Face dataset viewer API (`https://datasets-server.huggingface.co/rows?dataset=Bingsu%2Fzeroth-korean&config=default&split=test&offset=44&length=1`, vary offset). Only use the returned public audio URL, save as `r<row>.flac`, and verify each file against recorded SHA256 in `extended_results.json`. No user audio. Do not redistribute raw recordings.
2. Run from a scratch output directory so the checked-in measured snapshots remain unchanged:

       export SCRIPT_DIR=/absolute/path/to/android-appbot/experiments/nemotron-diarization/host
       cd /tmp/nemotron-cpu
       OMP_NUM_THREADS=4 OPENBLAS_NUM_THREADS=1 python "$SCRIPT_DIR/benchmark.py" --run default
       OMP_NUM_THREADS=4 OPENBLAS_NUM_THREADS=1 python "$SCRIPT_DIR/benchmark.py" --run mid
       OMP_NUM_THREADS=4 OPENBLAS_NUM_THREADS=1 python "$SCRIPT_DIR/benchmark.py" --run ultra
       OMP_NUM_THREADS=4 OPENBLAS_NUM_THREADS=1 python "$SCRIPT_DIR/extended.py" --run

   Original host tests additionally restricted CPU affinity to four permitted CPU cores with taskset. Fresh timings depend on CPU, load and memory; these examples do not claim physical Fold5 speed.
3. From any working directory, the fixture/scoring/snapshot validation tests run explicitly, without model/audio:

       python "$SCRIPT_DIR/test_results.py" --run
       python "$SCRIPT_DIR/test_extended.py" --run

The checked-in JSON files are aggregate data from the exact prior host runs. The script changes here only add explicit invocation guards; no new model run or accuracy claim is implied. No raw audio, embeddings, transcript, credentials, or user-specific results are included. Do not add these files to production build targets.
