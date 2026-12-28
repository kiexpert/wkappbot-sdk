import sys
if __name__ == '__main__' and sys.argv[1:] != ['--run']:
    print('Usage: python scheduling.py --run (explicit test; library files may also be imported)')
    raise SystemExit(0 if not sys.argv[1:] or sys.argv[1:] in (['-h'],['--help']) else 2)
"""Measured offline replay of speech-preview scheduling; never manufactures text."""
import math,re,unicodedata,numpy as np
FS=16000
def chars(s):return ''.join(c for c in unicodedata.normalize('NFC',s).casefold() if c.isalnum())
def tokens(s):return re.findall(r'[a-z]+|[가-힣]|[0-9]+',unicodedata.normalize('NFC',s).casefold())
def ed(a,b):
    q=list(range(len(b)+1))
    for i,x in enumerate(a,1):
        z=[i]
        for j,y in enumerate(b,1):z.append(min(z[-1]+1,q[j]+1,q[j-1]+(x!=y)))
        q=z
    return q[-1]
def common(a,b):
    n=0
    for x,y in zip(a,b):
        if x!=y:break
        n+=1
    return a[:n]
def patch(old,new):
    """Minimal contiguous replacement preserving equal prefix and suffix; no text inference."""
    p=len(common(old,new));s=0
    while s<min(len(old),len(new))-p and old[len(old)-1-s]==new[len(new)-1-s]:s+=1
    q=len(old)-s;v=new[p:len(new)-s if s else len(new)]
    assert old[:p]+v+old[q:]==new
    return dict(start=p,stop=q,replacement=v,removed=q-p,inserted=len(v),suffix_kept=s)
def low_energy(x):
    """Relative preview-work hint only; no PCM removal or endpoint decision."""
    if len(x)<FS:return False
    block=640;n=len(x)//block
    vals=np.sqrt(np.mean(x[:n*block].reshape(n,block).astype('float64')**2,axis=1))
    scale=float(np.quantile(vals,.8));recent=float(np.sqrt(np.mean(x[-5120:].astype('float64')**2)))
    return recent<max(1e-9,.12*scale)
def schedule(x,decode,policy,reference,baseline):
    x=np.asarray(x,dtype=np.float32);T=len(x)/FS
    if policy not in ('fixed2','adaptive'):raise ValueError(policy)
    if np.max(abs(x))<1e-9:return dict(policy=policy,seconds=T,events=[],silence_rejected=True,final_text='',baseline_exact=baseline=='',rtf=0.,process_cpu_rtf=0.,final_delay_s=0.)
    due=2. if policy=='fixed2' else 1.5
    free=0.;events=[];quiet_skips=0;pending_skips=0;last='';last_agreed='';wall=0.;cpu=0.;ema=None
    while due<T-1e-7:
        start=max(due,free)
        if start>=T:break
        if policy=='fixed2':
            latest=due+2*math.floor(max(0,start-due)/2)
            pending_skips+=round((latest-due)/2); audio=latest;due=latest+2.
        else:
            # Do not queue intermediate captures while busy; use latest available bytes.
            audio=math.floor(start*10+1e-8)/10
            if audio<1.5:audio=1.5
            if free>due+.1:pending_skips+=1
            if low_energy(x[:round(audio*FS)]):
                quiet_skips+=1;due=start+.5;continue
        stop=min(len(x),round(audio*FS))
        text,dt,ct=decode(x[:stop]);wall+=dt;cpu+=ct;free=start+dt;publish=free<T
        agreed=common(last,text).strip() if publish else ''
        d=patch(last,text);u=patch(last_agreed,agreed) if publish else patch(last_agreed,last_agreed)
        events.append(dict(prefix_s=stop/FS,start_s=start,finish_s=free,wall_s=dt,process_cpu_s=ct,publish=publish,raw=text,agreed_prefix=agreed,replace=d,agreed_replace=u))
        if publish:last=text;last_agreed=agreed
        if policy=='adaptive':
            # Regulate preview duty fraction ~40% based solely on measured past costs.
            ema=dt if ema is None else .6*ema+.4*dt
            due=audio+min(4.,max(1.7,ema/.40))
    final_start=max(T,free);final_text,dt,ct=decode(x);wall+=dt;cpu+=ct
    pub=[e for e in events if e['publish']]
    def coverage(k):
        time=0.
        for i,e in enumerate(pub):
            if e[k].strip():time+=(pub[i+1]['finish_s'] if i+1<len(pub) else T)-e['finish_s']
        return time/T
    normref=chars(reference);normfinal=chars(final_text)
    def stats(k,p):
        return dict(first_s=next((e['finish_s'] for e in pub if e[k].strip()),None),coverage=coverage(k),updates=sum(bool(e[k].strip()) for e in pub),
                    visible_chars=sum(len(chars(e[k])) for e in pub),prefix_to_final=sum(len(common(chars(e[k]),normfinal)) for e in pub),
                    prefix_to_reference=sum(len(common(chars(e[k]),normref)) for e in pub),replaced_chars=sum(e[p]['removed'] for e in pub),suffix_kept_chars=sum(e[p]['suffix_kept'] for e in pub))
    return dict(policy=policy,seconds=T,events=events,silence_rejected=False,quiet_skips=quiet_skips,pending_skips=pending_skips,
                discarded_stale=sum(not e['publish'] for e in events),final_text=final_text,baseline_exact=final_text==baseline,
                final_delay_s=final_start+dt-T,final_decode_s=dt,rtf=wall/T,process_cpu_rtf=cpu/T,
                raw=stats('raw','replace'),agreed=stats('agreed_prefix','agreed_replace'),
                final_edit_chars=ed(chars(reference),chars(final_text)),reference_chars=len(chars(reference)),
                final_edit_tokens=ed(tokens(reference),tokens(final_text)),reference_tokens=len(tokens(reference)))
