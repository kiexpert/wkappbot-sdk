"""Runner contract: independent text-policy tests, no audio/phonetic claims."""
import argparse, pathlib, tempfile, sqlite3, subprocess, sys, json
from contextlib import closing
ROOT=pathlib.Path(__file__).resolve().parent
MODES=('normal','whisper','fast1.5_pitch_preserved')
def run(mode):
    # Full shared regression each matrix entry plus exact selected-mode query.
    with tempfile.TemporaryDirectory() as tmp:
        seed=pathlib.Path(tmp)/'starter.sqlite'
        subprocess.run([sys.executable,str(ROOT/'starter/build.py'),str(seed)],check=True)
        subprocess.run([sys.executable,str(ROOT/'starter/test_db.py')],check=True)
        with closing(sqlite3.connect(seed)) as db:
            assert db.execute("SELECT count(*) FROM coverage WHERE mode=? AND status='UNVERIFIED' AND match_sessions=0 AND mismatch_sessions=0",(mode,)).fetchone()==(11172,)
            assert db.execute("SELECT count(*) FROM observation").fetchone()==(0,)
        subprocess.run([sys.executable,str(ROOT/'readalong/test_selector.py')],cwd=ROOT/'readalong',check=True)
        subprocess.run([sys.executable,str(ROOT/'readalong/test_challenge.py')],cwd=ROOT/'readalong',check=True)
        sys.path.insert(0,str(ROOT/'readalong'))
        from challenge import manifest
        rows=manifest()
        assert len({r['source_id'] for r in rows})==16
        assert all(r['mode_slots'][mode]=='UNVERIFIED' and not r['eligible_for_training'] for r in rows)
        print(json.dumps(dict(mode=mode,unverified_spelling_slots=11172,unverified_holdout_slots=16,actual_observations=0,acoustic_training=False)))
if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--mode',choices=MODES);args=p.parse_args()
    for mode in (args.mode,) if args.mode else MODES:run(mode)
