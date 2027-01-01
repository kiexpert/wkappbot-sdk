"""Controlled convolution of actual CC0 speech with actual dEchorate SOFA RIR.

Research only. Noargs help; --run consumes the two pinned RIRs and one
pre-established speech receipt. All human PCM and convolved signals in memory.
No real field pairing, no labels/hits/bit15 inference, no raw output.
"""
import argparse
import hashlib
import json
import pathlib
import re
import subprocess
import sys
import urllib.request

H=lambda b:hashlib.sha256(b).hexdigest()
ANNOT="1c2810a2dc3870c75276a4b954c36b884e31b291483190634b2030040061317e"
ROOMS={
    "A":("dEchorate_room000000_src1_arr1_mics1-5.sofa","26a76bbafb80af0dc29a6838ae9d8fdc4846249c8a4e60a2ef87d13b87496b07"),
    "B":("dEchorate_room000001_src1_arr1_mics1-5.sofa","53b0807a35cce74ea589e4dd1fe55310c9b13ecd9317ecc78d176119385a3c0d"),
}
SPEECH="7f7984d9d719400d78c1761eb1784009a830faa598a80531788712bb333ac16c"
PCM="e67338f9a34477b273055994d7aa9713aa607e3c4c672aab2bbd5aaba32171a1"
RANK="be461c0626e004a6b316e39c6c6fbe0a15f6b043cc2e698413696362f5f7d00c"
EXTRACTOR="a4ea4ad21627554416d493d0aeb4e0330c14fe61"
BINARY="db58ed94da8375696404a145aad221c2502934beb85ba058878cfdfb00420f30"
READER="b6c3039315486398874717e6c8baeb9ee9884641617bf5ee321ca7720d9af700"

def check(condition,message):
    if not condition:raise ValueError(message)

def db(x,np):
    return float(10*np.log10(max(x,1e-24)))

def energy(x,np):
    return float(np.dot(x,x))

def summarize_native(binary,reader,pcm):
    p=subprocess.run([str(binary), "--shorthand","--jsonl","--phase0","--fingerprints","--stdin","--fast"],
        input=pcm,stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True)
    events=[json.loads(x) for x in p.stdout.splitlines()]
    active=[x for x in events if x["kind"]=="syllable" and x["status"]=="active"]
    # Actual pipe emits an ended row only if it has an accepted syllable.
    # Verify normal EOF, complete input and exact row count even if quiet.
    stderr=p.stderr.decode("utf-8")
    m=re.search(r"rows=(\d+) \(syl=(\d+) rej=(\d+) echo=(\d+) tempo=(\d+) ended=(\d+)\) audio=([0-9.]+)s stop=eof",stderr)
    check(m is not None,"native EOF ledger")
    rows,syl,rej,echo,tempo,ended=map(int,m.groups()[:6])
    check(abs(float(m.group(7))-len(pcm)/32000)<=0.0051 and rows==len(events)
          and syl==len(active) and ended==int(bool(active))
          and (not ended or events[-1]["status"]=="ended")
          and [x["seq"] for x in events]==list(range(len(events))),"terminal stream ledger")
    result=dict(active=len(active),echo_suppressed=sum(x.get("echo_suppressed",False) for x in events),
        rejected=sum(x["kind"]=="rejected" for x in events),first_active_ms=(active[0]["ts_ms"] if active else None), ended=ended)
    p=subprocess.run([str(reader)],input=pcm,stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True)
    records=[json.loads(line) for line in p.stdout.splitlines()]
    result.update(provisional_records=len(records),first_provisional_ms=(records[0][1] if records else None))
    return result

