"""Explicit runner acquisition only; no args verifies pins without network."""
import argparse,sys,subprocess
from pathlib import Path
from evaluate import PINS,REV,check
def main():
 p=argparse.ArgumentParser();p.add_argument('--output',required=True,type=Path);a=p.parse_args()
 a.output.mkdir(parents=True,exist_ok=False)
 for name,pin in PINS.items():
  dst=a.output/name
  subprocess.run(['curl','--fail','--location','--proto','=https','--max-time','180','--retry','1','--max-filesize',str(pin[0]),'--output',str(dst),
    'https://huggingface.co/k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16/resolve/'+REV+'/'+name],check=True,timeout=380)
  check(dst,pin)
if __name__=='__main__':
 if len(sys.argv)==1:
  assert len(PINS)==4 and sum(n for n,_ in PINS.values())==140919603
  assert all(len(h)==64 for _,h in PINS.values());print('pin inventory PASS')
 else:main()
