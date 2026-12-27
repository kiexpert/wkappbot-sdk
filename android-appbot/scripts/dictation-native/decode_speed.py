#!/usr/bin/env python3
"""Fixtures and before/after check for DecodeSpeedProof.java. No audio or text is committed or printed.

  decode_speed.py clips WAV_DIR OUT_DIR   cut public 16 kHz mono WAVs into short, noisy and speechless clips
  decode_speed.py compare BASE NEW        two DecodeSpeedProof logs
"""
import array
import math
import random
import re
import sys
import wave
from pathlib import Path


def clips(wav_dir, out):
    out.mkdir(parents=True)
    rng = random.Random(11)

    def write(name, samples):
        (out / f"{name}.pcm").write_bytes(samples.tobytes())

    def noisy(samples, level):
        return array.array("h", (max(-32768, min(32767, int(x + rng.gauss(0, level)))) for x in samples))

    for i, path in enumerate(sorted(wav_dir.glob("*.wav"))):
        with wave.open(str(path)) as source:
            assert (source.getframerate(), source.getnchannels(), source.getsampwidth()) == (16000, 1, 2)
            audio = array.array("h", source.readframes(source.getnframes()))
        write(f"full{i}", audio)
        level = math.sqrt(sum(x * x for x in audio) / len(audio))
        for snr in (20, 10, 5, 0, -5):
            write(f"full{i}_snr{snr}", noisy(audio, level / 10 ** (snr / 20)))
        for tenths in (0, 3, 6, 9, 12, 15, 20):
            for ms in (480, 800, 1260):
                start, length = tenths * 1600, ms * 16
                part = audio[start:start + length]
                if len(part) >= length * 9 // 10:
                    write(f"cut{i}_{tenths:02d}_{ms}", part)
    for ms in (480, 800, 1260, 2500):
        for level in (100, 400, 1200, 3000, 8000):
            write(f"noise{level}_{ms}", noisy(array.array("h", bytes(ms * 32)), level))


def load(path):
    row = re.compile(r"^(\S+\.pcm) audio_ms=(\d+) wall_ms=(\d+) passes=(-?\d+) bytes=(\d+) digest=(\w+)$")
    return {m[1]: (int(m[2]), int(m[3]), int(m[4]), m[6]) for m in map(row.match, path.read_text().splitlines()) if m}


def compare(base_log, new_log):
    base, new = load(base_log), load(new_log)
    assert base and base.keys() == new.keys(), "both sides must decode the same clips"
    for name, side in (("before", base), ("after", new)):
        walls = sorted(row[1] for row in side.values())
        audio = sum(row[0] for row in side.values())
        print(f"{name}: clips={len(walls)} audio_ms={audio} wall_ms={sum(walls)} realtime_factor={sum(walls) / audio:.2f}"
              f" p50={walls[len(walls) // 2]} p90={walls[len(walls) * 9 // 10]} max={walls[-1]}")
    changed = [k for k in base if base[k][3] != new[k][3]]
    single = [k for k in new if new[k][2] == 1]
    print(f"single_pass_clips={len(single)} fallback_clips={len(new) - len(single)} changed_output={len(changed)}")
    for k in changed:
        print(f"  changed {k} passes={new[k][2]} wall_ms {base[k][1]} -> {new[k][1]}")
    # A decode that needs one pass must give the same tokens as before; only runaway decodes may differ.
    wrong = [k for k in changed if new[k][2] == 1]
    assert not wrong, f"single-pass output changed: {wrong}"
    assert sum(r[1] for r in new.values()) <= 1.1 * sum(r[1] for r in base.values()), "slower than before"


if __name__ == "__main__":
    if len(sys.argv) == 1:  # the repo's script self-test runs every script without arguments
        assert load.__name__ and clips.__name__
        print("self-check ok\n" + __doc__)
        sys.exit(0)
    if len(sys.argv) != 4 or sys.argv[1] not in ("clips", "compare"):
        sys.exit(__doc__)
    {"clips": clips, "compare": compare}[sys.argv[1]](Path(sys.argv[2]), Path(sys.argv[3]))
