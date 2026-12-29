"""Small synthetic archive/index fixtures and fail-closed corruption tests."""
import base64,gzip,hashlib,json,pathlib,struct,subprocess,sys,tempfile,unittest,zipfile
try:
    from compact_reader import CompactReader
    from compact_optimizer import load_core,load_compact_rows
except ImportError as error:
    # Run as a script without numpy: skip. Imported, or anything else missing: fail.
    if __name__ != '__main__' or error.name != 'numpy':
        raise
    print('SKIP: missing module', error.name)
    raise SystemExit(0)
CORE_PATH=pathlib.Path(sys.argv[1] if len(sys.argv)>1 else pathlib.Path(__file__).resolve().parent.parent/'rank15-expansion'/'rank15_core.py').resolve();sys.argv=sys.argv[:1]
CORE=load_core(CORE_PATH);HERE=pathlib.Path(__file__).resolve().parent
FMT='<BBIBBHqH32s32s32s';S=struct.Struct(FMT);ZERO=bytes(32)
def h(b):return hashlib.sha256(b).hexdigest()
def key(*parts):return hashlib.sha256(json.dumps(parts,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode()).digest()

def fixture(d,empty=False,identity_duplicate=False):
    d=pathlib.Path(d);member='synthetic.ndjson.gz';archive=d/'source.zip';frames=d/'frames.bin';idx=d/'index.bin.gz';summary=d/'summary.json'
    blob=CORE.pack_codes([sum(b<<(12-j*3) for j,b in enumerate([0,1,2,3,4]))]*3);fh=h(blob);pcm=h(b'pcm');rows=[];packed=[]
    for i in ([] if empty else range(4 if identity_duplicate else 3)):
        code=0 if i==3 else i;valid=code!=2;candidate=h(f'candidate{code}'.encode());obs=h(f'obs{code}'.encode());dupe=i==3;dupcontent=i in (1,3)
        r={'candidate_sha256':candidate,'observation_sha256':obs,'canonical_id':None,'label':None,'code_count':3 if valid else 0,'frames_base64':base64.b64encode(blob).decode() if valid else None,'frames_sha256':fh if valid else None,'pcm_sha256':pcm if valid else h(b'null'),'verified_hit_increment':0,'extractor_git_blob':'a4ea4ad21627554416d493d0aeb4e0330c14fe61','noise_augmentation':'none','source_pcm_wav_sha256':h(b'original'),'source_url':'https://example.invalid/recording','rate_schedule':1,'lang_hint':None,'tags':['candidate_unverified']};rows.append(r)
        packed.append(S.pack(0,0,i+1,1,0,int(valid)|(int(dupe)<<1)|(int(dupcontent)<<2),0 if valid else -1,len(blob) if valid else 0,key('technical',candidate),key('technical',obs),key(pcm,fh) if valid else ZERO))
    with zipfile.ZipFile(archive,'w') as z:z.writestr(member,gzip.compress(b''.join((json.dumps(r)+'\n').encode() for r in rows)))
    frames.write_bytes(b'' if empty else blob);idx.write_bytes(gzip.compress(b''.join(packed)));total=len(rows);valid=0 if empty else total-1;unique=0 if empty else 3
    m={'format':'WKHUSH-PRIVATE-APPEND-BUNDLE-v1','canonical_pool_inserted':0,'verified_hit_increment':0,'new_database_or_table':False,'extractor_source_blob':'a4ea4ad21627554416d493d0aeb4e0330c14fe61','source_archives':[{'kind':'technical-speech','sha256':h(archive.read_bytes()),'bytes':archive.stat().st_size,'member_list':[member],'member':member}], 'compact_index':{'struct':FMT,'bytes_per_row_uncompressed':S.size,'sha256':h(idx.read_bytes()),'rows_verified_against_full_unified_index':total,'noise_flags_counts':{'0':total}},'binary':{'sha256':h(frames.read_bytes()),'size_bytes':frames.stat().st_size},'stats':{'source_rows':total,'valid_source_rows':valid,'empty_source_rows':total-valid,'unique_candidate_identities':unique,'unique_observation_identities':unique,'unique_pcm_code_contents':int(not empty),'stored_unique_frames':3*int(not empty),'exact_pcm_code_duplicate_rows':max(0,valid-1),'source_code_observations':3*valid,'distinct_valid_frame_sequence_hashes':int(not empty),'observation_lineage_duplicates':total-unique}}
    summary.write_text(json.dumps(m));return summary,idx,frames,archive

def alter_index(paths,edit):
    summary,idx,*_=paths;raw=bytearray(gzip.decompress(idx.read_bytes()));edit(raw);idx.write_bytes(gzip.compress(raw));m=json.loads(summary.read_text());m['compact_index']['sha256']=h(idx.read_bytes());summary.write_text(json.dumps(m))

def reader(paths):return CompactReader(*paths[:3],paths[3:],CORE)
class CompactTest(unittest.TestCase):
    def test_valid_duplicate_null(self):
        with tempfile.TemporaryDirectory() as d:
            paths=fixture(d,identity_duplicate=True);r=reader(paths);rows=list(r.rows());self.assertEqual(len(rows),4);self.assertEqual(r.audit['content_duplicates'],2);self.assertEqual(r.audit['identity_duplicates'],1);self.assertEqual(r.audit['empty'],1)
            rr,a=load_compact_rows(reader(paths));self.assertEqual(len(rr),2);self.assertTrue(all(x['verified_label'] is None for x in rr));self.assertEqual(a['verified_hit_increment'],0)
    def test_empty(self):
        with tempfile.TemporaryDirectory() as d:
            r=reader(fixture(d,empty=True));self.assertEqual(list(r.rows()),[]);self.assertEqual(r.audit['unique_candidate_ids'],0)
    def test_malformed_index(self):
        for change in [lambda x:struct.pack_into('<q',x,10,-2),lambda x:struct.pack_into('<q',x,10,1),lambda x:struct.pack_into('<q',x,10,9999),lambda x:struct.pack_into('<H',x,18,7),lambda x: x.__setitem__(0,3),lambda x: x.__setitem__(20,255),lambda x:x.extend(b'X'),lambda x:x.__delitem__(slice(-1,None))]:
            with self.subTest(change=change),tempfile.TemporaryDirectory() as d:
                paths=fixture(d);alter_index(paths,change)
                with self.assertRaises(ValueError):list(reader(paths).rows())
    def test_wrong_archive_or_frames_hash(self):
        for part in [2,3]:
            with tempfile.TemporaryDirectory() as d:
                paths=fixture(d);paths[part].write_bytes(paths[part].read_bytes()+b'X')
                with self.assertRaises(ValueError):reader(paths)
    def test_cli_no_overwrite(self):
        with tempfile.TemporaryDirectory() as d:
            paths=fixture(d);cmd=[sys.executable,'-O',str(HERE/'compact_optimizer.py'),'--core',str(CORE_PATH),'--summary',str(paths[0]),'--index',str(paths[1]),'--frames',str(paths[2]),'--archives',str(paths[3]),'--output'];out=pathlib.Path(d)/'report.json'
            for target in paths:
                old=target.read_bytes();self.assertNotEqual(subprocess.run(cmd+[str(target)],capture_output=True).returncode,0);self.assertEqual(old,target.read_bytes())
            self.assertEqual(subprocess.run(cmd+[str(out),'--mode','full'],capture_output=True).returncode,0)
            self.assertNotEqual(subprocess.run(cmd+[str(out)],capture_output=True).returncode,0)
if __name__=='__main__':unittest.main(verbosity=2)
