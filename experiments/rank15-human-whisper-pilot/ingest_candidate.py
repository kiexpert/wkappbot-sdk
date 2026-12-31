"""CC BY 4.0 human whisper acoustic observations; no inferred lexical answer."""
import glob, pathlib, wave, json, sqlite3, hashlib, shutil, math, re, collections
import sys
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "rank15-expansion"))
from rank15_core import sketch,valid_sequence,pack_codes
root=pathlib.Path('.')
source='https://huggingface.co/datasets/hey-lemon/streaming-dictation-asr'
revision='1aa347ee84acd5f8c83e8d0e23532c2e170062b6'
orig=root/'main_pool.sqlite'
dest=root/'main_pool-candidate.sqlite'
if not dest.exists(): shutil.copy2(orig,dest)
sha=lambda x:hashlib.sha256(x).hexdigest()
assert sha(orig.read_bytes())=='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
conn=sqlite3.connect(dest)
conn.execute('PRAGMA busy_timeout=15000')
conn.execute('PRAGMA journal_mode=WAL')
sql='INSERT OR IGNORE INTO tokens(sha256,lang,label,mode,noise,speed,stretch_kind,source,synth_ver,round,tags,frames_blob,created_at,origin,origin_row,code_count,frames_sha256,pcm_sha256,rate_requested,rate_observed,extra) VALUES ('+','.join('?'*21)+')'
rows=[]; stats=collections.Counter(); seen=set()
for stem in sorted({p.name.rsplit('-',1)[0] for p in root.glob('runs/*-lattice5_echo_on.ndjson')}):
 clip,rate=stem.rsplit('-',1);rate=rate.rstrip('x')
 wav=root/'audio'/f'{clip}.wav' if rate=='1' else root/'runs'/f'{stem}.wav'
 with wave.open(str(wav)) as w:
  assert (w.getnchannels(),w.getsampwidth(),w.getframerate())==(1,2,16000)
  pcm=w.readframes(w.getnframes())
 positions=collections.defaultdict(set)
 for cfg in ('baseline_echo_off','lattice5_echo_on'):
  for line in open(root/'runs'/f'{stem}-{cfg}.ndjson'):
   r=json.loads(line)
   if r['kind']!='syllable' or r['status']!='active':continue
   sample=round(r['t0_ms']*16)
   if 0<=sample<len(pcm)//2:positions[sample].add(cfg)
    # Candidate windows are not exact phoneme boundaries.
 starts=sorted(positions)
 for i,start in enumerate(starts):
  end=min(start+6400,starts[i+1] if i+1<len(starts) else len(pcm)//2,len(pcm)//2)
  lo=max(0,start-320)
  if end-lo<512:stats['too_short']+=1;continue
  chunk=pcm[lo*2:end*2]
  ph=sha(chunk)
  if (clip,rate,ph) in seen:stats['duplicate_pcm']+=1;continue
  seen.add((clip,rate,ph))
  codes=sketch(chunk)
  if not valid_sequence(codes):stats['empty_or_invalid']+=1;continue
  b=pack_codes(codes);h=sha(b)
  origin='HUMAN_WHISPER_HEYLEMON_1aa347ee'
  origin_row=len(rows)
  key=sha('\x1f'.join(['en-us','unknown','whisper','clean',rate,'none' if rate=='1' else 'atempo',h,origin,str(origin_row)]).encode())
  tags=['무노이즈','noise:unmeasured','human','source-described-whisper','unverified','candidate-only','no-lexical-label','CC-BY-4.0','same-speaker','onset-window']
  extra=dict(dataset=source,revision=revision,clip=clip,rate=rate,onset_sample=start,window_start=lo,window_end=end,configs=sorted(positions[start]),label_status='unknown',license='CC BY 4.0',attribution='Hey Lemon / Streaming Dictation ASR',noise_status='no augmentation; natural noise unmeasured',exact_syllable_alignment=False,hits=0)
  rows.append((key,'en-us','unknown','whisper','clean',rate,'none' if rate=='1' else 'atempo','hey-lemon-human','none','human-whisper-pilot',json.dumps(tags,ensure_ascii=False),b,'2026-12-31T16:15:00Z',origin,origin_row,len(codes),h,ph,float(rate),None,json.dumps(extra,ensure_ascii=False)))
  stats[rate]+=1
before=conn.execute('SELECT count(*) FROM tokens').fetchone()[0]
conn.executemany(sql,rows);conn.commit()
after=conn.execute('SELECT count(*) FROM tokens').fetchone()[0]
conn.executemany(sql,rows);conn.commit()
assert conn.execute('SELECT count(*) FROM tokens').fetchone()[0]==after
conn.execute('ATTACH DATABASE ? AS original',(str(orig.resolve()),))
old=conn.execute('SELECT count(*) FROM original.tokens').fetchone()[0]
assert old==114575
assert conn.execute('SELECT count(*) FROM (SELECT * FROM original.tokens EXCEPT SELECT * FROM main.tokens)').fetchone()[0]==0
assert conn.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
stats.update({'original':old,'new_rows':after-old,'added_this_run':after-before,'final':after,'code_positions':sum(r[15] for r in rows),'verified_labels':0})
print(json.dumps(stats,ensure_ascii=False));open('candidate-summary.json','w').write(json.dumps(stats,indent=2))
conn.close()