def run(ir_dir,root,receipt,reader,out):
    import collections
    import h5py
    import numpy as np
    from scipy.signal import resample_poly,fftconvolve
    import scipy
    check(not out.exists(),"new output only")
    corepath=root/"rank15_core.py";raw=corepath.read_bytes()
    check(hashlib.sha1(b"blob "+str(len(raw)).encode()+b"\0"+raw).hexdigest()==EXTRACTOR,"extractor pin")
    sys.path.insert(0,str(root))
    import rank15_core as core
    binary=root/"wkhush"
    check(H(binary.read_bytes())==BINARY and H(reader.read_bytes())==READER,"native pins")
    af=ir_dir/"dEchorate_annotations.h5"
    check(H(af.read_bytes())==ANNOT,"annotation pin")
    with h5py.File(af,"r") as a:
        src=a["sources_directional_position"][:,0]
        mics=a["microphones"][:,:5].T
        times=a["echo_toa"][:,:5,0]
        walls=a["echo_wall"][:,:5,0]
    check(times.shape==(7,5) and np.all(walls[0]==b"d"),"annotation rows")
    rooms={}
    for room,(name,pin) in ROOMS.items():
        path=ir_dir/name
        check(H(path.read_bytes())==pin,"IR pin")
        with h5py.File(path,"r") as f:
            check(f.attrs["Title"].decode()==name[:-5],"SOFA Title")
            license=f.attrs["License"].decode()
            check("MIT License" in license,"SOFA license")
            check(np.array_equal(f["SourcePosition"][0],src) and
                np.array_equal(f["ReceiverPosition"][:,:,0],mics),"geometry alignment")
            check(f["Data.SamplingRate"][0]==48000 and np.all(f["Data.Delay"][:]==0),"sample rate/delay")
            ir=f["Data.IR"][0]
            check(ir.shape==(5,48000) and np.isfinite(ir).all(),"IR data")
            rooms[room]={"ir":ir,"license":license,"room_description":f.attrs["RoomDescription"].decode()}
    rec=json.loads(receipt.read_text())["source"]
    check(rec["license"]=="CC0-1.0" and rec["source_sha"]==SPEECH,"human source pin")
    req=urllib.request.Request(rec["audio_url"],headers={"User-Agent":"WkHush-research/1.0 (bounded licensed speech validation)"})
    with urllib.request.urlopen(req,timeout=35) as f:
        raw=f.read(rec["bytes"]+1)
    check(len(raw)==rec["bytes"] and H(raw)==SPEECH,"media pin")
    pcm=subprocess.run(["ffmpeg","-hide_banner","-loglevel","error","-i","pipe:0","-ac","1","-ar","16000","-f","s16le","pipe:1"],input=raw,stdout=subprocess.PIPE,check=True).stdout
    del raw
    check(H(pcm)==PCM and H(core.pack_codes(core.sketch(pcm)))==RANK,"source PCM/rank pin")
    signal=np.frombuffer(pcm,dtype="<i2").astype(np.float64)/32768
    output=dict(schema="dechorate-controlled-early-review-v1",
        provenance={"dataset":"dEchorate","paper":"https://doi.org/10.1186/s13636-021-00229-0",
            "original_data":"https://zenodo.org/records/4626590","original_license":"CC BY 4.0",
            "sofa_source":"https://sofacoustics.org/data/database/dechorate/",
            "embedded_sofa_license":rooms["A"]["license"],"annotation_sha256":ANNOT,
            "human_source_url":rec["source_url"],"human_source_license":rec["license"],
            "human_source_attribution":rec["attribution"],"human_source_sha256":SPEECH,
            "source_pcm_sha256":PCM,"source_rank_sha256":RANK},
        proof={"native_binary_sha256":BINARY,"native_reader_sha256":READER,"rank15_git_blob":EXTRACTOR,
            "numpy":np.__version__,"scipy":scipy.__version__,"h5py":h5py.__version__},
        interpretation="Single actual isolated speech source; measured IR controlled convolution, not a field paired recording. No classification truth for overlapping frames. RoomDescription shared/mismatched; identify files A/B only. Direct-front and annotation windows are operational masks, not individually separated physical paths.",
        verified_hits=0,product_qualified=False,observations=[])
    for room,(fname,pin) in ROOMS.items():
        ir=rooms[room]["ir"]
        for mic in range(5):
            # Work at native 48kHz for exact annotation windows; overlapping reflection
            # candidate windows are unioned, never separated or assigned wall labels.
            h=ir[mic]
            indices=np.rint(times[:,mic]*48000).astype(int)
            direct=int(np.argmax(np.abs(h)))
            check(abs(direct-indices[0])<=3,"direct arrival differs from annotations")
            cut=indices[0]+60 # +1.25 ms, well before first annotated reflection
            check(cut<min(indices[1:])-36,"front/echo masks overlap")
            mask=np.zeros(len(h),dtype=bool)
            for i in indices[1:]:mask[max(cut,i-36):i+37]=True # ±0.75 ms union
            front=h.copy();front[cut:]=0
            refl=np.where(mask,h,0.)
            rest=h-front-refl
            # Truncate aligned lead at sample0 (all full 1 s RIR retained);
            # resample each component linearly and preserve shared convolution.
            fs=[resample_poly(x,1,3) for x in (front,refl,rest)]
            yd,ye,yr=[fftconvolve(signal,x) for x in fs]
            yf=yd+ye+yr
            check(np.max(abs(fftconvolve(signal,resample_poly(h,1,3))-yf))<1e-10,"linear component sum")
            # Normalize direct component RMS relative to source once, cap using
            # all possible variant peaks; all conditions for this mic share gain.
            gain=min(np.sqrt(energy(signal,np)/max(energy(yd,np),1e-24)),
                     0.9/max(np.max(abs(yd)),np.max(abs(yd+ye)),np.max(abs(yf)),1e-12))
            variants={"front":yd,"front_plus_annotated":yd+ye,"full":yf,"full_quiet_30dB":yf*10**(-30/20)}
            # Numerical overlap support on controlled components; threshold
            # matches Rank15 power floor on the shared-gain component windows.
            # This is not a per-frame acoustic classifier.
            spans=range(0,len(yf)-core.N+1,core.HOP)
            overlap=front_only=echo_only=neither=0
            for i in spans:
                have_d=energy(yd[i:i+core.N],np)*gain**2>=core.POWER_FLOOR
                have_e=energy(ye[i:i+core.N],np)*gain**2>=core.POWER_FLOOR
                if have_d and have_e:overlap+=1
                elif have_d:front_only+=1
                elif have_e:echo_only+=1
                else:neither+=1
            obs=dict(room_file=room,ir_file=fname,ir_sha256=pin,room_description=rooms[room]["room_description"],
                mic_index_one_based=mic+1,direct_peak_sample_48k=direct,
                direct_annotated_sample_48k=int(indices[0]),direct_cut_sample_48k=int(cut),
                reflection_mask_union_samples_48k=int(mask.sum()),annotation_samples_48k=indices.tolist(),
                relative_early_reflection_ms=((times[1:,mic]-times[0,mic])*1000).tolist(),
                direct_annotation_abs_error_samples=int(abs(direct-indices[0])),
                early_to_front_energy_db=db(energy(ye,np)/max(energy(yd,np),1e-24),np),
                residual_to_front_energy_db=db(energy(yr,np)/max(energy(yd,np),1e-24),np),
                shared_gain=float(gain),component_overlap_10ms_grid=dict(both=overlap,front_only=front_only,annotated_only=echo_only,neither=neither),conditions={})
            for name,y in variants.items():
                z=np.rint(y*gain*32768).clip(-32768,32767).astype("<i2")
                b=z.tobytes();codes=core.sketch(b)
                check(not codes or core.valid_sequence(codes),"Rank15 output")
                # Whole condition frames, no fabricated time alignment or bit flags.
                obs["conditions"][name]=dict(pcm_sha256=H(b),samples=len(z),
                    rms_dbfs=db(float(np.mean((z.astype(float)/32768)**2)),np),
                    low15_sha256=H(core.pack_codes(codes)),raw_words_sha256=H(core.pack_codes(codes)),
                    code_count=len(codes),unknown_bits=len(codes),bit15_set=0,
                    native=summarize_native(binary,reader,b))
            output["observations"].append(obs)
    out.write_text(json.dumps(output,indent=2,sort_keys=True)+"\n")
    for name in ("front","front_plus_annotated","full","full_quiet_30dB"):
        agg=collections.Counter()
        for obs in output["observations"]:
            o=obs["conditions"][name]
            agg["codes"]+=o["code_count"]
            agg.update({k:v for k,v in o["native"].items() if v is not None and not k.startswith("first")})
        print(name,dict(agg))

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--run",action="store_true")
    for n in ("ir-dir","source-root","receipt","reader","output"):p.add_argument("--"+n,type=pathlib.Path)
    a=p.parse_args()
    if not a.run:p.print_help()
    elif not all((a.ir_dir,a.source_root,a.receipt,a.reader,a.output)):p.error("explicit paths required")
    else:run(a.ir_dir.resolve(),a.source_root.resolve(),a.receipt.resolve(),a.reader.resolve(),a.output.resolve())
