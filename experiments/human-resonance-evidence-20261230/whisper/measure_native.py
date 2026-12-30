"""Explicit pinned replay through actual native CLI; span-only detector evidence."""
from pathlib import Path
import argparse,json,subprocess,collections
from measure import D,H,P,R,check,get,convert
B='db58ed94da8375696404a145aad221c2502934beb85ba058878cfdfb00420f30'
M='4cabf2e'
def main(binary):
    check(H(binary.read_bytes())==B,'exact native executable required')
    b=(D/'prior.json').read_bytes();check(H(b)==P,'prior receipt mismatch');prior=json.loads(b)
    contexts=json.loads((D/'measurement.json').read_text())
    ctx={(r['source_id'],r['dependent_rate']):r for r in contexts['observations']}
    rows=[];errors=[]
    for s in prior['sources']:
        try:
            x=get(s['preview_url'],s['source_sha']);pcm=convert(x)
            check(H(pcm)==s['source_pcm_sha'],'source pcm mismatch')
            for q in [o for o in prior['candidates'] if o['source_id']==s['id']]:
                raw=convert(pcm,R[q['rate']]) if q['rate']!=1 else pcm
                check(H(raw)==q['pcm_sha'],'dependent PCM mismatch')
                p=subprocess.run([str(binary.resolve()),'--shorthand','--jsonl','--fingerprints','--phase0','--stdin','--fast'],input=raw,capture_output=True,timeout=20,check=True)
                full=[json.loads(l) for l in p.stdout.splitlines()]
                check([r['seq'] for r in full]==list(range(len(full))) and full[-1]['status']=='ended','native stream incomplete')
                span=[]
                for r in full:
                    e={k:r[k] for k in ('seq','ts_ms','kind','status','echo_suppressed')}
                    if e['kind']=='syllable' and e['status']=='active':
                        e.update({k:r[k] for k in ('t0_ms','ipc','mixed_guard','aligned_residual','rhythm_hz')})
                    span.append(e)
                counts=dict(collections.Counter(r['kind']+':'+r['status'] for r in span))
                observed=ctx[(s['id'],q['rate'])]
                check(observed['pcm_sha']==q['pcm_sha'] and observed['actual_highbit_set']==0,'context mismatch')
                rows.append(dict(source_id=s['id'],dependent_rate=q['rate'],pcm_sha=q['pcm_sha'],
                    context_low15_sha=observed['low15_sha256'],span_events=span,counts=counts,alignment='UNKNOWN_NO_PER_WORD_NATIVE_CLASSIFIER'))
        except Exception as e:
            errors.append(dict(source_id=s['id'],error=str(e)))
            if getattr(e,'code',None)==429:break
    counts=collections.Counter()
    for r in rows:counts.update(r['counts'])
    result=dict(native_sha256=B,native_main_prefix=M,source_receipt_sha=P,frame_measurement_sha=H((D/'measurement.json').read_bytes()),valid_replays=len(rows),actual_source_count=len(set(r['source_id'] for r in rows)),counts=dict(counts),errors=errors,
      semantics='native reported event-level hypotheses, not independent T0/echo labels; no per-word bit15 set',raw_retained=False,voice_identity_retained=False,
      autoaccept=False,confirmed_hits=0,observations=rows)
    (D/'native-measurement.json').write_text(json.dumps(result,indent=2,sort_keys=True)+'\n')
    print({k:v for k,v in result.items() if k!='observations'})
if __name__=='__main__':
    a=argparse.ArgumentParser(description=__doc__);a.add_argument('--run',action='store_true');a.add_argument('--binary',type=Path);q=a.parse_args()
    if not q.run:a.print_help()
    elif q.binary:main(q.binary)
    else:a.error('--binary required')
