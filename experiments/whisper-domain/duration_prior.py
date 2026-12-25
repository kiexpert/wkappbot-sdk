"""Review-only synthetic isolated-prompt total-duration prior; never an ASR gate."""
import argparse, collections, hashlib, json, math, sqlite3, statistics
from pathlib import Path
DB_SHA='96302ee7a0cf4cfe2566fd2fa86c0dd66e869c3c942f330f988e8a89fb0fca88'
SIX_SHA='cedf950525e1640c7569aec924d985073077c7cc9f34105e55cc9320bb3903b0'
ORIGINAL_SHA='37114d3ae9b10e0b4f87a89f31884b043d29d32e5742695736dba8027eb505bc'
MODE_RATE={'normal':1.,'whisper':1.,'fast1.5_pitch_preserved':1.5}

def sha(p): return hashlib.sha256(p.read_bytes()).hexdigest()
def quantiles(v):
    v=sorted(v); n=len(v)
    def q(p):
        i=(n-1)*p; a=int(i); b=min(a+1,n-1)
        return round(v[a]+(v[b]-v[a])*(i-a),3)
    return dict(n=n,min=q(0),p05=q(.05),p25=q(.25),median=q(.5),p75=q(.75),p95=q(.95),max=q(1))

def penalty(ms, expected, *, mode, tempo, observed_kind):
    """Finite bounded advisory score, neutral when uncertain; no candidate deletion."""
    if mode not in MODE_RATE or observed_kind!='ISOLATED_TOTAL' or tempo!=MODE_RATE[mode]: return 0.
    if not isinstance(ms,(float,int)) or not isinstance(expected,(float,int)) or not all(math.isfinite(x) and x>0 for x in (ms,expected)): return 0.
    # Wide factor 2 tolerance; no transfer to human whisper or shifted tempo.
    return min(.10,max(0.,math.log2(max(ms/expected,expected/ms))-1.)*.05)

def rerank(rows, *, ms,mode,tempo,observed_kind):
    # Higher original score remains better; duration cannot authorize acceptance.
    out=[dict(r,duration_penalty=penalty(ms,r.get('expected_ms'),mode=mode,tempo=tempo,observed_kind=observed_kind)) for r in rows]
    return sorted(out,key=lambda r:(-(r['score']-r['duration_penalty']),r['cp']))

def audit(db,six,original,rawroot,natural=None):
    if (sha(db),sha(six),sha(original))!=(DB_SHA,SIX_SHA,ORIGINAL_SHA): raise ValueError("unapproved duration audit database")
    c=sqlite3.connect(f'file:{db}?mode=ro',uri=True); orig=sqlite3.connect(f'file:{original}?mode=ro',uri=True); s=sqlite3.connect(f'file:{six}?mode=ro',uri=True)
    grouped=collections.defaultdict(list); durations={}; hs=set(); fields=collections.Counter(); orig_stale=collections.Counter(); keys=collections.Counter()
    for cp,mode,count,meta,h,v in c.execute('select cp,mode,sample_count,metadata,wav_sha256,verified from candidate'):
        m=json.loads(meta);assert v==0 and m['sample_rate']==16000 and m['sample_count']==count and count>0
        d=1000*count/16000; grouped[mode].append(d); durations[cp,mode]=d;hs.add(h)
        for k in m: keys[mode,k]+=1
        for k in ('active_samples','active_duration','active_duration_ms','phoneme_alignment','phoneme_durations'):
            fields[mode,k]+=int(k in m)
    for mode,count,meta in orig.execute('select mode,sample_count,metadata from candidate'):
        m=json.loads(meta)
        orig_stale[mode,'missing']+=int('sample_count' not in m)
        orig_stale[mode,'different']+=int('sample_count' in m and m['sample_count']!=count)
    cols=[r[1] for r in s.execute('pragma table_info(stable_candidate)')]
    n,status=s.execute('select count(*),sum(valid_tempos) from stable_candidate').fetchone()
    exact=total=0
    for p in rawroot.rglob('*.wav'):
        total+=1;exact+=sha(p) in hs
    ratio=[durations[cp,'fast1.5_pitch_preserved']/durations[cp,'normal'] for cp in range(44032,55204)]
    wr=[durations[cp,'whisper']/durations[cp,'normal'] for cp in range(44032,55204)]
    result={'source':{'normalization_db_sha256':DB_SHA,'original_runner_sha256':ORIGINAL_SHA,'six_tempo_db_sha256':SIX_SHA,'original_run':51696141265,'six_tempo_run':51699879462},'scope':'all rows isolated synthetic prompts, not human, total duration includes silence/padding, no phoneme boundaries, no biological limits', 'mode_total_ms':{k:quantiles(v) for k,v in grouped.items()},'fast_over_normal_total_ratio':quantiles(ratio),'whisper_variant_over_normal_total_ratio':quantiles(wr),'original_redundant_metadata_sample_count_audit':{m:{k:orig_stale[m,k] for k in ('missing','different')} for m in grouped},'active_alignment_field_counts':{m:{k:fields[m,k] for k in ('active_samples','active_duration','active_duration_ms','phoneme_alignment','phoneme_durations')} for m in grouped},'six_tempo':{'syllables':n,'valid_views':status,'possible_views':6*n,'status_counts':dict(s.execute('select status,count(*) from stable_candidate group by status')),'columns':cols,'duration_observations':0,'note':'tempo_delta stores feature divergences, not times; 45 missing 4x views are marked too_short_active by upstream.'},'available_local_waveform_candidates':{'total':total,'same_runner_hash_matches':exact},'human_verified':0,'review_prior':'isolated synthetic total only; unknown mode/activity/speed neutral; never exclude or accept solely on duration'}
    if natural is not None:
        expected='ec7df8febb533a27e9102e00051530a907345f290fc7651a190d3d6cbfff58e9'
        if sha(natural)!=expected: raise ValueError("unapproved natural duration control")
        n=json.loads(natural.read_text())
        result['natural_control']={'prior_report_sha256':expected,'parquet_sha256':n['parquet_sha256'],'clips':len(n['rows']),'total_ms_per_transcript_alnum_character':quantiles([1000*r['duration_s']/r['reference_chars'] for r in n['rows']]),'utterance_total_ms':quantiles([1000*r['duration_s'] for r in n['rows']]),'scope':'existing public Zeroth Korean NORMAL read speech, 8 utterances, no forced alignment; includes pauses and non-Hangul alnum; not per phoneme or syllable duration'}
    return result
if __name__=='__main__':
    p=argparse.ArgumentParser(); p.add_argument('--db',type=Path,required=True);p.add_argument('--six',type=Path,required=True);p.add_argument('--original',type=Path,required=True);p.add_argument('--rawroot',type=Path,required=True);p.add_argument('--natural',type=Path);p.add_argument('--out',type=Path,required=True);a=p.parse_args();a.out.write_text(json.dumps(audit(a.db,a.six,a.original,a.rawroot,a.natural),indent=2,sort_keys=True)+'\n')
