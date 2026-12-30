"""Aggregate review of an authorized original song, no music reconstruction.

Exact existing beat/drum functions plus native numeric trackers. Full WSSC1
entrypoint is unavailable: unpublished remix_lib and score/stem truth absent.
Noargs help, --run explicit existing exact original asset. No audio, melody,
lyrics, note/timestamp sequence or waveform exported.
"""
import argparse
import ast
import collections
import hashlib
import json
import math
from pathlib import Path
import re
import subprocess
import time

ASSETS={
    "first": ("01fa7f1bdae2728c91f9b2053e1bb546495c5f8cc4340d2f8b9b46ecf58eee63",2894720),
    "second": ("573109cc5d1adaeb4d5620ffca9214b86c53c05f7ef761894a8991234f59c7f9",2891264),
}
CODEC="7567f4d20d4daf10d79326ca9f51d1d69912e958"
CLI="db58ed94da8375696404a145aad221c2502934beb85ba058878cfdfb00420f30"
READER="b6c3039315486398874717e6c8baeb9ee9884641617bf5ee321ca7720d9af700"
H=lambda b:hashlib.sha256(b).hexdigest()

def check(ok,why):
    if not ok:raise ValueError(why)

def codec_subset(path,np):
    raw=path.read_bytes()
    check(hashlib.sha1(b"blob "+str(len(raw)).encode()+b"\0"+raw).hexdigest()==CODEC,"exact source blob")
    tree=ast.parse(raw)
    # Exact original definitions, not a port or substitute. Exclude only
    # unpublished dependency import and unused unrelated parts of module.
    fn={"band_flux","beat_fingerprint","spectral_band_ratio","fit_grid","detect_drum_hits"}
    constants={"SR","HOP","NFFT_FRAME","HANN","FREQ","BANDS"}
    body=[]
    for node in tree.body:
        if isinstance(node,ast.FunctionDef) and node.name in fn:
            body.append(node)
        elif isinstance(node,ast.Assign) and len(node.targets)==1 and isinstance(node.targets[0],ast.Name) and node.targets[0].id in constants:
            body.append(node)
    check(len(body)==len(fn)+len(constants),"exact independent subset")
    ns={"np":np,"math":math}
    exec(compile(ast.Module(body=body,type_ignores=[]),str(path),"exec"),ns)
    return ns

def get_native(cli,reader,pcm):
    start=time.perf_counter()
    p=subprocess.run([str(cli),"--shorthand","--jsonl","--phase0","--fingerprints","--stdin","--fast"],
        input=pcm,capture_output=True,check=True)
    sec=time.perf_counter()-start
    rows=[json.loads(x) for x in p.stdout.splitlines()]
    m=re.search(r"rows=(\d+) \(syl=(\d+) rej=(\d+) echo=(\d+) tempo=(\d+) ended=(\d+)\) audio=([0-9.]+)s stop=eof",p.stderr.decode())
    check(m is not None,"native EOF ledger")
    n,syl,rej,echo,tempo,ended=map(int,m.groups()[:6])
    check(n==len(rows) and [x["seq"] for x in rows]==list(range(n)) and
          abs(float(m.group(7))-len(pcm)/32000)<0.0051 and
          ended==int(bool(syl)) and (not ended or rows[-1]["status"]=="ended"),"native row/terminal ledger")
    start=time.perf_counter()
    p=subprocess.run([str(reader)],input=pcm,capture_output=True,check=True)
    elapsed=time.perf_counter()-start
    r=[json.loads(x) for x in p.stdout.splitlines()]
    m=re.search(r"native_spawned=(\d+) emitted_records=(\d+)",p.stderr.decode())
    check(m and int(m[2])==len(r),"native candidate ledger")
    return dict(cli_config="default lattice5_echo_on, tempo_adapt off; phase0/fingerprints on",reader_config="Android n_words=5 echo_shadow=1 tempo_adapt=1 max_tracks=1024 max_echo_tracks=1024",cli_rows=n,syllable_events=syl,rejected_events=rej,echo_events=echo,
        tempo_events=tempo,terminal_rows=ended,provisional_spawned=int(m[1]),
        provisional_records=len(r),cli_seconds=sec,reader_seconds=elapsed)

def grid_status(active_fraction):
    check(math.isfinite(active_fraction) and 0<=active_fraction<=1,"grid active fraction")
    return "FALLBACK_HYPOTHESES_ONLY" if active_fraction==0 else "UNVERIFIED_HYPOTHESES"

