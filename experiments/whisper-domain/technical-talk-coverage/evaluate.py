"""Caption agreement only, never human-verified transcription accuracy."""
import argparse,hashlib,json,pathlib,re,unicodedata,time,statistics,subprocess,os
START=17.720; END=61.200
EXPECTED={'prefix.webm':'9f58efd5a2279f31d9be69654c405c21cbcf5f72b2df6809a92c727da501a2b5',
          'captions.vtt':'80ac2c1c5846006960bf168edb0990ced0ce69608394f008f4878e61b11c7f65',
          'clip.wav':'ea97ee38233f911a1a3bf0fa0c214017db26baef2bbaf2fd4faa186c78580415'}
MODEL_REV='ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66'
MODEL_HASHES={'config.json':'56a6d8110d311f19c8f0471e562832c7527f146b567275bfca59fcf7c184da9a',
 'model.bin':'d01c3014881c9c6f3133c182f3d2887eb6ca1c789a7538c5c007196857a0a6a9',
 'tokenizer.json':'fb7b63191e9bb045082c79fd742a3106a12c99513ab30df4a0d47fa6cb6fd0ab',
 'vocabulary.txt':'34ce3fe1c5041027b3f8d42912270993f986dbc4bb34cf27f951e34a1e453913'}
ANCHORS=('package managers','hpc','high performance computing','open source software')
def sha(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def words(s):
 return re.findall(r"[a-z0-9]+(?:'[a-z0-9]+)?",unicodedata.normalize('NFC',s).casefold().replace('’',"'"))
def seconds(s):
 v=s.split(':');return (float(v[0])*3600 if len(v)==3 else 0)+float(v[-2])*60+float(v[-1])
def reference(vtt):
 rows=[]
 for block in re.split(r'\r?\n\r?\n',vtt.strip()):
  lines=block.splitlines()
  if not lines or '-->' not in lines[0]:continue
  a,b=(seconds(x.strip().split()[0]) for x in lines[0].split('-->'))
  if a>=START-1e-6 and b<=END+1e-6:rows.append((a,b,' '.join(lines[1:])))
 assert rows and abs(rows[0][0]-START)<1e-6 and abs(rows[-1][1]-END)<1e-6
 return words(' '.join(r[2] for r in rows)),len(rows)
def align(a,b):
 # Each cell lexicographically minimizes edit count, then maximizes exact matches.
 # Stable tertiary tie preference for diagonal, then deletion, then insertion.
 p=[(j,0,0,0,j) for j in range(len(b)+1)]
 for i,x in enumerate(a,1):
  row=[(i,0,0,i,0)]
  for j,y in enumerate(b,1):
   d=p[j-1]; same=x==y
   diag=(d[0]+(not same),d[1]+same,d[2]+(not same),d[3],d[4])
   d=p[j];delete=(d[0]+1,d[1],d[2],d[3]+1,d[4])
   d=row[-1];insert=(d[0]+1,d[1],d[2],d[3],d[4]+1)
   row.append(min((diag,delete,insert),key=lambda z:(z[0],-z[1])))
  p=row
 e,m,s,d,i=p[-1];assert m+s+d==len(a) and m+s+i==len(b)
 return {'edits':e,'matching_reference_words':m,'substitutions':s,'deletions':d,'insertions':i}
def has_anchor(ws,anchor):
 p=words(anchor)
 return any(ws[i:i+len(p)]==p for i in range(len(ws)-len(p)+1))
def main():
 from faster_whisper import WhisperModel
 import av,numpy as np,importlib.metadata as md
 p=argparse.ArgumentParser();p.add_argument('--assets',type=pathlib.Path,default=pathlib.Path('assets'));p.add_argument('--model',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,default=pathlib.Path('report.json'));a=p.parse_args()
 assert not a.output.exists()
 assert all(sha(a.assets/k)==v for k,v in EXPECTED.items())
 assert {x.name:sha(x) for x in a.model.iterdir() if x.is_file()}==MODEL_HASHES
 ref,n_cues=reference((a.assets/'captions.vtt').read_text())
 assert all(has_anchor(ref,x) for x in ANCHORS)
 with av.open(str(a.assets/'clip.wav')) as c:
  st=c.streams.audio[0];assert st.codec_context.sample_rate==16000 and st.codec_context.channels==1
  samples=np.concatenate([f.to_ndarray().reshape(-1) for f in c.decode(st)])
 assert samples.dtype==np.float32 and len(samples)==695680 and np.isfinite(samples).all()
 t=time.perf_counter();model=WhisperModel(str(a.model),device='cpu',compute_type='int8',cpu_threads=4,local_files_only=True);setup=time.perf_counter()-t
 report={'status':'partial','title':'How to Make Package Managers Scream, FOSDEM 2026','speaker_attribution':'Kenneth Hoste','date':'2026-01-31','source_event':'https://archive.fosdem.org/2026/schedule/event/DCAVDC-how_to_make_package_managers_scream/','creator_youtube':'https://www.youtube.com/watch?v=PBlDHlFnzGo','media_mirror':'https://mirrors.dotsrc.org/fosdem/2026/k1105/DCAVDC-how_to_make_package_managers_scream.av1.webm','media_license':'CC BY-SA, speaker recording consent documented by FOSDEM 2026 speaker manual','source_range':'bytes 0-4194303/157188312 HTTP206','asset_sha256':EXPECTED,'start_s':START,'end_s':END,'duration_s':len(samples)/16000,'reference_type':'official VTT; unverified ASR-like captions, not human transcript','reference_words':len(ref),'caption_cues':n_cues,'technical_anchor_reference':list(ANCHORS),'model_revision':MODEL_REV,'model_sha256':MODEL_HASHES,'runtime':{x:md.version(x) for x in ['faster-whisper','ctranslate2','av','numpy']},'host_model_setup_s':round(setup,4),'rows':[]}
 for beam in (1,5):
  t=time.perf_counter();segments,_=model.transcribe(samples,language='en',beam_size=beam,temperature=0.0,word_timestamps=True,vad_filter=False,condition_on_previous_text=False)
  ss=list(segments);elapsed=time.perf_counter()-t;h=words(''.join(s.text for s in ss));m=align(ref,h)
  m.update(beam=beam,hypothesis_words=len(h),caption_edit_ratio=m['edits']/len(ref),caption_exact_match_coverage=m['matching_reference_words']/len(ref),technical_anchor_presence={x:has_anchor(h,x) for x in ANCHORS},decode_s=round(elapsed,4),decode_rtf=round(elapsed/(END-START),6),segments=len(ss),mean_word_probability=statistics.mean(w.probability for s in ss for w in (s.words or [])),speech_source='English conference recording, not preferred Korean creator or actual YouTube stream')
  report['rows'].append(m)
  tmp=a.output.with_name('checkpoint.tmp');tmp.write_text(json.dumps(report,indent=2)+'\n');os.replace(tmp,a.output.with_name('checkpoint.json'))
  print(beam,m['caption_edit_ratio'],m['caption_exact_match_coverage'],m['technical_anchor_presence'],flush=True)
 report['status']='complete';a.output.write_text(json.dumps(report,indent=2)+'\n')
if __name__=='__main__':main()
