"""Explicit opt-in nearest-only Rank15 candidate filter. No implicit native loading."""
import ctypes as C
import pathlib
import numpy as np

P16 = np.ctypeslib.ndpointer(dtype=np.uint16, flags='C_CONTIGUOUS')
P32 = np.ctypeslib.ndpointer(dtype=np.int32, flags='C_CONTIGUOUS')

class BoundSearch:
    def __init__(self, library, scorer, refs):
        # scorer is an existing NativeBatch or equivalent dtw24_batch provider.
        self.lib = C.CDLL(str(pathlib.Path(library).resolve(strict=True)))
        self.scorer = scorer
        r = np.asarray(refs)
        if r.dtype != np.uint16 or r.ndim != 2 or r.shape[1] != 24 or np.any(r > 32767):
            raise ValueError('expected uint16 refs (M,24) in 15-bit domain')
        # A frozen private snapshot prevents stale precomputed envelopes.
        self.refs = np.array(r, dtype=np.uint16, copy=True, order='C')
        self.refs.flags.writeable = False
        self.lib.rank15_bounds.argtypes = [P16, P16, C.c_size_t, P32, P32]
        self.lib.rank15_bounds.restype = C.c_int
        self.lib.rank15_envelopes.argtypes = [P16, C.c_size_t, P16, P16]
        self.lib.rank15_envelopes.restype = C.c_int
        self.lib.rank15_envelope_bounds.argtypes = [P16, P16, P16, P16, C.c_size_t, P32, P32]
        self.lib.rank15_envelope_bounds.restype = C.c_int
        self.a = np.empty_like(self.refs)
        self.o = np.empty_like(self.refs)
        if len(self.refs) and self.lib.rank15_envelopes(self.refs, len(self.refs), self.a, self.o):
            raise RuntimeError('native envelope construction failed')
        self.a.flags.writeable = self.o.flags.writeable = False

    def nearest(self, query, method='full'):
        """Exact (minimum, all tied original row indices, actual scored rows).
        Existing scoring remains default. Explicit method strong/envelope selects filtering.
        """
        q = np.asarray(query)
        if q.dtype != np.uint16 or q.shape != (24,) or np.any(q > 32767):
            raise ValueError('expected uint16 query (24,) in 15-bit domain')
        if method not in ('full', 'strong', 'envelope'):
            raise ValueError('unknown nearest method')
        n = len(self.refs)
        if not n:
            return None, np.empty(0, dtype=np.int64), 0
        q = np.ascontiguousarray(q)
        if method == 'full':
            rows = np.arange(n)
        else:
            lb, ub = np.empty(n, np.int32), np.empty(n, np.int32)
            if method == 'strong':
                rc = self.lib.rank15_bounds(q, self.refs, n, lb, ub)
            else:
                rc = self.lib.rank15_envelope_bounds(q, self.refs, self.a, self.o, n, lb, ub)
            if rc:
                raise RuntimeError('native bounds failed')
            # Equality retained: all tied minimum indices must survive.
            rows = np.flatnonzero(lb <= int(ub.min()))
        distances = self.scorer.dtw24_batch(q, self.refs[rows])
        value = int(distances.min())
        return value, rows[distances == value], len(rows)
