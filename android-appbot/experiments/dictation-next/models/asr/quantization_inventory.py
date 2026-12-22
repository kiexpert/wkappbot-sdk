"""Read-only inventory of pinned NVIDIA model. Estimate layout, not measured Q4/Q5."""
import collections, hashlib, json, math, struct, sys
from pathlib import Path
PIN='3fc991d3badad7277c11030a7519832cddaf2057aafed6d4b25147e953a070b1'

def analyze(path):
    with path.open('rb') as f:
        assert hashlib.file_digest(f,'sha256').hexdigest()==PIN
        f.seek(0)
        def unpack(fmt): return struct.unpack('<'+fmt,f.read(struct.calcsize('<'+fmt)))[0]
        def string(): return f.read(unpack('Q'))
        def value(t):
            if t==8:return string()
            if t==9:
                subtype=unpack('I'); n=unpack('Q')
                return [value(subtype) for _ in range(n)]
            return unpack({0:'B',1:'b',2:'H',3:'h',4:'I',5:'i',6:'f',7:'?',10:'Q',11:'q',12:'d'}[t])
        assert f.read(4)==b'GGUF' and unpack('I')==3
        nt,nk=unpack('Q'),unpack('Q')
        meta={}
        for _ in range(nk):
            k=string();meta[k]=value(unpack('I'))
        alignment=meta.get(b'general.alignment',32)
        def align(n): return ((n+alignment-1)//alignment)*alignment
        count=collections.Counter();elements=collections.Counter()
        n_eligible=n_fallback=0;candidate_counts=collections.Counter();bytesums=collections.Counter()
        for _ in range(nt):
            name=string()
            dims=[unpack('Q') for _ in range(unpack('I'))]
            t,offset=unpack('I'),unpack('Q'); n=math.prod(dims)
            count[t]+=1;elements[t]+=n
            size=n*{0:4,1:2,8:0}[t] if t!=8 else n//32*34
            bytesums['Q8_observed_layout']+=align(size)
            if t==8:
                if dims[0]%256==0:
                    n_eligible+=n;candidate_counts['eligible']+=1
                    b4,b5=n//256*144,n//256*176
                else:
                    n_fallback+=n;candidate_counts['F16_fallback']+=1
                    b4=b5=n*2
            else:b4=b5=size
            bytesums['Q4_estimated_layout']+=align(b4)
            bytesums['Q5_estimated_layout']+=align(b5)
        header=f.tell()
        totals={k:align(header)+v for k,v in bytesums.items()}
        return dict(input_sha256=PIN,source_size=path.stat().st_size,total_tensors=nt,metadata_items=nk,header_bytes=header,alignment=alignment,tensor_counts=dict(count),elements_by_type=dict(elements),q8_eligible_elements=n_eligible,q8_fallback_elements=n_fallback,candidate_counts=dict(candidate_counts),estimated_file_bytes=totals,estimated_weight_file_reduction={k:1-v/path.stat().st_size for k,v in totals.items() if 'estimated' in k},note='conditional layout projection only; preserves existing non-Q8 tensor formats, F16 fallback for Q8 tensors not divisible by 256; does not emit a model or measure RSS/accuracy/latency')
if __name__=='__main__':
    if len(sys.argv)!=3 or sys.argv[1]!='--run':
        print('usage: python quantization_inventory.py --run /path/to/pinned/model.gguf');raise SystemExit(0 if len(sys.argv)==1 else 2)
    print(json.dumps(analyze(Path(sys.argv[2])),indent=2))
