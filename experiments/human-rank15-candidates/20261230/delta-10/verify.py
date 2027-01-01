import base64, collections, gzip, hashlib, json, pathlib, struct
P=pathlib.Path(__file__).resolve().parent
H=lambda b:hashlib.sha256(b).hexdigest()
C=lambda x:json.dumps(x,ensure_ascii=False,sort_keys=True,separators=(',',':')).encode()
M=json.loads((P/'manifest.json').read_bytes()); gz=(P/M['source_manifest_file']).read_bytes(); assert H(gz)==M['source_manifest_gzip_sha256']; sb=gzip.decompress(gz); assert H(sb)==M['source_manifest_sha256']; S=json.loads(sb); assert len(S)==M['source_entries']
seen=set(); ids=set(); count=collections.Counter()
def group(l):return 'cc0' if l.startswith('CC0') else 'cc-by-sa-4' if 'SA' in l else 'cc-by-3' if '3.0' in l else 'cc-by-4' if 'CC' in l else 'us-public-domain'
def no_internal(v):
 if isinstance(v,dict):return all(no_internal(k) and no_internal(x) for k,x in v.items())
 if isinstance(v,list):return all(no_internal(x) for x in v)
 if isinstance(v,str):return not any(t in v for t in ('libfile_', '/workspace/', '/tmp/', 'origin_library_file'))
 return True
assert no_internal(S) and no_internal(M)
for s in S.values():
 assert s['source_url'].startswith('https://') and s['license_url'].startswith('https://') and s['attribution'] and s['modification'] and len(bytes.fromhex(s['source_sha256']))==32
 assert bool(s['derivative_share_alike_required'])==('SA' in s['license'])
for part in M['parts']:
 path=P/part['file'];b=path.read_bytes();assert len(b)==part['bytes'] and len(b)<=81920 and H(b)==part['sha256'];rows=list(map(json.loads,gzip.decompress(b).splitlines()));assert len(rows)==part['rows']
 for r in rows:
  assert no_internal(r) and r['source_ref'] in S and group(S[r['source_ref']]['license'])==part['license_group']
  assert r['label'] is None and r['canonical_id'] is None and r['confirmed'] is False and r['verified_hit_increment']==0 and r['auto_accept'] is False and r['lexical_join_eligible'] is False
  assert r['label_hint_cp'] is None or 44032<=r['label_hint_cp']<=55203
  assert len(bytes.fromhex(r['pcm_sha256']))==32 and r['pcm_sha256'] not in seen;seen.add(r['pcm_sha256'])
  blob=base64.b64decode(r['frames_base64'],validate=True);assert H(blob)==r['frames_sha256'] and len(blob)==2*r['code_count'] and 1<=r['code_count']<=128
  assert all(v<32768 and len({(v>>j)&7 for j in range(0,13,3)})==5 for v, in struct.iter_unpack('<H',blob))
  cid=r.pop('candidate_sha256');assert H(C(r))==cid and cid not in ids;ids.add(cid);count[part['license_group']]+=1
assert len(seen)==len(ids)==M['total_rows']==M['unique_pcm'] and dict(count)==M['license_groups'] and M['confirmed_hits']==0 and M['lexical_join_eligible']==0 and M['raw_audio_included'] is False
print('PASS',len(seen),'public human candidate records,',len(S),'source entries,',len(M['parts']),'license-separated parts; checksum and no private ids/raw/production promotion')
