"""Local-only exact human whisper speed observation, no network; no reconstruction from Rank15."""
import argparse,hashlib,json,subprocess,pathlib
import rank15_core as r
D=pathlib.Path(__file__).resolve().parent;H=lambda b:hashlib.sha256(b).hexdigest()
def ff(*args,input):
    return subprocess.run(['ffmpeg','-nostdin','-v','error',*args],input=input,capture_output=True,check=True,timeout=60).stdout
def main():
    a=argparse.ArgumentParser(description=__doc__);a.add_argument('--run',type=pathlib.Path,help='directory of exact authorized original files named <row_idx>.wav; offline only');opt=a.parse_args()
    if not opt.run:a.print_help();return
    proof=(D/'source-pins.json').read_bytes();assert H(proof)=='e47ce9b4d583bfdfd225cef5ec7b2004f83d09ae8ff9cd9985469a13fef4aa4f'
    pins=json.loads(proof)['verified_source_pins'];assert len(pins)==18
    out=[]
    for s in pins:
        p=opt.run/f"{s['row_idx']}.wav"
        if not p.is_file():raise RuntimeError('missing exact authorized source; whole requested run abstains')
        src=p.read_bytes();assert H(src)==s['source_sha']
        pcm=ff('-i','pipe:0','-ar','16000','-ac','1','-f','s16le','pipe:1',input=src)
        if 'original_pcm_sha'in s:
            assert H(pcm)==s['original_pcm_sha'] and len(pcm)==2*s['samples']
            c=r.sketch(pcm)if len(pcm)>=1024 else []
            assert H(r.pack_codes(c))==s['original_rank_sha'] and len(c)==s['original_rank_count']
        for rate in (1,1.5,2,3):
            recipe=None if rate==1 else 'atempo=1.5,atempo=2'if rate==3 else f'atempo={rate}'
            q=pcm if recipe is None else ff('-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',recipe,'-f','s16le','pipe:1',input=pcm)
            c=r.sketch(q)if len(q)>=1024 else []
            out.append(dict(source_row=s['row_idx'],source_sha=s['source_sha'],parent_pcm_sha=H(pcm),rate=rate,recipe=recipe,samples=len(q)//2,pcm_sha=H(q),rank_sha=H(r.pack_codes(c)),codes=c,valid=bool(r.valid_sequence(c)),role='ARCHIVE_ONLY_DEPENDENT_RATE_VARIANT',mode='ACTUAL_HUMAN_WHISPER_STYLE',scope='UTTERANCE_ONLY_UNALIGNED',label=None,standard=False,autoaccept=False,confirmed_hits=0))
    assert len(out)==72
    v=[x for x in out if x['valid']]
    result=dict(candidates=out,source_count=18,valid=len(v),unique_rank=len({x['rank_sha']for x in v}),unique_pcm=len({x['pcm_sha']for x in out}),previously_verified_original_rank_rows=12,independent_new_speakers=0,confirmed_hits=0,lexical_accuracy=None)
    (D/'actual-receipt.json').write_text(json.dumps(result,indent=2)+'\n')
if __name__=='__main__':main()
