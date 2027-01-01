"""Validate exact public no-raw acoustic diagnostic receipt; no audio/network."""
import argparse,hashlib,json,pathlib,re,struct,collections
D=pathlib.Path(__file__).resolve().parent;H=lambda b:hashlib.sha256(b).hexdigest()
SHA='f26a17ae53ec6f16c37623a61c05f4fac5b697a95c6a63baae4611089021a1b5'
def check(ok,msg):
    if not ok:raise ValueError(msg)
def run():
    raw=(D/'actual-receipt.json').read_bytes();check(H(raw)==SHA,'receipt SHA mismatch')
    r=json.loads(raw);check(r['status']=='complete' and r['actual_sources']==1 and r['actual_observations']==4 and r['no_raw'] is True,'receipt status')
    check(r['confirmed_hits']==0 and r['lexical_accuracy'] is None and r['bit15_assigned'] is False,'no truth/bit15')
    check([o['rate'] for o in r['observations']]==[1,1.5,2,3],'rate sequence')
    counts=[];rank=set();pcm=set()
    for o in r['observations']:
        f=o['frame_sidecar'];codes=f['codes'];rows=f['frames']
        check(f['exact_low15_parity'] is True and f['bit15_assigned'] is False and len(codes)==len(rows),'frame parity')
        check(0<len(codes)<=128 and all(type(v)is int and 0<=v<32768 and len({(v>>k)&7 for k in range(0,13,3)})==5 for v in codes),'rank validity')
        check(H(struct.pack('<'+'H'*len(codes),*codes))==f['packed_rank_sha256'],'rank hash')
        check(f['packed_rank_sha256'] not in rank and o['pcm_sha256'] not in pcm,'duplicate variant')
        rank.add(f['packed_rank_sha256']);pcm.add(o['pcm_sha256'])
        check([x['rank15_code'] for x in rows]==codes,'code alignment')
        check(all(x['bit15'] is None and x['start_sample']==x['frame_index']*160 and x['end_sample_exclusive']==x['start_sample']+512 and x['end_sample_exclusive']<=f['source_samples'] and x['frame_index']%f['decimation_step']==0 for x in rows),'frame coordinate')
        check(all(a['frame_index']<b['frame_index'] for a,b in zip(rows,rows[1:])),'frame order')
        check(o['confirmed_hits']==0 and o['lexical_label'] is None and not(o['standard'] or o['autoaccept'] or o['training_eligible']),'candidate scope')
        ev=o['native_events'];check(ev[-1]['kind']=='syllable' and ev[-1]['status']=='ended' and sum(x['status']=='ended' for x in ev)==1,'native terminal')
        active=[x for x in ev if x['kind']=='syllable' and x['status']=='active']
        al=o['event_alignment'];check(len(active)==len(al),'active timestamp count')
        check(all(x['retained_rank15_indices']==[i for i,z in enumerate(rows) if z['start_sample']<=x['sample']<z['end_sample_exclusive']] and x['retained_rank15_indices'] for x in al),'timestamp frame overlap')
        check(all(x['t0_ms']==y['t0_ms'] for x,y in zip(active,al)),'timestamp order')
        ca=o['native_candidates'];m=re.search(r'native_spawned=(\d+) emitted_records=(\d+)',o['candidate_summary'])
        check(m and int(m[1])==int(m[2])==len(ca),'native candidate snapshot counts')
        check(all(len(x)==5 and x[1]<=x[2] for x in ca) and all(x[0]<y[0] for x,y in zip(ca,ca[1:])),'candidate shape/order')
        counts.append(dict(rate=o['rate'],rank_codes=len(codes),active_events=len(active),timestamp_overlaps=len(al),candidate_records=len(ca),proxies=dict(collections.Counter(x['transition_proxy'] for x in rows)),all_band_down=sum(x['all_band_down'] is True for x in rows)))
    check(sum(x['rank_codes'] for x in counts)==351 and sum(x['active_events'] for x in counts)==31 and sum(x['candidate_records'] for x in counts)==213,'aggregate mismatch')
    print(json.dumps(dict(actual_sources=1,diagnostic_rates=4,rank_codes=351,active_t0_events=31,candidate_records=213,
          exact_rank_frame_alignment=True,all_native_terminal=True,bit15_assigned=False,per_rate=counts),sort_keys=True))
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',action='store_true');a=p.parse_args()
    if a.run:run()
    else:p.print_help()
