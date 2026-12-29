"""Read-only streaming verifier for exact WKHUSH-PRIVATE-APPEND-BUNDLE-v1.
Index layout is existing compact_index.py; never imports that writer or mutates archives.
"""
import collections,base64,gzip,hashlib,json,pathlib,struct,zipfile

S=struct.Struct('<BBIBBHqH32s32s32s')
ZERO=bytes(32)
CORE='a4ea4ad21627554416d493d0aeb4e0330c14fe61'

def require(ok,message):
    if not ok:raise ValueError(message)

def sha(blob):return hashlib.sha256(blob).hexdigest()
def canonical(obj):return json.dumps(obj,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode('utf8')
def key(*parts):return hashlib.sha256(canonical(parts)).digest()
def hash_file(path):
    with open(path,'rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def raw_id(value):
    require(isinstance(value,str) and len(value)==64,'invalid original SHA256 identity')
    return bytes.fromhex(value)

def verify_file(path,expected,size=None):
    path=pathlib.Path(path).resolve(strict=True)
    require(path.is_file() and hash_file(path)==expected,'file digest mismatch')
    require(size is None or path.stat().st_size==size,'file size mismatch')
    return path

def original_rows(archive,declared):
    """Yield exactly source writer member order, source row pointer, original record, frame bytes."""
    kind=declared['kind'];members=declared['member_list']
    require(len(members)==len(set(members)) and len(members)<=256,'invalid archive member list')
    require(archive.namelist()==members,'archive member order mismatch')
    if kind=='historical-vocal':
        music=json.loads(archive.read('candidate_summary.json'));binary=music['binary_assets'];raw=archive.read(binary['name'])
        require(sha(raw)==binary['sha256'] and len(raw)==binary['bytes'] and music['rank15_core_git_blob']==CORE,'vocal source binary/core mismatch')
        selected=[r['condition']+'.index.jsonl.gz' for r in music['runs']]
        declared_hash={x['name']:x['sha256'] for x in binary['index_files']}
        require(len(selected)==len(set(selected)) and set(selected)==set(declared_hash),'vocal member declaration mismatch')
        for member in selected:
            with archive.open(member) as f:require(hashlib.file_digest(f,'sha256').hexdigest()==declared_hash[member],'vocal member hash mismatch')
    elif kind in ('technical-speech','technical-speech-extension'):
        selected=[declared['member']];raw=None
    else:raise ValueError('unsupported source kind')
    for member in selected:
        require(member in members and member.endswith(('.jsonl.gz','.ndjson.gz')),'invalid original member')
        with archive.open(member) as packed,gzip.GzipFile(fileobj=packed) as f:
            for number,line in enumerate(f,1):
                r=json.loads(line);n=r['code_count'];require(type(n) is int and 0<=n<=128,'invalid original code count')
                require(r['label'] is None and r['canonical_id'] is None,'unexpected assigned label/id')
                if kind=='historical-vocal':
                    require(r['confirmed_hits']==0 and r['lang'] is None and r['mode'] is None,'unexpected confirmed vocal label')
                    offset=r['frames_offset_bytes'];size=r['frames_size_bytes']
                    require(type(size) is int and size==2*n and ((offset is None and n==0) or (type(offset) is int and offset>=0 and offset%2==0 and n>0 and offset+size<=len(raw))),'invalid original frame slice')
                    blob=raw[offset:offset+size] if offset is not None else b''
                    cid=oid=r['observation_id'];pcm=r['pcm_window_sha256'];event=r['event']['kind'];noise=int(r['noise']=='noisy');namespace='historical-vocal'
                else:
                    require(r['verified_hit_increment']==0 and r['extractor_git_blob']==CORE,'unexpected technical hit/core')
                    blob=base64.b64decode(r['frames_base64'],validate=True) if r['frames_base64'] else b''
                    cid=r['candidate_sha256'];oid=r['observation_sha256'];pcm=r['pcm_sha256'];event='syllable';noise=int(r['noise_augmentation']!='none');namespace='technical'
                raw_id(cid);raw_id(oid);raw_id(pcm)
                require(len(blob)==2*n and ((n==0 and r['frames_sha256'] is None) or (n>0 and sha(blob)==r['frames_sha256'])),'original frame digest/size mismatch')
                yield members.index(member),number,member,r,blob,namespace,cid,oid,pcm,event,noise

class CompactReader:
    def __init__(self,summary,index,frames,archives,core):
        self.meta=json.loads(pathlib.Path(summary).read_text());m=self.meta
        require(m['format']=='WKHUSH-PRIVATE-APPEND-BUNDLE-v1' and m['extractor_source_blob']==CORE,'unsupported manifest/core')
        require(m['canonical_pool_inserted']==0 and m['verified_hit_increment']==0 and m['new_database_or_table'] is False,'unsupported canonical state')
        ci=m['compact_index'];bi=m['binary'];require(ci['struct']==S.format and ci['bytes_per_row_uncompressed']==S.size,'unsupported compact schema')
        self.index=verify_file(index,ci['sha256']);self.frames=verify_file(frames,bi['sha256'],bi['size_bytes']);self.sources=m['source_archives']
        require(len(archives)==len(self.sources) and len(self.sources)<=256,'archive count mismatch')
        self.archives=[verify_file(x,s['sha256'],s['bytes']) for x,s in zip(archives,self.sources)]
        require(len({self.index,self.frames,*self.archives})==2+len(self.archives),'aliased compact inputs')
        self.core=core;self.audit=None;self.frame_size=self.frames.stat().st_size

    def rows(self):
        """Yields original immutable row metadata and exact packed bytes only after row-level checks.
        Consumers must exhaust iterator and check audit before exporting a successful result.
        """
        self.audit=None;ids={};observed=set();content={};hashes=set();counts=collections.Counter({k:0 for k in ('rows','valid','empty','code_observations','identity_duplicates','content_duplicates','noise_augmented')});cursor=0
        with open(self.frames,'rb') as frames,gzip.open(self.index,'rb') as index:
            for source_no,(path,src) in enumerate(zip(self.archives,self.sources)):
                with zipfile.ZipFile(path) as archive:
                    for member_no,number,member,r,blob,ns,cid,oid,pcm,event,noise in original_rows(archive,src):
                        raw=index.read(S.size);require(len(raw)==S.size,'compact index truncated')
                        a,b,row,k,n,flags,offset,size,ident,obs,ck=S.unpack(raw)
                        expected_id=key(ns,cid);expected_obs=key(ns,oid);sig=sha(canonical(r));dupe=expected_id in ids
                        require(not dupe or ids[expected_id]==sig,'conflicting duplicate candidate identity')
                        ids[expected_id]=sig;observed.add(expected_obs);expected_key=key(pcm,r['frames_sha256']) if blob else ZERO
                        content_dupe=bool(blob) and expected_key in content
                        expected_flags=int(bool(blob))|(int(dupe)<<1)|(int(content_dupe)<<2)
                        require((a,b,row,k,n,flags,size,ident,obs,ck)==(source_no,member_no,number,{'syllable':1,'rejected':2,'echo_suppressed':3}.get(event,0),noise,expected_flags,len(blob),expected_id,expected_obs,expected_key),'compact row/provenance/identity mismatch')
                        if blob:
                            require(offset>=0 and offset%2==0 and size%2==0 and offset+size<=self.frame_size,'invalid compact frame offset/size')
                            if content_dupe:require(content[ck]==(offset,size),'duplicate-content slice mismatch')
                            else:
                                require(offset==cursor,'noncontiguous or overlapping unique frame slice');content[ck]=(offset,size);cursor+=size
                            frames.seek(offset);require(frames.read(size)==blob and self.core.valid_sequence(self.core.unpack_codes(blob)),'packed bytes/code mismatch')
                            counts['valid']+=1;counts['code_observations']+=size//2;hashes.add(r['frames_sha256'])
                        else:require(offset==-1,'invalid null frame offset');counts['empty']+=1
                        counts['rows']+=1;counts['identity_duplicates']+=dupe;counts['content_duplicates']+=content_dupe;counts['noise_augmented']+=noise
                        yield {'id':ident.hex(),'observation_id':obs.hex(),'source_kind':src['kind'],'archive_sha256':src['sha256'],'member':member,'row_1based':number,'event_kind':event,'noise_tag':noise,'candidate_duplicate':dupe,'original':r},blob
            require(index.read(1)==b'','compact index has extra rows/trailing bytes')
        s=self.meta['stats'];ci=self.meta['compact_index'];require(cursor==self.frame_size,'unreferenced packed bytes')
        expected=(s['source_rows'],s['valid_source_rows'],s['empty_source_rows'],s['unique_candidate_identities'],s['unique_observation_identities'],s['unique_pcm_code_contents'],s['stored_unique_frames'],s['exact_pcm_code_duplicate_rows'],s['source_code_observations'],s['distinct_valid_frame_sequence_hashes'],s['observation_lineage_duplicates'])
        actual=(counts['rows'],counts['valid'],counts['empty'],len(ids),len(observed),len(content),cursor//2,counts['content_duplicates'],counts['code_observations'],len(hashes),counts['rows']-len(observed))
        require(actual==expected and counts['rows']==ci['rows_verified_against_full_unified_index'] and counts['noise_augmented']==int(ci['noise_flags_counts'].get('1',0)) and counts['rows']-counts['noise_augmented']==int(ci['noise_flags_counts'].get('0',0)),'manifest aggregate mismatch')
        # Recheck immutable artifact digests after consuming all records.
        require(hash_file(self.index)==ci['sha256'] and hash_file(self.frames)==self.meta['binary']['sha256'] and all(hash_file(p)==v['sha256'] for p,v in zip(self.archives,self.sources)),'input changed during verification')
        self.audit=dict(counts)|{'unique_candidate_ids':len(ids),'unique_observations':len(observed),'unique_content':len(content),'stored_frames':cursor//2,'distinct_frame_hashes':len(hashes),'canonical_updates':0,'verified_hit_increment':0}
