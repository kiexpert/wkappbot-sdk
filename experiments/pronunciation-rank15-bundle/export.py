"""Export one public synthetic bank; no holdouts or private canonical IDs."""
import argparse, hashlib, json, pathlib, sqlite3, struct
SOURCE='a970dc7e2d7327233264c13d23b1057f1774710e7057c86a4c6bf32cfd998ec4'
BASIC_SHA='08dc1787270798aae316e520f6d2da45c6320b74fda447222b1cf2f6b0f795ae'
RATES=('1','1.5','2','3','4')
def sha(b): return hashlib.sha256(b).hexdigest()
def main():
    p=argparse.ArgumentParser()
    for name in ('public-runner','native-attestation','public-basic','output'):
        p.add_argument('--'+name,type=pathlib.Path,required=True)
    a=p.parse_args()
    manifest=(pathlib.Path(__file__).resolve().parent.parent / 'pronunciation-rank15-subset/manifest.json').read_bytes()
    labels={r['id']:r['spelling'] for r in json.loads(manifest)}
    assert len(labels)==264 and set(labels)==set(range(634,898))
    refs={}; canonical={ord(s):cid for cid,s in labels.items()}
    with sqlite3.connect(a.public_runner.resolve().as_uri()+'?mode=ro',uri=True) as c, sqlite3.connect(a.native_attestation.resolve().as_uri()+'?mode=ro',uri=True) as n:
        assert dict(c.execute('select * from meta'))['manifest_sha256']==sha(manifest)
        rows=c.execute('select canonical_id,spelling,mode,rate,pcm_sha256,rank15_sha256,rank15,auto_accept from reference').fetchall()
        assert len(rows)==2640
        for cid,spelling,mode,rate,pcm,rank,blob,accept in rows:
            assert labels[cid]==spelling and accept==0 and sha(blob)==rank
            key=(ord(spelling),mode,rate)
            assert key not in refs
            native=n.execute('select a.pcm_sha256,a.rank15_sha256,a.native_source_sha256,o.token_seq,o.auto_accept from native_attestation a join tts_syllable s using(form_id) join observation o using(form_id,mode,rate) where s.syllable_id=? and a.mode=? and a.rate=?',(cid,mode,float(rate))).fetchone()
            assert native==(pcm,rank,SOURCE,blob,0)
            refs[key]=(pcm,rank,blob,1)
    assert sha(a.public_basic.read_bytes())==BASIC_SHA
    with sqlite3.connect(a.public_basic.resolve().as_uri()+'?mode=ro',uri=True) as c:
        rows=c.execute("select codepoint,mode,rate,pcm_sha256,rank15_sha256,rank15,auto_accept from cv_reference where kind='REFERENCE'").fetchall()
        assert len(rows)==2394 and c.execute("select count(*) from cv_reference where kind='HOLDOUT'").fetchone()[0]==798
        assert {r[0] for r in rows}=={0xac00+28*i for i in range(399)}
        for cp,mode,rate,pcm,rank,blob,accept in rows:
            assert accept==0 and sha(blob)==rank
            key=(cp,mode,rate)
            if key in refs:
                assert refs[key]==(pcm,rank,blob,1)
                refs[key]=(pcm,rank,blob,3)
            else: refs[key]=(pcm,rank,blob,2)
    cps=sorted({k[0] for k in refs})
    assert len(cps)==619 and len(refs)==4770 and sum(r[3]==3 for r in refs.values())==264
    b=bytearray(b'WK15CAN2')+struct.pack('<HH',619,4770)
    for (cp,mode,rate),(_,_,blob,source) in sorted(refs.items()):
        assert mode in ('normal','whisper_variant') and rate in RATES and len(blob)%2==0 and 2<=len(blob)<=256
        for v, in struct.iter_unpack('<H',blob):
            assert v<=32767 and len({(v>>s)&7 for s in range(0,15,3)})==5
        b.extend(struct.pack('<HHBBBB',canonical.get(cp,0),cp,int(mode!='normal'),RATES.index(rate),len(blob)//2,source))
        b.extend(blob)
    a.output.parent.mkdir(parents=True,exist_ok=True)
    a.output.write_bytes(b)
    print(json.dumps(dict(schema='WK15CAN2',labels=619,public_canonical_labels=264,additional_review_only=355,observations=4770,public_subset_source_rows=2640,basic_source_rows=2394,exact_duplicate_links=264,excluded_basic_holdouts=798,sha256=sha(b),size=len(b),native_source_sha256=SOURCE,public_manifest_sha256=sha(manifest),basic_artifact_sha256=BASIC_SHA,scope='SYNTHETIC_CANDIDATE_ONLY',auto_accept=0),sort_keys=True))
if __name__=='__main__': main()
