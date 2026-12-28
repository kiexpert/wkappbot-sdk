"""Asset-free differential test against current exact Python comparator."""
import pathlib
import random
import subprocess
import tempfile
import unittest
from grouped_review import ObservedView, candidate_links

HERE = pathlib.Path(__file__).resolve().parent
MASK = (1 << 256) - 1


def hx(n):
    return f"{n:064x}"


def fixture(size, count, seed=934118):
    rng = random.Random(seed + size)
    # Unique deterministic keys; preserve canonical sort even with randomized order.
    nums = list(dict.fromkeys(rng.getrandbits(256) for _ in range(size)))
    assert len(nums) == size
    keys = [hx(n) for n in nums]
    queries = []
    for i in range(count):
        v = []
        n = 1 + i % 3
        target = nums[i % size] if size else 0
        for _ in range(n):
            known = [MASK, 0, rng.getrandbits(256), (1 << 64) - 1, 1][i % 5]
            changed = target ^ rng.getrandbits(256)
            v.append(ObservedView(hx(changed), hx(known)))
        queries.append(("majority" if i % 2 else "sum", [1, 5, 32, size+1][i % 4], v))
    return keys, queries


def payload(keys, queries):
    out = [str(len(keys)), *keys, str(len(queries))]
    for method, k, views in queries:
        out.append(f"{method} {k} {len(views)}")
        out.extend(f"{view.key} {view.observed}" for view in views)
    return "\n".join(out) + "\n"


def expected(keys, queries):
    out = []
    for method, k, views in queries:
        links = candidate_links(keys, "fixture", views, shortlist=k, method=method)
        row = [str(len(links))]
        for link in links:
            row.extend((link.standard, str(link.distance_num), str(link.distance_den)))
        out.append(" ".join(row))
    return "\n".join(out) + "\n"


def compile_fixture(output, extra=()):
    subprocess.run(["g++", "-std=c++17", "-O3", "-Wall", "-Wextra", "-Werror",
                    *extra, str(HERE / "native_grouped_fixture.cpp"), "-o", str(output)], check=True)


def run_mode(binary, mode, text=""):
    return subprocess.run([str(binary), mode], input=text, text=True,
                          capture_output=True, check=True).stdout


class NativeParity(unittest.TestCase):
    def test_native_and_portable_differential(self):
        with tempfile.TemporaryDirectory() as td:
            binaries = [pathlib.Path(td) / "native", pathlib.Path(td) / "portable"]
            compile_fixture(binaries[0])
            compile_fixture(binaries[1], ["-DWK_FORCE_PORTABLE"])
            for executable in binaries:
                run_mode(executable, "selftest")
            panels = [fixture(n, 35) for n in (0, 8, 64, 65, 128, 4320)]
            # Large boundary tie and full abstention from contradictory majority.
            keys = [hx(i) for i in range(128)]
            panels.append((keys, [("sum", 1, [ObservedView(hx(0), hx(1))]),
                                  ("majority", 5, [ObservedView(hx(0), hx(1)),
                                                    ObservedView(hx(1), hx(1))])]))
            for keys, queries in panels:
                data = payload(keys, queries)
                want = expected(keys, queries)
                for executable in binaries:
                    self.assertEqual(run_mode(executable, "run", data), want)
                    self.assertEqual(run_mode(executable, "baseline", data), want)


if __name__ == "__main__":
    unittest.main()
