"""Explicit opt-in SIMD scorer, preserving the existing Python validation."""
import ctypes as C
import pathlib
import sys
sys.path.insert(0,str(pathlib.Path(__file__).resolve().parent.parent/'rank15-dtw-native'))
from native_batch import NativeBatch

class SimdBatch(NativeBatch):
    def __init__(self, library, force_scalar=False):
        super().__init__(library)
        self._native=self.lib.wk_dtw24_simd_batch
        self._native.argtypes=self.call.argtypes+[C.c_int]
        self._native.restype=C.c_int
        self.lib.wk_dtw24_has_avx2.argtypes=[]
        self.lib.wk_dtw24_has_avx2.restype=C.c_int
        self.has_avx2=bool(self.lib.wk_dtw24_has_avx2())
        self.force_scalar=bool(force_scalar)
        self.call=self._invoke
    def _invoke(self,q,refs,count,out):
        return self._native(q,refs,count,out,int(self.force_scalar))
