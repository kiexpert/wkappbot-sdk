import re,unicodedata,hashlib,json,statistics
DATA_REV='255609b24005e1fcce3f8b3a452260aaf2872cc9'
DATA_HASH='cc807d5e31c92df85a46445b28df2b239f7fb33943a35502161af61c1ee8b4d0'
MODEL_REV='ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66'
MODEL_HASHES={'config.json':'56a6d8110d311f19c8f0471e562832c7527f146b567275bfca59fcf7c184da9a','model.bin':'d01c3014881c9c6f3133c182f3d2887eb6ca1c789a7538c5c007196857a0a6a9','tokenizer.json':'fb7b63191e9bb045082c79fd742a3106a12c99513ab30df4a0d47fa6cb6fd0ab','vocabulary.txt':'34ce3fe1c5041027b3f8d42912270993f986dbc4bb34cf27f951e34a1e453913'}
def sha(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def norm(s):return unicodedata.normalize('NFC',s).casefold()
def mer_units(s):return re.findall(r'[가-힣]|[a-z0-9]+',norm(s))
def cer_units(s):return list(''.join(c for c in norm(s) if unicodedata.category(c)[0] in 'LN'))
def ed(a,b):
 p=list(range(len(b)+1))
 for i,x in enumerate(a,1):
  q=[i]
  for j,y in enumerate(b,1):q.append(min(p[j]+1,q[-1]+1,p[j-1]+(x!=y)))
  p=q
 return p[-1]
def lang_runs(s):
 p=re.findall(r'[가-힣]+|[a-z]+',norm(s));return sum('가'<=x[0]<='힣' for x in p),sum('a'<=x[0]<='z' for x in p)
def contains(s,term):
 s=norm(s);term=norm(term).strip()
 # Exact Hangul spelling may be joined to grammatical particles; English
 # words are bounded by non-Latin chars (including Hangul particles).
 if not term:return False
 if re.search(r'[a-z]',term):
  pattern=r'(?<![a-z0-9])'+re.escape(term)+r'(?![a-z0-9])'
  return bool(re.search(pattern,s))
 return term in s
def labels(ref,raw):
 out=set()
 for e in json.loads(raw):
  k,e2=e.get('Korean',''),e.get('English','')
  if k and e2 and (contains(ref,k) or contains(ref,e2)):out.add((norm(k),norm(e2)))
 return sorted(out)
def anchor_score(ref,hyp,lab):
 return {'n':len(lab),'equiv_recalled':sum(contains(hyp,k) or contains(hyp,e) for k,e in lab),
         'strict_recalled':sum((contains(ref,k) and contains(hyp,k)) or (contains(ref,e) and contains(hyp,e)) for k,e in lab)}
