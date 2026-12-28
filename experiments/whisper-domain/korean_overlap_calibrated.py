"""Diagnose separator output scale, then calibrate shared amplitude without clean references."""
import argparse,json
from pathlib import Path
import numpy as np
import korean_overlap_separation as baseline


def calibrate(x,out):
    """Shared gain to restore input mixture RMS on reconstructed sum; no per-source amplification.

    Cancellation guard and peak cap apply without reference transcripts or source signals.
    """
    rms=baseline.rms
    target=rms(x); prerms=rms(out.sum(0)); rss=float(np.sqrt(sum(rms(z)**2 for z in out)))
    peak=float(np.max(np.abs(out)))
    if target==0 or peak==0:
        return np.zeros_like(out),0.
    gain=min(target/max(prerms,.1*rss,1e-20),.98/peak)
    return (out.astype('float64')*gain).astype('float32'),gain


def run(a):
    orig=baseline.inference;diagnostics=[]
    def wrapped(sess,x):
        out,t=orig(sess,x);y,g=calibrate(x,out)
        diagnostics.append({'ordinal':len(diagnostics)+1,'mixture_rms':baseline.rms(x),
        'before_stream_rms':[baseline.rms(z) for z in out], 'before_peak':float(np.max(np.abs(out))),
        'shared_gain':g,'after_stream_rms':[baseline.rms(z) for z in y],'after_peak':float(np.max(np.abs(y))),
        'after_summed_rms':baseline.rms(y.sum(0))})
        return y,t
    baseline.inference=wrapped
    try:res=baseline.run(a.parquet,a.model,a.separator,a.controls,a.manifest)
    finally:baseline.inference=orig
    res['calibration']='fixed shared gain restores observed mixture RMS on output sum, cancellation guard 0.1×root-sum-square channel RMS, peak cap0.98; no reference or transcript used; exact silence stays zero'
    res['diagnostics']=diagnostics
    return res

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--parquet',type=Path,required=True);p.add_argument('--model',type=Path,required=True);p.add_argument('--separator',type=Path,required=True);p.add_argument('--controls',type=Path,required=True);p.add_argument('--manifest',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();res=run(a);a.output.write_text(json.dumps(res,indent=2,sort_keys=True)+'\n')
