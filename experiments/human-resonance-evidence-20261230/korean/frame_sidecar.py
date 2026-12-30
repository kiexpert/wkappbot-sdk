"""Exact Rank15-frame-aligned physical diagnostics; not T0 or echo ground truth."""
import hashlib,math
H=lambda b:hashlib.sha256(b).hexdigest()
VERSION='rank15-frame-transition-physics-v1'
SPEC=dict(version=VERSION,source_codec='Rank15 low15 unchanged, no high-bit assignment',
  sample_rate=16000,window_samples=512,hop_samples=160,reference='immediate preceding full hop, not decimated predecessor',
  rise_proxy='active and predecessor below floor, or delta_db>=3 and positive_normalized_band_flux>=0.15',
  stable_proxy='active predecessor and abs(delta_db)<=1 and positive_normalized_band_flux<=0.05',
  all_down='all eight raw band powers strictly fall versus predecessor',bit15='UNASSIGNED_UNKNOWN',
  interpretation='observable transition only; cannot distinguish T0, reflection, new source or syllable ground truth')
def analyze(pcm,core):
    import numpy as np
    if len(pcm)%2 or len(pcm)<1024:raise ValueError('invalid PCM')
    x=np.frombuffer(pcm,dtype='<i2').astype(np.float64)/32768.
    n=(len(x)-core.N)//core.HOP+1;step=(n+core.MAX_CODES-1)//core.MAX_CODES
    prev=None;rows=[];codes=[]
    for f in range(n):
        start=f*core.HOP;seg=x[start:start+core.N]
        total=float(np.dot(seg,seg));active=total>=core.POWER_FLOOR
        z=np.fft.rfft(seg*core.HANN);energy=z.real*z.real+z.imag*z.imag
        bands=np.array([float(energy[idx].sum()) for idx in core.BAND_BINS]);norm=bands/max(float(bands.sum()),1e-30)
        db=10*math.log10(max(total/core.N,1e-12))
        if prev is None:delta=None;flux=None;down=None;proxy='UNKNOWN_NO_PREDECESSOR'
        else:
            pactive,pdb,pbands,pnorm=prev
            delta=db-pdb;flux=float(np.maximum(norm-pnorm,0).sum());down=bool(np.all(bands<pbands))
            proxy=('RISE_PROXY' if (not pactive or delta>=3 and flux>=.15) else 'STABLE_PROXY' if pactive and abs(delta)<=1 and flux<=.05 else 'OTHER_UNKNOWN')
        if active and f%step==0:
            order=sorted(range(8),key=lambda b:(-bands[b],b))[:5];code=0
            for b in order:code=(code<<3)|b
            codes.append(code)
            rows.append(dict(frame_index=f,start_sample=start,end_sample_exclusive=start+core.N,rank15_code=code,
              rms_dbfs=round(db,6),delta_db=round(delta,6) if delta is not None else None,
              positive_norm_band_flux=round(flux,6) if flux is not None else None,all_band_down=down,
              band_log_delta_db=[round(float(10*math.log10(max(bands[k],1e-20)/max(pbands[k],1e-20))),6) for k in range(8)] if prev is not None else None,
              transition_proxy=proxy,bit15=None))
        prev=(active,db,bands,norm)
    official=core.sketch(pcm)
    if codes!=official or not core.valid_sequence(codes):raise ValueError('exact Rank15 parity failure')
    return dict(version=VERSION,source_samples=len(x),full_hops=n,decimation_step=step,codes=codes,
                packed_rank_sha256=H(core.pack_codes(codes)),frames=rows,exact_low15_parity=True,bit15_assigned=False)
