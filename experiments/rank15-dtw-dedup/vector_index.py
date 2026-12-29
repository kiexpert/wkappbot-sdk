"""Opt-in exact sampled24 index; all original observation rows are retained."""
from collections import OrderedDict
import threading
try:
    import numpy as np
except ImportError as error:
    # Run as a script without an optional module: skip. Imported, or anything else missing: fail.
    if __name__ != '__main__' or error.name not in ('numpy',):
        raise
    print('SKIP: missing module', error.name)
    raise SystemExit(0)

class VectorIndex:
    def __init__(self, scorer, references, query_cache_bytes=0):
        refs=np.asarray(references)
        if refs.dtype!=np.uint16 or refs.ndim!=2 or refs.shape[1]!=24 or np.any(refs>32767):
            raise ValueError('expected uint16 references (N,24) within 15-bit domain')
        if not isinstance(query_cache_bytes,int) or not 0<=query_cache_bytes<=64*1024*1024:
            raise ValueError('query cache ceiling must be integer 0..64 MiB')
        self.scorer=scorer
        refs=np.ascontiguousarray(refs)
        # Compare entire fixed-size byte strings, not truncated hashes.
        # Sorting unique vectors does not change original row correspondence.
        keys=refs.view(np.dtype((np.void,48))).reshape(-1)
        _, first, inverse=np.unique(keys,return_index=True,return_inverse=True)
        self.unique=np.array(refs[first],copy=True,order='C')
        self.inverse=np.asarray(inverse,dtype=np.intp).reshape(-1)
        self.unique.flags.writeable=self.inverse.flags.writeable=False
        self.rows=len(refs)
        self.limit=query_cache_bytes
        self.cache=OrderedDict()
        self.cache_bytes=0
        self.hits=0
        self.misses=0
        self.lock=threading.Lock()

    def dtw24_batch(self, query):
        """Return exact distances in original reference order; empty bank allowed."""
        q=np.asarray(query)
        if q.dtype!=np.uint16 or q.shape!=(24,) or np.any(q>32767):
            raise ValueError('expected uint16 query (24,) within 15-bit domain')
        q=np.array(q,dtype=np.uint16,order='C',copy=True)
        key=q.tobytes()
        if self.limit:
            with self.lock:
                cached=self.cache.get(key)
                if cached is not None:
                    self.cache.move_to_end(key)
                    self.hits+=1
                else:self.misses+=1
            if cached is not None:return cached[self.inverse]
        d=self.scorer.dtw24_batch(q,self.unique) if len(self.unique) else np.empty(0,np.int32)
        if d.dtype!=np.int32 or d.shape!=(len(self.unique),):
            raise RuntimeError('incompatible exact scorer result')
        if self.limit:
            # Charge payload + byte key + bounded conservative metadata allowance.
            cost=d.nbytes+len(key)+256
            if cost<=self.limit:
                copy=np.array(d,copy=True)
                copy.flags.writeable=False
                with self.lock:
                    if key not in self.cache:
                        while self.cache and self.cache_bytes+cost>self.limit:
                            oldkey,old=self.cache.popitem(last=False)
                            self.cache_bytes-=old.nbytes+len(oldkey)+256
                        self.cache[key]=copy
                        self.cache_bytes+=cost
        # Advanced indexing returns new output: caller cannot mutate cached array.
        return d[self.inverse]

    def clear_cache(self):
        with self.lock:
            self.cache.clear()
            self.cache_bytes=0

    @property
    def index_bytes(self):
        return self.unique.nbytes+self.inverse.nbytes
