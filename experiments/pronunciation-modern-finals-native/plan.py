"""Choose bounded workflow plan only from verified push range or explicit manual input."""
import json,os,re,subprocess
from pathlib import Path
PLANS={'smoke':[0],'1-9':list(range(1,10)),'10-18':list(range(10,19)),'19-27':list(range(19,28))}
FULL_PATHS=('experiments/pronunciation-modern-finals-native/finals.py','experiments/pronunciation-basic-cv-native/basic.py','.github/workflows/pronunciation-modern-finals-native.yml')
def git(repo,*args):
 return subprocess.run(['git','-C',str(repo),*args],check=True,stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=90).stdout

def select(repo,event,ref,before,after,expected,manual):
 if event=='pull_request':return 'smoke'
 if event=='workflow_dispatch':
  if manual not in {*PLANS,'all'}:raise ValueError('unknown manual batch')
  return manual
 if event!='push' or ref!='refs/heads/main':raise ValueError('unexpected event/ref')
 for commit in (before,after,expected):
  if not re.fullmatch('[0-9a-f]{40}',commit or '') or commit=='0'*40:raise ValueError('missing or invalid full commit ID')
 if after!=expected or before==after:raise ValueError('ambiguous push range')
 if git(repo,'rev-parse','HEAD').decode().strip()!=after:raise ValueError('checked out HEAD differs from push after')
 if any(git(repo,'cat-file','-t',rev).strip()!=b'commit' for rev in (before,after)):raise ValueError('push range is not commits')
 # Exact path comparison across the complete push range, not just the last commit.
 changed=git(repo,'diff','--no-ext-diff','--no-renames','--name-only','-z',before,after,'--',*FULL_PATHS)
 return 'all' if changed else 'smoke'

def output(batch):
 batches=list(PLANS)[1:] if batch=='all' else [batch];rows=[{'batch':b,'unit':u,'mode':m} for b in batches for u in PLANS[b] for m in ('normal','whisper_variant')]
 return {'full':str(batch=='all').lower(),'batches':json.dumps({'batch':batches},separators=(',',':')),'matrix':json.dumps({'include':rows},separators=(',',':'))}

def main():
 e=os.environ;batch=select(Path.cwd(),e['EVENT_NAME'],e['EVENT_REF'],e.get('BEFORE',''),e.get('AFTER',''),e['EXPECTED_SHA'],e.get('BATCH',''));print('Selected plan',batch)
 with open(e['GITHUB_OUTPUT'],'a') as out:
  for k,v in output(batch).items():print(k+'='+v,file=out)
if __name__=='__main__':main()
