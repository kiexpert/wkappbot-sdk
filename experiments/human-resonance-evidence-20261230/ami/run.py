#!/usr/bin/env python3
"""Bounded AMI publisher near/far comparison. Explicit --run only, no raw retained."""
import argparse, hashlib, json, subprocess, urllib.request, urllib.parse

BASE='https://datasets-server.huggingface.co/rows?'
DS='edinburghcstr/ami'
OFFSET=0
COUNT=100
MAX_PAIRS=3
SR=16000

def get(url,limit):
    with urllib.request.urlopen(url,timeout=25) as r:
        if r.status!=200:raise RuntimeError(f'HTTP {r.status}')
        b=r.read(limit+1)
    if len(b)>limit:raise RuntimeError('response exceeds cap')
    return b

def rows(config):
    q=urllib.parse.urlencode(dict(dataset=DS,config=config,split='train',offset=OFFSET,length=COUNT))
    d=json.loads(get(BASE+q,3_000_000))
    return d['rows']
def key(x):
    a=x['row']
    return a['meeting_id'],a['speaker_id'],round(a['begin_time'],2),round(a['end_time'],2)
def sha(b):return hashlib.sha256(b).hexdigest()
def audio(x):
    a=x['row']
    src=a['audio'][0]['src']
    r=get(src,3_000_000)
    pcm=subprocess.run(['ffmpeg','-nostdin','-hide_banner','-loglevel','error','-i','pipe:0','-ac','1','-ar','16000','-f','s16le','pipe:1'],
                       input=r,stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True,timeout=15).stdout
    if len(pcm)>SR*2*20:raise RuntimeError('clip exceeds 20s cap')
    return np.frombuffer(pcm,dtype='<i2').astype(np.float64)/32768,{'row_idx':x['row_idx'],'audio_id':a['audio_id'],'mic':a['microphone_id'],'source_sha256':sha(r),'pcm_sha256':sha(pcm),'samples':len(pcm)//2}
def aligned(x,y):
    x=x-x.mean();y=y-y.mean()
    corr=signal.correlate(y,x,mode='full',method='fft')
    lags=signal.correlation_lags(len(y),len(x))
    ok=np.abs(lags)<=800
    lag=int(lags[ok][np.argmax(np.abs(corr[ok]))])
    if lag>=0:y=y[lag:]
    else:x=x[-lag:]
    n=min(len(x),len(y));x=x[:n];y=y[:n]
    gain=float(np.dot(x,y)/max(1e-20,np.dot(x,x)))
    rho=float(np.dot(x,y)/max(1e-20,np.linalg.norm(x)*np.linalg.norm(y)))
    residual=y-gain*x
    m=n//320
    xpow=np.mean(x[:m*320].reshape(m,320)**2,axis=1)
    ypow=np.mean(y[:m*320].reshape(m,320)**2,axis=1)
    rp=np.mean(residual[:m*320].reshape(m,320)**2,axis=1)
    quiet=xpow<=np.quantile(xpow,.2)
    faractive=ypow>np.quantile(ypow,.5)
    return {'cross_correlation_lag_samples':lag,'rho':round(rho,5),
      'gain':round(gain,5),'scalar_residual_fraction':round(float(np.sum(residual**2)/max(1e-20,np.sum(y**2))),5),
      'frames20ms':m,'near_bottom20_far_above_median':int(np.sum(quiet & faractive)),
      'log_power_correlation':round(float(np.corrcoef(np.log(xpow+1e-12),np.log(ypow+1e-12))[0,1]),5),
      'residual_power_fraction_p50':round(float(np.median(rp/np.maximum(ypow,1e-12))),5),
      'non_t0_class':'UNKNOWN'}
def run():
    global np,signal
    import numpy as np
    from scipy import signal
    a=rows('ihm');b=rows('sdm')
    aa={key(v):v for v in a};bb={key(v):v for v in b}
    same=sorted(set(aa)&set(bb))
    pairs=[k for k in same if 1.2<=k[3]-k[2]<=12][:MAX_PAIRS]
    out={'dataset':DS,'split':'train','offset':OFFSET,'count_each':COUNT,'matching_metadata_pairs':len(same),
      'license':'CC BY 4.0; University of Edinburgh and AMI consortium; https://groups.inf.ed.ac.uk/ami/download/',
      'pairs':[], 'interpretation':'Physical synchronized near/far channels; fitted residual also includes mic response, noise and other talkers. No clean impulse response, direct path, t0 or non-t0 verified label.'}
    for k in pairs:
        x,xm=audio(aa[k]);y,ym=audio(bb[k])
        out['pairs'].append({'meeting':k[0],'speaker':k[1],'begin_s':k[2],'end_s':k[3],
                         'near':xm,'far':ym,'metrics':aligned(x,y)})
    print(json.dumps(out,ensure_ascii=False,indent=2))
if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run',action='store_true', help='explicit publisher acquisition and analysis (max 3 pairs)')
    args=parser.parse_args()
    if args.run:run()
    else:parser.print_help()
