"""Manual pinned host experiment, paired public FLEURS clips, aggregate outputs only."""
import argparse,csv,hashlib,json,pathlib,re,subprocess,tarfile,tempfile,sys
from bounded_process import run_bounded
ROOT=pathlib.Path(__file__).resolve().parent
PIN='ab0e69a0a0d322a9d46b1688b16b84496efce8fa'
BASE='717fd74433ce6aa2d3c905588d04c6c4b81ebc8742595ba21a08c8eaf3800c29'
ARCH='3489e529f2aad18d3357b746c5f955941d258b79dc60d8a102d5bced2a223184'
TSV='cf2f7c8765f6203e3c46ef620d5e936d3f331b6e8865455557777dd1347517f5'
FIELDS=set('mode ref hyp errors archives endpoint_overlap raw_archive_sha normalized_text_sha spans span_sha first_receipt_ms first_ref_word_ms last_archive_ms wall_ms setup_ms preview_setup_ms preview_ms endpoint_ms calls offered denied receipts stale dedicated_open dedicated_unavailable queue_peak_ms lost route_discarded input_samples'.split())
def sha(p):
    with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def parse(text,mode,samples):
    lines=[x for x in text.splitlines() if x.startswith('METRIC ')]
    if len(lines)!=1:raise ValueError('missing/duplicate metric')
    result={}
    for field in lines[0][7:].split():
        k,v=field.split('=',1)
        if k in result:raise ValueError('duplicate metric key')
        result[k]=v
    if set(result)!=FIELDS or result['mode']!=mode:raise ValueError('metric schema')
    for k in FIELDS-{'mode','raw_archive_sha','normalized_text_sha','span_sha'}:result[k]=int(result[k]);
    for k in ('raw_archive_sha','normalized_text_sha','span_sha'):
        if not re.fullmatch('[0-9a-f]{64}',result[k]):raise ValueError('hash')
    if result['input_samples']!=samples or result['ref']<=0 or result['archives']>result['spans'] or result['errors']<0:raise ValueError('inconsistent counts')
    if mode=='serial' and any(result[k] for k in ('dedicated_open','dedicated_unavailable','stale','endpoint_overlap','offered','denied')):raise ValueError('serial worker')
    if any(result[k]<0 for k in FIELDS-{'mode','raw_archive_sha','normalized_text_sha','span_sha','first_receipt_ms','first_ref_word_ms','last_archive_ms'}):raise ValueError('negative metric')
    return result

def self_test():
    row={k:'0' for k in FIELDS};row.update(mode='serial',raw_archive_sha='0'*64,normalized_text_sha='2'*64,span_sha='1'*64,ref='5',input_samples='320',first_receipt_ms='-1',first_ref_word_ms='-1',last_archive_ms='-1')
    text='METRIC '+' '.join(f'{k}={v}' for k,v in row.items());assert parse(text,'serial',320)['ref']==5
    for bad in [text+'\n'+text,text+' ref=5',text.replace('dedicated_open=0','dedicated_open=1'),text.replace('input_samples=320','input_samples=640')]:
        try:parse(bad,'serial',320)
        except ValueError:continue
        raise AssertionError('accepted invalid metric')
    print('PASS metric parser 1 valid / 4 rejects; no native execution')

