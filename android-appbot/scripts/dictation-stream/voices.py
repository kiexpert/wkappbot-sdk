#!/usr/bin/env python3
"""Table rows of one synthetic voice and form, written as 16 kHz mono wavs on the runner. The second voice is Supertonic 3
through sherpa-onnx. Its model licence: OpenRAIL-M (Supertone/supertonic-3; use restrictions, commercial use allowed). Fetched at job time pinned by
revision and digest; neither the model nor any audio is committed or uploaded. No arguments: offline self-check.
Usage: voices.py VOICE FORM MODELDIR ROWS.json OUTDIR   (VOICE: espeak or supertonic; FORM: bare, twice or carrier)"""
import hashlib, json, pathlib, subprocess, sys, time, urllib.request, wave

REPO = "https://huggingface.co/csukuangfj2/sherpa-onnx-supertonic-3-tts-int8-2026-05-11/resolve/cca5a0e6c96e1d2c720986bf7e75fcc81dee3ae4/"
FILES = {
    "duration_predictor.int8.onnx": "c3eb91414d5ff8a7a239b7fe9e34e7e2bf8a8140d8375ffb14718b1c639325db",
    "text_encoder.int8.onnx": "c7befd5ea8c3119769e8a6c1486c4edc6a3bc8365c67621c881bbb774b9902ff",
    "vector_estimator.int8.onnx": "20cd86fa5c6effedfda0e7cffe5b0569ca401c440a0c3a1d72bf39286c0db3fd",
    "vocoder.int8.onnx": "e923d60f53f95eb1ce235f1dc33ec56d9c057823c96fa6f8acf98f32b0da6152",
    "tts.json": "42078d3aef1cd43ab43021f3c54f47d2d75ceb4e75f627f118890128b06a0d09",
    "unicode_indexer.bin": "8402ca48e5189a8950138580b0fff64db6f072f24ac07cd54ba8b2fbb9883b30",
    "voice.bin": "67d5209b0ee8ce6c74105ffbe12fe6a7628aea3b4ba2fcb308a4a67938a93ce8",
}
FORMS = {"bare": "{0}", "twice": "{0}. {0}.", "carrier": "이 글자는 {0} 입니다"}


def fetch(directory):
    directory.mkdir(parents=True, exist_ok=True)
    for name, digest in FILES.items():
        path = directory / name
        for attempt in range(6):
            if path.exists() and hashlib.sha256(path.read_bytes()).hexdigest() == digest:
                break
            try:
                urllib.request.urlretrieve(REPO + name, path)
            except OSError:
                time.sleep(20 * (attempt + 1))
        if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            raise SystemExit(f"digest mismatch: {name}")


def resample(data, source):
    return subprocess.run(["ffmpeg", "-nostdin", "-v", "error", *source, "-i", "pipe:0", "-ac", "1", "-ar", "16000",
                           "-f", "s16le", "pipe:1"], input=data, stdout=subprocess.PIPE, check=True).stdout


def espeak():
    """The same command the injector uses for its own rows."""
    return lambda text: resample(subprocess.check_output(["espeak-ng", "--stdout", "-v", "ko", "-s", "150", text]), [])


def supertonic(model):
    import numpy
    import sherpa_onnx
    fetch(model)
    at = lambda name: str(model / name)
    tts = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(
        supertonic=sherpa_onnx.OfflineTtsSupertonicModelConfig(
            at("duration_predictor.int8.onnx"), at("text_encoder.int8.onnx"), at("vector_estimator.int8.onnx"),
            at("vocoder.int8.onnx"), at("tts.json"), at("unicode_indexer.bin"), at("voice.bin")), num_threads=2)))

    def say(text):
        config = sherpa_onnx.GenerationConfig()
        config.sid, config.num_steps, config.speed = 0, 8, 1.0
        config.extra = {"lang": "ko", "seed": "1"}
        audio = tts.generate(text, config)
        raw = numpy.asarray(audio.samples, dtype=numpy.float32).tobytes()
        return resample(raw, ["-f", "f32le", "-ar", str(audio.sample_rate), "-ac", "1"])
    return say


if __name__ == "__main__":
    if len(sys.argv) == 1:
        ok = all(len(d) == 64 for d in FILES.values()) and len({FORMS[f].format("가") for f in FORMS}) == 3
        print("RESULT " + ("1/1" if ok else "0/1"))
        sys.exit(0 if ok else 1)
    voice, form = sys.argv[1], sys.argv[2]
    model, rows, out = map(pathlib.Path, sys.argv[3:6])
    say = {"espeak": espeak, "supertonic": lambda: supertonic(model)}[voice]()
    out.mkdir(parents=True, exist_ok=True)
    rows = json.loads(rows.read_text(encoding="utf-8"))
    for row in rows:
        with wave.open(str(out / f"{row['id']}.wav"), "wb") as f:
            f.setnchannels(1)
            f.setsampwidth(2)
            f.setframerate(16000)
            f.writeframes(say(FORMS[form].format(row["text"])))
    print(f"synthesized {len(rows)} rows: {voice}, {form}")
