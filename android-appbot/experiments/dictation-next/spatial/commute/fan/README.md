# Fan noise and real whisper test, 2026-12-24

Separate host experiment only. App release source 1162a20cabfb94ece714b5e2f60f88a5ef0cfcc0 (r1287), pinned whisper.cpp 96ec4d9823e9d0211944172da35f9f29134af990, VAD SHA256 recorded in aggregate.json. Native streaming VAD: 512-sample recurrent windows, one thread, no GPU; held Boolean across 320-sample frames at 0.5; 10 lead/5 voiced/32 quiet/5 tail/900 max frames. Independent prefix noise profile; not a handset or transcript accuracy test.

Public inputs, no audio included in the source archive:
- https://commons.wikimedia.org/wiki/File:AT%26T_copper_fan_small_box.ogg CC0, Ranch9613, actual box fan; SHA256 58110cf52a407132d732cdb48d6cc99352c2d9128c5d39496b17dc088331020d.
- https://commons.wikimedia.org/wiki/File:Ventilador_de_estudio.ogg small studio fan by Hippocampuz, CC BY-SA 4.0 https://creativecommons.org/licenses/by-sa/4.0/; SHA256 ee0c47862713f722634be55e88320522368afeb359af70370b1d31b2fb5e7878.
- https://huggingface.co/datasets/hey-lemon/streaming-dictation-asr, recordings/test 93 and 95, public English whispers; CC BY 4.0, SHA256 9b39abc5ad31a6c66ccaa53d8f6e9e43872309f948ddc8619b340826061c7bcc and a693eb259a67122c9f9bceeffd818db61cddf4b69eee46079df10d8070040275.
- https://huggingface.co/ggml-org/whisper-vad/resolve/9ffd54a1e1ee413ddf265af9913beaf518d1639b/ggml-silero-v6.2.0.bin

16 real-recording synthetic mixtures, -10/-5/0/+5 dB, 2 fan-only 4 lengths, 2 clean controls. Noise is looped with crossfade, normalized to common RMS. At 0 dB, fan 0 whisper 95 broad clip coverage increased 24.89% to 92.66%; same fan whisper 93 46.57% to 13.11%; fan 1 whisper 93 0 to 3.08%, whisper 95 4.11% to 3.14%. Zero speech endpoints for four fan-only controls on either path. Preserve VAD boundary and do not enable the experiment by default: inconsistent across clips. No ASR/transcript accuracy measurement. Production unclassified acoustic shorthand is not speech. No private audio or device changes.

Run from this directory with above assets, FFmpeg, numpy, scipy and built pinned whisper.cpp shared libs at whispercpp/build/bin. `LD_LIBRARY_PATH=$PWD/whispercpp/build/bin python fan_vad_test.py --run` (in a scratch copy).