def main():
    p=argparse.ArgumentParser();p.add_argument('--assets',type=pathlib.Path,required=True);p.add_argument('--built',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args()
    if a.output.exists():raise SystemExit('output exists: use new result filename')
    if not pathlib.Path('/usr/bin/time').is_file():raise SystemExit('GNU time required for whole-process RSS; no measurements started')
    for f,h in [('baseline.json',BASE),('test.tar.gz',ARCH),('test.tsv',TSV)]:
        if sha(a.assets/f)!=h:raise SystemExit('public corpus pin mismatch')
    manifest=json.loads((a.built/'build-manifest.json').read_text());assert manifest['source_commit']==PIN
    for f,h in manifest['artifacts'].items():assert sha(a.built/f)==h
    data=json.loads((a.assets/'baseline.json').read_text());targets={r['public_clip_id']:r for r in data['rows'] if r['ordinal'] in (4,5)}
    refs={r[1]:r[2] for r in csv.reader((a.assets/'test.tsv').open(),delimiter='\t',quoting=csv.QUOTE_NONE) if r[1] in targets};assert len(refs)==2
    clips={}
    with tarfile.open(a.assets/'test.tar.gz') as t:
        for m in t:
            name=pathlib.PurePosixPath(m.name).name
            if m.isfile() and name in refs:
                if name in clips or m.size>4_000_000:raise ValueError('invalid selected clip')
                raw=t.extractfile(m).read();assert hashlib.sha256(raw).hexdigest()==targets[name]['pcm_sha256'];clips[name]=raw
    assert len(clips)==2
    ids=sorted(clips,key=lambda k:targets[k]['ordinal']);rows=[];environment={'ffmpeg':run_bounded(['ffmpeg','-version'],timeout=15,capture_output=True,check=True).stdout.decode().splitlines()[0],'source_commit':PIN}
    for rate in (1.0,1.5):
        try:converted={k:run_bounded(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-af',f'atempo={rate}','-ac','1','-ar','16000','-f','s16le','pipe:1'],input=clips[k],capture_output=True,timeout=60,check=True).stdout for k in ids}
        except (subprocess.TimeoutExpired,subprocess.CalledProcessError) as exc:
            status='CONVERSION_TIMEOUT' if isinstance(exc,subprocess.TimeoutExpired) else 'CONVERSION_FAILED'
            rows.extend(dict(rate=rate,mode=m,status=status,source_ordinals=[4,5] if rate==1 else [5,4]) for m in ('serial','dual'))
            a.output.write_text(json.dumps({'status':'partial','environment':environment,'rows':rows},indent=2)+'\n');continue
        # Reverse order at second speed and vary execution order to reduce systematic warm-run bias.
        order=ids if rate==1.0 else ids[::-1];pcm=converted[order[0]]+bytes(32_000)+converted[order[1]];reference=' '.join(refs[k] for k in order)
        for mode in (('serial','dual') if rate==1.0 else ('dual','serial')):
            row=dict(mode=mode,rate=rate,source_ordinals=[targets[k]['ordinal'] for k in order],input_sha256=hashlib.sha256(pcm).hexdigest())
            try:
                with tempfile.TemporaryDirectory(prefix='native-preview-time-') as td:
                    rss=pathlib.Path(td)/'maxrss';cp=f'{a.built}/classes:{a.built}/kotlin-stdlib-2.0.20.jar'
                    cmd=['/usr/bin/time','-f','%M','-o',str(rss),'java',f'-Djava.library.path={a.built}/native','-cp',cp,'kr.kivilab.appbot.ui.NativePreviewPilotKt',str(a.built/'models'),mode,reference]
                    result=run_bounded(cmd,input=pcm,capture_output=True,timeout=180)
                    if result.returncode:row.update(status='PROCESS_FAILED',exit=result.returncode)
                    else:
                        m=parse(result.stdout.decode('utf8'),mode,len(pcm)//2);row.update(m,status='COMPLETE',maxrss_kib=int(rss.read_text().strip()))
                        row['cer']=m['errors']/m['ref'];row['service_rtf']=(m['endpoint_ms']+m['preview_ms'])/(len(pcm)/32);row['wall_rtf']=m['wall_ms']/(len(pcm)/32)
            except subprocess.TimeoutExpired:row.update(status='TIMEOUT')
            except (ValueError,UnicodeError):row.update(status='INVALID_METRIC')
            rows.append(row);a.output.write_text(json.dumps({'status':'partial','environment':environment,'rows':rows},indent=2)+'\n')
    comparisons=[]
    for rate in (1.0,1.5):
        s,d=[next(r for r in rows if r['rate']==rate and r['mode']==m) for m in ('serial','dual')];valid=s['status']==d['status']=='COMPLETE'
        parity=valid and all(s[k]==d[k] for k in ('raw_archive_sha','normalized_text_sha','span_sha','archives','spans','errors'))
        qualified=bool(parity and s['archives']>=2 and not any(x[k] for x in (s,d) for k in ('lost','route_discarded')) and d['dedicated_open']==1 and d['calls']>0 and d['endpoint_overlap']>0 and d['first_ref_word_ms']>=0 and (s['first_ref_word_ms']<0 or d['first_ref_word_ms']<s['first_ref_word_ms']))
        comparisons.append(dict(rate=rate,complete=valid,endpoint_parity=bool(parity),experimental_signal=qualified))
    a.output.write_text(json.dumps({'status':'complete' if all(r['status']=='COMPLETE' for r in rows) else 'failed_or_partial','environment':environment,'rows':rows,'comparisons':comparisons,'production_promotion':False},indent=2)+'\n')
if __name__=='__main__':
    if sys.argv[1:]==['--self-test']:self_test()
    else:main()
