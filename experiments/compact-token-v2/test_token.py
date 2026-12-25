import hashlib
import numpy as np
from compact_token_v2 import pack,encode,decode,PROJECTION,CompactSearch
q=(np.arange(288,dtype=np.float32).reshape(24,12)/30,np.arange(96,dtype=np.float32).reshape(8,12)/20)
b=pack(q);t=encode(b);assert len(t)==46 and t.startswith('=2.')
assert np.array_equal(b,decode(t))
for s in ['=1.'+t[3:],t[:-1],t+'=',t[:-1]+'!', '=2.'+'A'*42+'B']:
 try:decode(s)
 except ValueError:pass
 else:raise AssertionError(s)
assert np.array_equal(pack(q),pack(q))
class Ref:
 cp=np.array([44032,44033,44034]);labels=['가','각','갂']
 ref=[np.stack([np.ones((24,12))*k for k in [-1,1,0]]),np.stack([np.ones((8,12))*k for k in [-1,1,0]])]
idx=CompactSearch(Ref(),'a'*64)
result=idx.candidates(idx.tokens[1],'a'*64,2)
assert result['recognized'] is False and result['status']=='REVIEW_ONLY'
assert result['candidates'][0]['text']=='각' and result['candidates'][0]['distance']==0
assert [x['distance'] for x in result['candidates']]==sorted(x['distance'] for x in result['candidates'])
try:idx.candidates(idx.tokens[1],'b'*64)
except ValueError:pass
else:raise AssertionError('cross-index token accepted')
print('token codec, ranked candidates, index binding PASS',hashlib.sha256(PROJECTION.tobytes()).hexdigest())
