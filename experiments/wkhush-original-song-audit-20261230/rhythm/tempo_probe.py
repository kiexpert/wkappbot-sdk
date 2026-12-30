"""Controlled known-playback-rate parameter probe, aggregate only.

Reuse exact codec functions and original asset; compare source-aligned
self-agreement, not recognition accuracy. No real playback-rate estimation.
"""
import argparse
import collections
import json
import math
from pathlib import Path
import subprocess
import time
import audit

def run(song,codec,out,asset):
    import numpy as np
    audit.check(not out.exists(),"new output only")
    digest,size=audit.ASSETS[asset]
    audit.check(song.stat().st_size==size and audit.H(song.read_bytes())==digest,"exact original")
    c=audit.codec_subset(codec,np)
    baseline=None
    rows=[]
    for rate in [1.,1.5,3.]:
        cmd=["ffmpeg","-hide_banner","-loglevel","error","-i",str(song),"-ac","1","-ar","16000"]
        if rate==1.5:cmd+=["-af","atempo=1.5"]
        if rate==3.:cmd+=["-af","atempo=1.5,atempo=2"]
        cmd+=["-f","s16le","pipe:1"]
        raw=subprocess.run(cmd,capture_output=True,check=True).stdout
        x=np.frombuffer(raw,dtype="<i2").astype(np.float64)/32768
        d=len(x)/16000
        params={"win":max(40,round(400/rate)),"lo":math.floor(30/rate),
            "hi":math.ceil(100/rate),"step":max(1,round(5/rate)),"tol_frames":2./rate}
        t=time.perf_counter()
        fp=c["beat_fingerprint"](x,**params)
        g=c["fit_grid"](fp,0,d)
        audit.check(g is not None,"grid")
        events=c["detect_drum_hits"](fp,g,0,d)
        row={"rate":rate,"parameterization":params,"grid_active_fraction":g["active_frac"],
            "grid_status":audit.grid_status(g["active_frac"]),
            "candidate_counts":dict(collections.Counter(str(e["instr"]) for e in events)),
            "elapsed_seconds":time.perf_counter()-t}
        if baseline is None:baseline=events
        else:row["tempo_normalized_self_agreement"]=audit.temporal_agreement(baseline,events,rate)
        rows.append(row)
        print(json.dumps(row,sort_keys=True),flush=True)
    out.write_text(json.dumps({"asset":asset,"asset_sha256":digest,"codec_blob":audit.CODEC,
        "scope":"known-rate controlled parameterization, same-song self-agreement only; no ground truth or deployment",
        "results":rows},indent=2,sort_keys=True)+"\n")

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--run",action="store_true")
    p.add_argument("--asset",choices=audit.ASSETS,default="first")
    for k in ("song","codec","output"):p.add_argument("--"+k,type=Path)
    a=p.parse_args()
    if not a.run:p.print_help()
    elif not all((a.song,a.codec,a.output)):p.error("explicit paths required")
    else:run(a.song.resolve(),a.codec.resolve(),a.output.resolve(),a.asset)
