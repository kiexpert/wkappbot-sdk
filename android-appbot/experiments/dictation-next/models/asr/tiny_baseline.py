"""Independent actual full-utterance current multilingual Tiny baseline."""
import sys
if __name__ == '__main__':
    if not (len(sys.argv)>1 and sys.argv[1]=='--run'):
        print('Usage: python SCRIPT --run [arguments]')
        raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1] in ('--help','-h') else 2)
    del sys.argv[1]
from asr_stream import *
from pywhispercpp.model import Model as Whisper
if __name__=='__main__':
 model=Path('/tmp/wk-adaptive-prefix/ggml-tiny.bin');sha='be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21';assert digest(model)==sha
 m=Whisper(str(model),n_threads=2,language='ko',no_context=True,print_progress=False,print_realtime=False,print_timestamps=False,redirect_whispercpp_logs_to='/dev/null')
 rows=[]
 for name in ['ko81','ko216','hike110','hike116','silence']:
  x,meta=checked_input(name)
  t=time.perf_counter();final=''.join(z.text for z in m.transcribe(x)).strip();dt=time.perf_counter()-t
  r=dict(name=name,seconds=len(x)/FS,final_text=final,mixed_edit_tokens=ed(tokens(meta['reference']),tokens(final)),mixed_ref_tokens=len(tokens(meta['reference'])),final_edit_chars=ed(chars(meta['reference']),chars(final)),ref_chars=len(chars(meta['reference'])),rtf=dt/(len(x)/FS),elapsed_s=dt,rss_kib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,metadata=public_metadata(name));r.pop('final_text',None);rows.append(r);print(name,r['mixed_edit_tokens'],r['mixed_ref_tokens'],round(r['rtf'],3),flush=True)
 Path('tiny_results.json').write_text(json.dumps({'model_sha':sha,'backend':'pywhispercpp1.5.1','language':'ko','cases':rows},ensure_ascii=False,indent=2))
