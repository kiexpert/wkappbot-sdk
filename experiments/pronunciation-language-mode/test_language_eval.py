import unittest, tempfile,json,struct
from pathlib import Path
import language_eval as e
class Contract(unittest.TestCase):
 def test_specs(self):
  r=e.specs();self.assertEqual(len(r),40)
  for c in ('kr','en','mixed'):
   self.assertEqual(sum(x['category']==c and x['split']=='cal' for x in r),4);self.assertEqual(sum(x['category']==c and x['split']=='test' for x in r),8)
  self.assertTrue(all({k for k,_ in x['parts']}=={'ko','en'} for x in r if x['category']=='mixed'))
 def test_score(self):
  self.assertEqual(e.score('안녕 세계!','안녕 세계')['char_edits'],0);self.assertEqual(e.score('hello world','')['word_edits'],2);self.assertTrue(e.score('','word')['false_silence_accept']);self.assertFalse(e.score('','')['false_silence_accept'])
 def test_wav(self):
  x=b'\0\0'*20;self.assertEqual(e.decodewav(e.wav(x)),(20,x))
 def test_protocol(self):
  h=b'WKLP'+struct.pack('>Q',12);r=struct.pack('>iIQQ',0,2,50,60)+b'ok';self.assertEqual(e.parse_output(h+r,1),(12,[dict(rc=0,text='ok',decode_us=50,wall_us=60,invalid_utf8=False)]))
  for bad in (b'',h+r[:-1],h+r+b'x',h+struct.pack('>iIQQ',1,2,50,60)+b'ok',h+struct.pack('>iIQQ',0,2,70,60)+b'ok',h+struct.pack('>iIQQ',1,1,50,60)+b'\xe1',h+struct.pack('>iIQQ',0,8193,50,60)):
   with self.assertRaises(ValueError):e.parse_output(bad,1)
 def test_invalid_utf8_row_keeps_next_frame_and_full_deletions(self):
  h=b'WKLP'+struct.pack('>Q',12);bad=struct.pack('>iIQQ',0,3,50,60)+b'A\xe1X';good=struct.pack('>iIQQ',0,2,70,90)+b'ok'
  _,rows=e.parse_output(h+bad+good,2);self.assertEqual(rows,[dict(rc=0,text='',decode_us=50,wall_us=60,invalid_utf8=True),dict(rc=0,text='ok',decode_us=70,wall_us=90,invalid_utf8=False)])
  m=e.score('안녕 세계',rows[0]['text']);self.assertEqual(m['char_edits'],m['chars']);self.assertEqual(m['word_edits'],m['words']);self.assertTrue(m['abstained'])
  a=e.agg([{**r,**e.score('안녕 세계',r['text']),'wall_rtf':.01,'excess_ms':0} for r in rows]);self.assertEqual(a['invalid_utf8_outputs'],1);self.assertEqual(a['decode_failures'],1);self.assertEqual(a['native_decode_failures'],0)
  with self.assertRaises(ValueError):e.parse_output(h+bad,2)
  with self.assertRaises(ValueError):e.parse_output(h+bad[:-1],1)
 def test_manifest(self):
  with tempfile.TemporaryDirectory() as t:
   p=Path(t);rows=[]
   for i,s in enumerate(e.specs()):
    pcm=(b'\0\0' if s['category']=='silence' else struct.pack('<h',i+1))*20;data=e.wav(pcm);name=s['id']+'.wav';(p/name).write_bytes(data);rows.append({**s,'file':name,'samples':20,'pcm_sha256':e.sha(pcm),'wav_sha256':e.sha(data)})
   m=p/'manifest.json';m.write_text(json.dumps(dict(schema=1,source_sha256=e.SOURCE_SHA,model_sha256=e.MODEL_SHA,rows=rows)));(p/'manifest.sha256').write_text(e.filehash(m));self.assertEqual(len(e.inputs(p)[1]),40)
   f=p/rows[0]['file'];f.write_bytes(f.read_bytes()+b'x')
   with self.assertRaises(AssertionError):e.inputs(p)
 def test_summary(self):
  with tempfile.TemporaryDirectory() as t:
   p=Path(t);fs=[]
   for arm in e.ARMS:
    rows=[{**s,'samples':32000,'pcm_sha256':e.sha(s['reference'].encode()),'wav_sha256':e.sha(s['reference'].encode()),'text':s['reference'],'rc':0,'invalid_utf8':False,'wall_us':100000,'wall_rtf':.05,'excess_ms':0,**e.score(s['reference'],s['reference'])} for s in e.specs()]
    f=p/(arm+'.json');f.write_text(json.dumps(dict(schema=2,arm=arm,manifest_sha256='a'*64,model_sha256=e.MODEL_SHA,source_sha256=e.SOURCE_SHA,rows=rows)));fs.append(f)
   o=p/'summary.json';e.summarize(fs,o);self.assertFalse(json.loads(o.read_text())['promotion'])
   malformed=json.loads(fs[-1].read_text());malformed['rows'][0]['invalid_utf8']=True;fs[-1].write_text(json.dumps(malformed))
   with self.assertRaises(AssertionError):e.summarize(fs,o)
   malformed['rows'][0]['text']='';malformed['rows'][0].update(e.score(malformed['rows'][0]['reference'],''));fs[-1].write_text(json.dumps(malformed));e.summarize(fs,o)
   self.assertEqual(json.loads(o.read_text())['metrics']['en']['cal']['kr']['invalid_utf8_outputs'],1)
   old=json.loads(fs[-1].read_text());old['schema']=1;fs[-1].write_text(json.dumps(old))
   with self.assertRaises(AssertionError):e.summarize(fs,o)
   old['schema']=2;fs[-1].write_text(json.dumps(old))
   r=json.loads(fs[-1].read_text());r['rows'][0]['pcm_sha256']='wrong';fs[-1].write_text(json.dumps(r))
   with self.assertRaises(AssertionError):e.summarize(fs,o)
if __name__=='__main__':unittest.main()
