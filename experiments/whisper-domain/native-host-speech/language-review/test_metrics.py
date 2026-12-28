"""Asset-free aggregate evidence checks, not a fresh native inference run."""
import hashlib,json,unittest
from collections import defaultdict
from pathlib import Path

class Test(unittest.TestCase):
    def test_matched_controls(self):
        p=Path(__file__).with_name("language-metrics.json")
        self.assertEqual(hashlib.sha256(p.read_bytes()).hexdigest(),"2a4c45f7bbece0efc68848343cd3e33193a27db88a7e0e8aebebf67d71d4a32a")
        report=json.loads(p.read_text())
        self.assertEqual(report["status"],"complete")
        rows=report["rows"]
        self.assertEqual(len(rows),30)
        self.assertEqual(sum(r["is_prior_baseline"] for r in rows),9)
        self.assertEqual(sum(r["endpoints"] for r in rows),36)
        self.assertEqual(sum(r["empty_spans"] for r in rows),0)
        groups=defaultdict(list)
        for r in rows:
            groups[(r["name"],r["rate"])].append(r)
            self.assertEqual(r["spans"],r["endpoints"])
            self.assertGreaterEqual(r["host_ms"],r["native_ms"])
            self.assertAlmostEqual(r["rtf"],r["host_ms"]/1000/(r["input_samples"]/16000))
        self.assertEqual(len(groups),10)
        for group in groups.values():
            self.assertEqual({r["mode"] for r in group},{"ko","en","auto"})
            self.assertEqual(len(group),3)
            self.assertEqual(len({(r["input_sha256"],r["input_samples"],r["endpoints"],r["decoded_samples"]) for r in group}),1)
        holdout={r["mode"]:r for r in groups["fosdem-holdout-same-talk",1]}
        self.assertEqual([holdout[m]["errors"] for m in ("ko","en","auto")],[41,3,3])
        self.assertTrue(all(r["ref"]==43 for r in holdout.values()))
        for rate,expected in [(1,5),(1.5,9),(2,14)]:
            for mode in ("ko","auto"):
                self.assertEqual(sum(r["errors"] for r in rows if r["metric"]=="CER" and r["rate"]==rate and r["mode"]==mode),expected)

if __name__=="__main__":
    unittest.main()
