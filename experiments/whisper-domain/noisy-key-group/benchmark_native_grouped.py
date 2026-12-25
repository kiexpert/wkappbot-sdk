"""Private host-only numeric fixture timing. No real audio or device claims."""
import json
import pathlib
import platform
import random
import statistics
import subprocess
import tempfile
import time
from grouped_review import ObservedView, candidate_links
from test_native_grouped import compile_fixture, expected, hx, payload, run_mode

MASK = (1 << 256) - 1


def panel(size):
    rng = random.Random(854128 + size)
    bank = list(dict.fromkeys(rng.getrandbits(256) for _ in range(size)))
    assert len(bank) == size
    queries = []
    for i in range(36):
        q = bank[i % size]
        views = []
        for _ in range(1 + i % 3):
            flip = sum(1 << bit for bit in rng.sample(range(256), 51))
            known = [MASK, rng.getrandbits(256), (1 << 64) - 1][(i // 3) % 3]
            views.append(ObservedView(hx(q ^ flip), hx(known)))
        queries.append(("sum" if i % 2 else "majority", 5, views))
    return [hx(n) for n in bank], queries


def summary(values):
    values = sorted(values)
    return [statistics.median(values), values[(len(values)-1)*95//100]]


def run():
    result = {"scope": "synthetic host only; keys not speech; no device or ASR claims",
              "host": platform.machine(), "python": platform.python_version(),
              "compiler": subprocess.check_output(["g++", "--version"], text=True).splitlines()[0],
              "native_build": "-std=c++17 -O3 -march=native",
              "units": "microseconds p50/p95; C++ warm includes query preparation and result allocation; cold includes key inventory copy+sort; cold hex also parses all hex keys and formats result hex; process wall includes startup+text I/O, not per-lookup latency",
              "sizes": {}}
    with tempfile.TemporaryDirectory() as td:
        binary = pathlib.Path(td) / "native"
        compile_fixture(binary, ["-march=native"])
        for size in (8, 64, 128, 4320):
            keys, queries = panel(size)
            data = payload(keys, queries)
            want = expected(keys, queries)
            assert run_mode(binary, "run", data) == want
            assert run_mode(binary, "baseline", data) == want
            numeric = [float(v) for v in run_mode(binary, "bench", data).split()]
            py = []
            for _ in range(3):
                for method, k, views in queries:
                    t = time.perf_counter_ns()
                    links = candidate_links(keys, "fixture", views, shortlist=k, method=method)
                    py.append((time.perf_counter_ns()-t)/1000)
                    assert links
            wall=[]
            for _ in range(5):
                t=time.perf_counter_ns()
                assert run_mode(binary,"run", data)==want
                wall.append((time.perf_counter_ns()-t)/1000)
            result["sizes"][str(size)] = {
                "queries": len(queries), "native_repeats": 8, "python_repeats": 3,
                "native_warm": numeric[0:2], "native_fullsort_warm": numeric[2:4],
                "native_cold_binary": numeric[4:6], "native_cold_hex": numeric[6:8],
                "python_current": summary(py), "native_process_batch": summary(wall),
                "native_checksum": int(numeric[8]),
            }
    return result


if __name__ == "__main__":
    print(json.dumps(run(), indent=2, sort_keys=True))
