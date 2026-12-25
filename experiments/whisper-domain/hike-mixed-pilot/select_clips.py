"""Read pinned parquet and pass only 8 selected authorized clips to local decoder via stdout pipe."""
import argparse,base64,json,pathlib,sys
import pyarrow.parquet as pq
import pyarrow
from common import *
def choose(rows):
 counts={'ko_dominant':0,'en_dominant':0};selected=[]
 for i,row in enumerate(rows):
  if i<500 or row['category'] not in ('software development','academic'):continue
  ref=row['text_normalized'];k,e=lang_runs(ref);lab=labels(ref,row['loanwords'])
  if min(k,e)==0 or k==e or not lab:continue
  group='ko_dominant' if k>e else 'en_dominant'
  if counts[group]>=4:continue
  counts[group]+=1;selected.append((i,group,row,lab))
  if all(n==4 for n in counts.values()):break
 assert counts=={'ko_dominant':4,'en_dominant':4}
 return selected
def main():
 p=argparse.ArgumentParser();p.add_argument('parquet',type=pathlib.Path);a=p.parse_args();assert sha(a.parquet)==DATA_HASH
 t=pq.read_table(a.parquet,columns=['audio','text_normalized','loanwords','sample_id','category','cs_level']);assert t.num_rows==1121
 # Materialize metadata only; retrieve audio just for selected row.
 meta=t.drop(['audio']).to_pylist();selected=choose(meta)
 out=[]
 for i,group,row,lab in selected:
  audio=t['audio'][i].as_py()['bytes'];assert audio
  out.append({'ordinal':i,'group':group,'sample_id':row['sample_id'],'category':row['category'],'cs_level':row['cs_level'],'reference':row['text_normalized'],'labels':lab,'audio_b64':base64.b64encode(audio).decode('ascii'),'audio_sha256':hashlib.sha256(audio).hexdigest()})
 print(json.dumps({'dataset_sha256':DATA_HASH,'dataset_revision':DATA_REV,'pyarrow_version':pyarrow.__version__,'rows':out},ensure_ascii=False))
if __name__=='__main__':main()
