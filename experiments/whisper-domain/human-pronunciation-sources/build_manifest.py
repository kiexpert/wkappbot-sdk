"""Build metadata-only eligibility manifest from authorized Commons API JSON captures; no network/audio."""
import argparse,hashlib,json,pathlib,re,unicodedata,urllib.parse
PRIOR_REPORT_SHA='c7f12cc9e2e4acba058f08cf60f9b424b2c07964211de23174ce49b97a1dcf8d'
CATALOG='https://commons.wikimedia.org/wiki/Category:Lingua_Libre_pronunciation-kor'
PINS={'language':'Q9176','license_entity':'Q6938433'}

def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def is_syllable(s):return len(s)==1 and '\uac00'<=s<='\ud7a3' and s==unicodedata.normalize('NFC',s)
def field(s,k):
    m=re.search(r'^\s*\|\s*'+re.escape(k)+r'\s*=\s*([^\n]*?)\s*$',s,re.M)
    return m.group(1).strip() if m else None
def claims_for(p,entities):return entities.get('M'+str(p['pageid']),{}).get('statements',{})
def val(st,k):
    a=st.get(k,[])
    if len(a)!=1:raise ValueError('missing/ambiguous structured field '+k)
    return a[0]['mainsnak']['datavalue']['value']
def info(p,entities):
    i=p['imageinfo'][0];rev=p['revisions'][0];s=rev['slots']['main']['content'];lic=i['extmetadata']['LicenseShortName']['value'];url=i['url'].split('?',1)[0]
    if not url.startswith('https://upload.wikimedia.org/wikipedia/commons/') or not url.endswith('.wav') or i['mime']!='audio/wav' or not re.fullmatch('[0-9a-f]{40}',i['sha1']):raise ValueError('invalid WAV provenance')
    label,group,lang=(field(s,k) for k in ('transcription','speakerId','languageId'));method='file_revision_fields'
    if not all((label,group,lang)):
        st=claims_for(p,entities)
        if lic=='CC0':
            text=val(st,'P9533');label=text['text'];lang=val(st,'P407')['id'];speakers=st['P10894'];qual=speakers[0]['qualifiers']['P10369'];group=qual[0]['datavalue']['value']
            if text['language']!='ko' or val(st,'P275')['id']!=PINS['license_entity'] or len(speakers)!=1 or len(qual)!=1:raise ValueError('structured transcription/license mismatch')
            method='structured_audio_transcription'
        else:method='license_only_exclusion'
    return {'title':p['title'],'source_page':i['descriptionurl'],'direct_audio_url':url,'commons_sha1':i['sha1'],'bytes':i['size'],'mime':i['mime'],'license':lic,'license_url':i['extmetadata']['LicenseUrl']['value'],'page_id':p['pageid'],'revision_id':rev['revid'],'documented_label':label,'declared_group_id':group,'language_id':lang,'verification':method}

def build(cache,prior_report):
    if sha(prior_report)!=PRIOR_REPORT_SHA:raise ValueError('prior report changed')
    previous=json.loads(prior_report.read_text())['rows'];a=json.loads((cache/'candidates.json').read_text());c={'File:'+x['filename']:x['label'] for x in a};pr={"File:"+urllib.parse.unquote(x['source_page'].split('File:',1)[1]).replace('_',' '):x for x in previous}
    if len(c)!=43 or len(pr)!=5 or c.keys()&pr.keys():raise ValueError('unexpected input inventory')
    ens=json.loads((cache/'structured.json').read_text())['entities'];pages={}
    for f in sorted(cache.glob('batch-*.json')):
        for p in json.loads(f.read_text())['query']['pages']:
            if p['title'] in pages:raise ValueError('duplicate page capture')
            pages[p['title']]=p
    if set(pages)!=set(c)|set(pr):raise ValueError('metadata set incomplete')
    prior=[];prior_groups=set();oldsha=set();oldlabels=set()
    for title,r in sorted(pr.items()):
        m=info(pages[title],ens);lab=chr(r['codepoint'])
        if m['documented_label']!=lab or m['license']!='CC0' or m['language_id']!=PINS['language']:raise ValueError('prior metadata conflict')
        oldlabels.add(lab);oldsha.add(m['commons_sha1']);prior_groups.add(m['declared_group_id'])
        prior.append({'label':lab,'source_page':r['source_page'],'previous_audio_sha256':r['source_sha256'],'current_commons_sha1':m['commons_sha1'],'page_id':m['page_id'],'revision_id':m['revision_id']})
    valid=[];excluded=[];seen_sha=set();seen_labels=set()
    for title,expected in sorted(c.items(),key=lambda x:(x[1],x[0])):
        m=info(pages[title],ens)
        if m['license']!='CC0':excluded.append({'label_candidate':expected,'source_page':m['source_page'],'license':m['license'],'revision_id':m['revision_id'],'reason':'not_CC0'});continue
        if not is_syllable(expected) or m['documented_label']!=expected or m['language_id']!=PINS['language'] or not m['declared_group_id']:raise ValueError('label/language/group missing or ambiguous')
        if expected in oldlabels or m['declared_group_id'] in prior_groups or m['commons_sha1'] in oldsha:raise ValueError('prior overlap')
        if m['commons_sha1'] in seen_sha or expected in seen_labels:raise ValueError('duplicate metadata')
        if m['license_url'] not in ('https://creativecommons.org/publicdomain/zero/1.0/','http://creativecommons.org/publicdomain/zero/1.0/','http://creativecommons.org/publicdomain/zero/1.0/deed.en'):raise ValueError('CC0 URL mismatch')
        seen_sha.add(m['commons_sha1']);seen_labels.add(expected);valid.append(m)
    groups={g:'declared-group-'+str(j+1) for j,g in enumerate(sorted({m['declared_group_id'] for m in valid}))}
    for m in valid:m['declared_group']=groups[m.pop('declared_group_id')];m['status']='METADATA_QUALIFIED_AUDIO_UNCHECKED';m.pop('title');m['label']=m.pop('documented_label');m['waveform_sha256']=None;m['pronunciation_verified']=False
    counts={g:sum(r['declared_group']==g for r in valid) for g in groups.values()}
    return {'status':'METADATA_ONLY_NO_AUDIO_NO_ACOUSTIC_MEASUREMENT','catalog':CATALOG,'prior_report_sha256':PRIOR_REPORT_SHA,'catalog_reported_total':1024,'exposed_filename_count':868,'single_hangul_filename_candidates':87,'remaining_candidate_count':len(c),'candidate_verified_metadata_count':len(valid),'licenses_excluded':len(excluded),'prior_labels_excluded':sorted(oldlabels),'prior_declared_group_count':len(prior_groups),'prior_exclusions':prior,'eligible_for_future_audio_review_count':len(valid),'eligible_for_training_or_measured_holdout_count':0,'declared_group_counts':counts,'same_label_multiple_declared_groups':0,'independent_human_train_holdout_possible':False,'rows':valid,'excluded':excluded,'limits':'Prior source labels/recorder family excluded before query; actual audio, SHA256, speech-only status and pronunciation quality unchecked. Group is declared source metadata, not personal identification. No direct audio fetched, no model, no remote update.'}
if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--cache',type=pathlib.Path,required=True);p.add_argument('--prior-report',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args();a.output.write_text(json.dumps(build(a.cache,a.prior_report),ensure_ascii=False,indent=2,sort_keys=True)+'\n',encoding='utf-8')