def summarize_grid(c,x,np):
    start=time.perf_counter()
    fp=c["beat_fingerprint"](x)
    seconds=len(x)/16000
    g=c["fit_grid"](fp,0,seconds)
    check(g is not None,"no beat-grid estimates")
    events=c["detect_drum_hits"](fp,g,0,seconds)
    counts=collections.Counter(str(e["instr"]) for e in events)
    # Coarse section robustness, no exact sequence or note values exported.
    local=collections.Counter();active=[]
    for t0 in range(0,int(math.ceil(seconds)),20):
        t1=min(seconds,t0+20)
        g0=c["fit_grid"](fp,t0,t1)
        if g0:
            active.append(g0["active_frac"])
            local.update(str(e["instr"]) for e in c["detect_drum_hits"](fp,g0,t0,t1))
    return (dict(global_grid_active_fraction=g["active_frac"],grid_status=grid_status(g["active_frac"]),median_grid_z=g["z_median"],
            global_drum_candidates={k:counts[k] for k in ("0","1","2")},
            local20_drum_candidates={k:local[k] for k in ("0","1","2")},
            local20_median_active_fraction=float(np.median(active)) if active else None,
            source_algorithm_seconds=time.perf_counter()-start),events)

def temporal_agreement(a,b,rate):
    # One-to-one timing agreement of the same track diagnostic under
    # tempo transform, not truth. At most one match per original event.
    matches=0
    for k in (0,1,2):
        aa=sorted(x["time_s"] for x in a if x["instr"]==k)
        bb=sorted(x["time_s"]*rate for x in b if x["instr"]==k)
        i=j=0
        while i<len(aa) and j<len(bb):
            d=bb[j]-aa[i]
            if abs(d)<=0.08:
                matches+=1;i+=1;j+=1
            elif d<0:j+=1
            else:i+=1
    precision=matches/len(b) if b else 0
    recall=matches/len(a) if a else 0
    return dict(matched=matches,baseline_candidates=len(a),variant_candidates=len(b),
                self_precision=precision,self_recall=recall,
                self_f1=2*precision*recall/(precision+recall) if precision+recall else 0,
                tolerance_source_ms=80)

def run(song,codec,cli,reader,out,asset):
    import numpy as np
    check(not out.exists(),"new output only")
    digest,size=ASSETS[asset]
    check(song.stat().st_size==size and H(song.read_bytes())==digest,"authorized asset exact bytes")
    check(H(cli.read_bytes())==CLI and H(reader.read_bytes())==READER,"native binary pins")
    c=codec_subset(codec,np)
    report=dict(schema="theme-song-aggregate-review-v1",asset=asset,asset_sha256=digest,asset_size=song.stat().st_size,
        source_url="https://github.com/kiexpert/wkappbot-sdk/releases/tag/theme-song-wkhush-1024-v1",
        codec_blob=CODEC,cli_sha256=CLI,reader_sha256=READER,
        recognized_truth="unavailable: no independent instrument stems/score; no reported recognition accuracy",
        scope="Exact restricted source functions only; no full WSSC1 run or reproduction, no lexical/pitch export",
        numpy=np.__version__,results=[])
    prior=None
    for rate in [1.,1.5,3.]:
        cmd=["ffmpeg","-hide_banner","-loglevel","error","-i",str(song),"-ac","1","-ar","16000"]
        if rate==1.5:cmd.extend(["-af","atempo=1.5"])
        elif rate==3.:cmd.extend(["-af","atempo=1.5,atempo=2"])
        cmd.extend(["-f","s16le","pipe:1"])
        pcm=subprocess.run(cmd,capture_output=True,check=True).stdout
        x=np.frombuffer(pcm,dtype="<i2").astype(np.float64)/32768
        grid,events=summarize_grid(c,x,np)
        native=get_native(cli,reader,pcm)
        row=dict(rate=rate,samples=len(x),duration=len(x)/16000,grid=grid,native=native,
            tempo_transform=("none" if rate==1 else "atempo=1.5" if rate==1.5 else "atempo=1.5,atempo=2"))
        if prior is None:prior=events
        else:row["tempo_normalized_self_agreement"]=temporal_agreement(prior,events,rate)
        report["results"].append(row)
        print(json.dumps(row,sort_keys=True),flush=True)
    out.write_text(json.dumps(report,indent=2,sort_keys=True)+"\n")

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--run",action="store_true")
    p.add_argument("--asset",choices=ASSETS,default="first")
    for n in ("song","codec","cli","reader","output"):p.add_argument("--"+n,type=Path)
    a=p.parse_args()
    if not a.run:p.print_help()
    elif not all((a.song,a.codec,a.cli,a.reader,a.output)):p.error("explicit paths required")
    else:run(a.song.resolve(),a.codec.resolve(),a.cli.resolve(),a.reader.resolve(),a.output.resolve(),a.asset)
