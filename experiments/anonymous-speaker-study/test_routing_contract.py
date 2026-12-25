import unittest
from dataclasses import replace
from routing_contract import Chunk, SessionRouter, State


class ContractTests(unittest.TestCase):
    def setUp(self):
        self.router = SessionRouter("session-a")
        self.router.register("session-a", 7)
        self.router.register("session-a", 8)

    def chunk(self, token="a", start=0, end=200, **kwargs):
        defaults = dict(session="session-a", chunk_id=token, revision=0,
                        start_ms=start, end_ms=end, text="예시", state=State.CONFIDENT,
                        group=7)
        return Chunk(**(defaults | kwargs))

    def test_aba(self):
        for c in (self.chunk("a1", 0, 200), self.chunk("b", 200, 400, group=8),
                  self.chunk("a2", 400, 600)):
            self.router.ingest(c)
        self.assertEqual(["화자 1", "화자 2", "화자 1"],
                         [c.line for c in self.router.timeline()])
        self.assertFalse(self.router.hard_exclude_enabled)

    def test_uncertain_overlap_unknown(self):
        for i, extra in enumerate((dict(state=State.UNCERTAIN),
                                  dict(state=State.OVERLAP),
                                  dict(group=99), dict(group=None))):
            c = self.chunk(str(i), i * 200, (i+1)*200, **extra)
            r = self.router.ingest(c)
            self.assertEqual((c, "익명", True), (r.chunk, r.line, r.review))
        self.assertEqual(4, len(self.router.timeline()))

    def test_parallel(self):
        a = self.chunk("a", 0, 1000)
        b = self.chunk("b", 200, 1200, group=8)
        overlap = self.chunk("mixed", 300, 500, state=State.OVERLAP, text="=AA")
        for c in (b, overlap, a):
            self.router.ingest(c)
        self.assertEqual([a,b,overlap], [r.chunk for r in self.router.timeline()])
        self.assertEqual("익명", self.router.timeline()[-1].line)

    def test_revision_no_lost_history(self):
        partial = self.chunk(state=State.UNCERTAIN, text="=AA")
        revised = replace(partial, revision=1, state=State.CONFIDENT, text="문장", final=True)
        for c in (partial, revised):
            self.router.ingest(c)
        self.assertEqual([partial, revised], [r.chunk for r in self.router.history("a")])
        self.assertEqual([revised], [r.chunk for r in self.router.timeline()])
        self.assertEqual(self.router.ingest(partial).chunk, partial)
        with self.assertRaises(ValueError):
            self.router.ingest(replace(revised, revision=2))
        with self.assertRaises(ValueError):
            self.router.ingest(replace(revised, text="충돌"))

    def test_interval_immutable(self):
        c = self.chunk()
        self.router.ingest(c)
        with self.assertRaises(ValueError):
            self.router.ingest(replace(c, revision=1, start_ms=5))
        self.assertEqual(self.router.timeline()[0].chunk, c)

    def test_session_isolation(self):
        c = self.chunk()
        self.router.ingest(c)
        with self.assertRaises(ValueError):
            self.router.ingest(replace(c, session="session-b"))
        self.router.close()
        with self.assertRaises(ValueError):
            self.router.ingest(c)
        with self.assertRaises(ValueError):
            self.router.timeline()
        other = SessionRouter("session-b")
        self.assertEqual("익명", other.ingest(replace(c, session="session-b")).line)
        self.assertEqual("화자 1", other.register("session-b", 8))
        with self.assertRaises(ValueError):
            other.register("session-a", 7)

    def test_stale_and_invalid(self):
        c = self.chunk(revision=2)
        self.router.ingest(c)
        for invalid in (replace(c, revision=1), replace(c, revision=3, end_ms=-1),
                        replace(c, chunk_id="!", revision=3), replace(c, revision=True),
                        replace(c, group=True), replace(c, state="unknown")):
            with self.assertRaises(ValueError):
                self.router.ingest(invalid)
        self.assertEqual(len(self.router.timeline()),1)


if __name__ == "__main__":
    unittest.main()
