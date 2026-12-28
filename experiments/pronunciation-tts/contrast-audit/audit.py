"""R1 synthetic six-tempo stored feature contrast audit; no ASR, no audio, no fit."""
import argparse
import hashlib
import itertools
import json
import math
import sqlite3
from pathlib import Path
import numpy as np

DB_SHA = 'cedf950525e1640c7569aec924d985073077c7cc9f34105e55cc9320bb3903b0'
CP = range(44032, 55204)
SPEEDS = ('0.75','1.0','1.5','2.0','3.0','4.0')
# Stored centroid components and radii rounded to 5 decimals; conservative slack.
EPS = 0.00003
SHAPES = ((24,12),(8,12))
# Unicode indices in Hangul algorithmic decomposition order. Labels are intended
# spelling contrasts, not observed or independently confirmed phoneme labels.
FAMILIES = {
    'onset_plain_tense_aspirated': (0, ((0,1,15),(3,4,16),(7,8,17),(12,13,14),(9,10))),
    'vowel_near_spelling': (1, ((1,5),(3,7),(10,11,15),(8,4),(13,18),(20,16))),
    'coda_representative': (2, ((0,1,4,7,8,16,17,21),)),
    'coda_same_class_spelling': (2, ((1,2,24),(7,19,20,22,23,25,27),(17,26))),
}
def sha(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f,'sha256').hexdigest()

def decompose(cp):
    n=cp-44032
    return (n//588,(n//28)%21,n%28)

def compose(parts):
    a,b,c=parts
    return 44032+588*a+28*b+c

def group(hashval):
    # 25% holdout by exact source waveform hash, no fit and no retuning.
    return 'holdout' if int(hashval[:2],16)<64 else 'development'

def load(path):
    if sha(path)!=DB_SHA: raise ValueError('unapproved DB bytes')
    rows={}
    conn=sqlite3.connect(path.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
    try:
        if conn.execute('pragma integrity_check').fetchone()!=('ok',): raise ValueError('sqlite integrity')
        sql='select cp,text,source_hash,mfcc_median,landmark_median,provenance,human_verified,valid_tempos,status,tempo_delta from stable_candidate'
        for cp,txt,source,vm,vl,prov,human,n,status,d in conn.execute(sql):
            if cp not in CP or cp in rows or txt!=chr(cp) or len(source)!=64 or source.lower()!=source:
                raise ValueError('source inventory')
            int(source,16)
            if prov!='SAME_SOURCE_SYNTHETIC_TEMPO' or human!=0 or (n,status) not in ((6,'SIX_TEMPOS'),(5,'FIVE_TEMPOS')):
                raise ValueError('provenance/status')
            med=tuple(np.asarray(json.loads(v),dtype=np.float64) for v in (vm,vl))
            if any(v.shape!=shape or not np.isfinite(v).all() for v,shape in zip(med,SHAPES)):
                raise ValueError('invalid centroid')
            raw=json.loads(d)
            if set(raw)!=set(SPEEDS if n==6 else SPEEDS[:-1]): raise ValueError('tempo coverage')
            if any(len(x)!=2 or any(not math.isfinite(v) or v<0 for v in x) for x in raw.values()):
                raise ValueError('invalid radii')
            rows[cp]=(source,med,raw)
    finally: conn.close()
    if set(rows)!=set(CP): raise ValueError('incomplete DB')
    return rows

def contrast_pairs():
    for name,(axis,groups) in FAMILIES.items():
        pairs=set()
        for cp in CP:
            parts=list(decompose(cp))
            for g in groups:
                if parts[axis] not in g: continue
                for v in g:
                    if v<=parts[axis]: continue
                    other=parts.copy(); other[axis]=v
                    pairs.add((cp,compose(other)))
        yield name, sorted(pairs)

def unrelated(rows):
    # One deterministic all-three-different comparison per source-label;
    # no distance-dependent selection; separate by source split.
    result=set()
    pools={k:[cp for cp in CP if group(rows[cp][0])==k] for k in ('development','holdout')}
    for pool in pools.values():
        for cp in pool:
            n=int(hashlib.sha256(f'contrast-control-v1:{cp}'.encode()).hexdigest()[:16],16)%len(pool)
            for step in range(len(pool)):
                other=pool[(n+step)%len(pool)]
                if all(x!=y for x,y in zip(decompose(cp),decompose(other))):
                    result.add(tuple(sorted((cp,other)))); break
    return sorted(result)

def pair_witness(a,b):
    # L1 distances to stored feature medians, radii from measured tempo_delta.
    # Positive separation certifies only the observed feature pair cannot coincide;
    # failure is inconclusive, never a decoded error or actual confusion.
    _,ma,ra=a; _,mb,rb=b
    dist=[float(np.mean(abs(x-y))) for x,y in zip(ma,mb)]
    witness={}
    for speed in SPEEDS:
        if speed in ra and speed in rb:
            witness[speed]=[d-x-y-EPS for d,x,y in zip(dist,ra[speed],rb[speed])]
    if ra and rb:
        witness['any_observed_speed']=[d-max(v[i] for v in ra.values())-max(v[i] for v in rb.values())-EPS for i,d in enumerate(dist)]
    return dist,witness

def analyze(rows):
    output={}
    pairs=dict(contrast_pairs())
    pairs['unrelated_control']=unrelated(rows)
    for name,items in pairs.items():
        result={'total_pairs':len(items),'cross_split_omitted':0}
        for split in ('development','holdout'):
            result[split]={'pairs':0,'same_source_hash':0,'exact_mfcc_centroid':0,'exact_landmark_centroid':0,
                           'distance':[], 'witness':{s:[0,0,0] for s in SPEEDS+('any_observed_speed',)}}
        for cp,other in items:
            a,b=rows[cp],rows[other]
            ga,gb=group(a[0]),group(b[0])
            if ga!=gb:
                result['cross_split_omitted']+=1; continue
            r=result[ga];r['pairs']+=1;r['same_source_hash']+=int(a[0]==b[0])
            distance,witness=pair_witness(a,b)
            r['distance'].append(distance)
            r['exact_mfcc_centroid']+=int(distance[0]==0)
            r['exact_landmark_centroid']+=int(distance[1]==0)
            for speed,margins in witness.items():
                counts=r['witness'][speed]; counts[0]+=1
                counts[1]+=int(margins[0]>0); counts[2]+=int(margins[1]>0)
        for split in ('development','holdout'):
            r=result[split]; distances=r.pop('distance')
            r['median_l1_distance']=np.round(np.median(distances,axis=0),6).tolist() if distances else None
            for speed,counts in r['witness'].items():
                r['witness'][speed]=dict(eligible=counts[0],positive_mfcc=counts[1],positive_landmark=counts[2])
        output[name]=result
    groups={k:{rows[cp][0] for cp in CP if group(rows[cp][0])==k} for k in ('development','holdout')}
    return {'source_db_sha256':DB_SHA,'numpy_version':np.__version__,'scope':'stored synthetic feature summaries only; no fit; no audio or ASR',
            'source_groups':{k:len(v) for k,v in groups.items()},
            'labels':{k:sum(group(rows[cp][0])==k for cp in CP) for k in groups},
            'source_group_intersection':len(groups['development']&groups['holdout']),
            'rounding_slack':EPS,'valid_views':sum(len(r[2]) for r in rows.values()),
            'families':output}

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--db',type=Path,required=True);p.add_argument('--output',type=Path,required=True)
    a=p.parse_args()
    if a.output.exists():raise FileExistsError(a.output)
    result=analyze(load(a.db))
    a.output.write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n')
