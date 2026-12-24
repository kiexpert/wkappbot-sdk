"""One bounded unauthenticated public text download, never log source rows."""
import hashlib,json,pathlib,subprocess,sys,tempfile,urllib.request
ROOT=pathlib.Path(__file__).resolve().parent
URL='https://huggingface.co/datasets/google/fleurs/resolve/2d546280e325800761eaf4216e272944d4391320/data/ko_kr/train.tsv'
SHA='5a943f1fdbb8534c09ac8a81d94418c0f04b030d56a1485ec72f57a9a34d7a58'
SYLLABUS='4f46bda8e442ce7f219cd8395f4c5eafb3a687841a5c176d8938868d6b23ee22'
def main():
    with tempfile.TemporaryDirectory() as t:
        t=pathlib.Path(t);source=t/'source.tsv';ranked=t/'syllabus.json';db=t/'seed.sqlite';out=t/'course.sqlite'
        with urllib.request.urlopen(URL,timeout=30) as r: data=r.read(2_000_001)
        assert len(data)<=2_000_000 and hashlib.sha256(data).hexdigest()==SHA
        source.write_bytes(data)
        q=subprocess.check_output([sys.executable,str(ROOT/'frequency/rank.py'),'--run',str(source)])
        assert hashlib.sha256(q).hexdigest()==SYLLABUS
        ranked.write_bytes(q);a=json.loads(q)
        assert a['source']['recording_rows']==2307 and a['source']['independent_sentence_ids']==1347
        assert a['hangul_tokens']==59411 and a['observed_syllables']==1022 and not a['acoustic_evidence'] and not a['error_evidence']
        subprocess.run([sys.executable,str(ROOT/'starter/build.py'),str(db)],check=True)
        subprocess.run([sys.executable,str(ROOT/'frequency/supplement_db.py'),'--run',str(db),str(ranked),str(out)],check=True)
        print(json.dumps(dict(sentence_ids=1347,spelling_tokens=59411,observed_syllables=1022,unranked_syllables=10150,actual_audio_observations=0)))
if __name__=='__main__':main()
