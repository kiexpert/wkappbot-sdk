import hashlib, math, pathlib, sqlite3, struct, tempfile, unittest, argparse, contextlib, io
import rank15_subset as r
ROOT=pathlib.Path(__file__).parent
class TestRank15(unittest.TestCase):
    def test_partition(self):
        m,d=r.labels(ROOT/'manifest.json')
        self.assertEqual([len(m[i::8])*len(r.RATES) for i in range(8)],[165]*8)
        self.assertEqual(len({x for i in range(8) for x in m[i::8]}),264)
    def test_original_rank(self):
        self.assertEqual(r.sketch(bytes(1024)),b'')
        a=struct.pack('<'+'h'*6400,*(round(14000*math.sin(2*math.pi*1550*i/16000)) for i in range(6400)))
        codes=list(struct.iter_unpack('<H',r.sketch(a)))
        self.assertEqual(len(codes),37)
        self.assertTrue(all(code>>12==2 for (code,) in codes))
        self.assertTrue(all(len({(code>>j)&7 for j in (12,9,6,3,0)})==5 for (code,) in codes))
    def test_ffmpeg_tempo(self):
        a=bytes(6400)+struct.pack('<'+'h'*3200,*(round(16000*math.sin(2*math.pi*1550*i/16000)) for i in range(3200)))+bytes(6400)
        for rate in r.RATES:
            b=r.tempo(a,rate); self.assertGreaterEqual(len(b),1024)
            self.assertTrue(r.sketch(b))
    def test_validation(self):
        k=struct.pack('<H',(0<<12)|(1<<9)|(2<<6)|(3<<3)|4)
        h='0'*64
        fixture=(634,'갑','normal','1','ko',h,h,r.sha(k),512,512,1.,k,'SYNTHETIC_ONLY',0)
        r.validate([fixture],{(634,'normal','1')})
        with self.assertRaises(ValueError):r.validate([fixture],{(634,'normal','1.5')})
        with self.assertRaises(ValueError):r.validate([fixture[:-1]+(1,)],{(634,'normal','1')})
    def test_aggregate_structural_only(self):
        m,md=r.labels(ROOT/'manifest.json')
        k=struct.pack('<H',(0<<12)|(1<<9)|(2<<6)|(3<<3)|4); h='0'*64
        with tempfile.TemporaryDirectory() as td:
            root=pathlib.Path(td); sharddir=root/'shards';sharddir.mkdir()
            for mode,voice in r.VOICES.items():
                for shard in range(8):
                    rows=[(i,s,mode,t,voice,h,h,r.sha(k),512,512,1.,k,'SYNTHETIC_ONLY',0) for i,s in m[shard::8] for t in r.RATES]
                    meta={'manifest_sha256':md,'source':r.SOURCE,'mode':mode,'shard':str(shard),'fixture':'STRUCTURAL_TEST_ONLY'}
                    with sqlite3.connect(sharddir/f'rank15-{mode}-{shard}.sqlite') as db:r.insert(db,rows,meta)
            q=argparse.Namespace(manifest=ROOT/'manifest.json',input=sharddir,output=root/'aggregate.sqlite',report=root/'report.json')
            with contextlib.redirect_stdout(io.StringIO()):r.aggregate(q)
            with sqlite3.connect(q.output) as db:self.assertEqual(db.execute('select count(*) from reference').fetchone(),(2640,))
            (sharddir/'rank15-normal-0.sqlite').unlink()
            with self.assertRaises(ValueError):r.aggregate(q)
if __name__=='__main__':unittest.main()
