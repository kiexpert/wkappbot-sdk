"""Explicit experimental native batch scorer. No DB writes; no implicit loading."""
import ctypes as C
import pathlib
import numpy as np

class NativeBatch:
    def __init__(self, library):
        self.lib=C.CDLL(str(pathlib.Path(library).resolve(strict=True)))
        self.call=self.lib.wk_dtw24_batch
        self.call.argtypes=[C.POINTER(C.c_uint16),C.POINTER(C.c_uint16),C.c_size_t,C.POINTER(C.c_int32)]
        self.call.restype=C.c_int
    def dtw24_batch(self, q, refs):
        # The caller may reuse validated bank arrays; avoid silent truncation/coercion.
        q=np.asarray(q); refs=np.asarray(refs)
        if q.dtype!=np.uint16 or refs.dtype!=np.uint16 or q.shape!=(24,) or refs.ndim!=2 or refs.shape[1]!=24:
            raise ValueError('expected uint16 q (24,) and refs (M,24)')
        if np.any(q>32767) or np.any(refs>32767):
            raise ValueError('code outside 15-bit domain')
        q=np.ascontiguousarray(q); refs=np.ascontiguousarray(refs); out=np.empty(len(refs),np.int32)
        if self.call(q.ctypes.data_as(C.POINTER(C.c_uint16)),refs.ctypes.data_as(C.POINTER(C.c_uint16)),len(refs),out.ctypes.data_as(C.POINTER(C.c_int32))):
            raise RuntimeError('native scorer failed')
        return out
