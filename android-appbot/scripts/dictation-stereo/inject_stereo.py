#!/usr/bin/env python3
"""Play two-channel noise into one disposable emulator's microphone until killed. Channel levels swap every 3 s:
first louder, second louder, equal. The two channels are independent noise. No argument: offline self-check."""
import argparse, array, pathlib, random, sys, time

PHASES = ((8000, 2000), (2000, 8000), (5000, 5000))


def packet(phase, rng):
    """20 ms of interleaved 16 kHz stereo PCM16."""
    first, second = PHASES[phase]
    out = array.array("h")
    for _ in range(320):
        out.append(int(rng.uniform(-first, first)))
        out.append(int(rng.uniform(-second, second)))
    return out.tobytes()


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--serial", required=True)
    p.add_argument("--discovery", type=pathlib.Path, required=True)
    a = p.parse_args()
    sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / "dictation-real-guide-e2e"))
    import inject_public_mic as mic
    channel, stub, meta = mic.get_client(a.discovery, a.serial)
    fmt = mic.AudioFormat(samplingRate=16000, channels=mic.AudioFormat.Stereo, format=mic.AudioFormat.AUD_FMT_S16,
                          mode=mic.AudioFormat.MODE_UNSPECIFIED)
    rng = random.Random(5)

    begun = time.monotonic()

    def stream():
        start, epoch = time.monotonic(), time.time_ns() // 1000
        for n in range(300):  # 6 s per stream: a call made before any recorder is open must not block for long
            delay = start + n * 0.02 - time.monotonic()
            if delay > 0:
                time.sleep(delay)
            phase = int((start - begun + n * 0.02) // 3) % 3
            yield mic.AudioPacket(format=fmt, timestamp=epoch + n * 20000, audio=packet(phase, rng))

    with channel:
        while True:
            try:
                stub.injectAudio(stream(), metadata=meta, timeout=15)
                print("stream accepted", flush=True)
            except mic.grpc.RpcError as e:
                print("stream failed", e.code().name, flush=True)
                time.sleep(1)


if __name__ == "__main__":
    if len(sys.argv) == 1:
        data = packet(0, random.Random(1))
        assert len(data) == 1280
        print("self-check ok")
        sys.exit(0)
    main()
