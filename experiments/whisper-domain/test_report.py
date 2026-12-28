"""Validate stored public experiment metrics, not a rerun of ASR."""
import json
from pathlib import Path
root=Path(__file__).parent
s=json.loads((root/'style-results.json').read_text())['metrics']
assert s['rms_only']['0']['correct']==20
assert s['spectral_periodicity_modulation']['0']['correct']==25
assert s['rms_only']['0']['confusion']['nonspeech']['whisper']==6
assert s['spectral_periodicity_modulation']['0']['confusion']['nonspeech']['whisper']==0
r=json.loads((root/'asr-results.json').read_text())
a=r['aggregates']['en-dictation-whisper']
assert a['clips']==4 and a['words']==142 and a['raw']['word_edits']==77 and a['high_tilt3_rms_preserved']['word_edits']==79
assert len(r['clips'])==12
print('Public same-speaker English evidence summary checks PASS; no Korean accuracy claim')
strong=json.loads((root/'stronger-results.json').read_text())['aggregates']
w=strong['en-dictation-whisper'];n=strong['nonspeech']
assert w['words']==142 and w['raw']['word_edits']==40 and w['bounded_level']['word_edits']==40 and w['tempo0.9_pitch_preserved']['word_edits']==51
assert n['raw']['word_edits']==3 and n['tempo0.9_pitch_preserved']['word_edits']==193
print('Second model comparison and nonspeech control summary PASS')
b=json.loads((root/'base-bus-results.json').read_text())
assert b['words']==142 and [b['aggregates'][k]['edits'] for k in ('clean','10','0')]==[29,34,60]
k=json.loads((root/'korean-bus-results.json').read_text())
assert (k['utterances'],k['reference_chars'],k['reference_words'])==(8,311,104)
assert [k['aggregates'][z]['char_edits'] for z in ('clean','10','0')]==[91,90,166]
assert all(k['aggregates'][z]['bus_target_absent_chars']==0 for z in ('10','0'))
assert all(x['raw']['output_chars']==0 for x in k['nonspeech_controls'])
print('English whisper and Korean normal bus metrics PASS; severe-noise negative retained')
raw=json.loads((root/'korean-overlap-results.json').read_text())
cal=json.loads((root/'korean-overlap-calibrated-results.json').read_text())
res=json.loads((root/'korean-overlap-residual-results.json').read_text())
signed=json.loads((root/'korean-overlap-signed-results.json').read_text())
assert raw['chars']==cal['chars']==res['reference_chars']==signed['reference_chars']==314
assert [raw['aggregates'][k]['char_edits'] for k in ('clean','mixed','separated')]==[93,281,314]
assert cal['aggregates']['separated']['char_edits']==209
assert sum(x['raw']['char_edits'] for x in cal['single_source_controls'])==35
assert sum(x['best_source']['char_edits'] for x in cal['single_source_controls'])==42
assert all(x['accepted'] and x['post_mismatch_relative']<0.018 and x['prior_mismatch_relative']>1 for x in signed['fit_diagnostics'])
assert signed['metrics']['direct']['char_edits']==204 and signed['metrics']['residual']['char_edits']==207
assert res['metrics']['residual']['char_edits']==217
assert signed['metrics']['residual']['mean_si_sdr']>9 and res['metrics']['residual']['mean_si_sdr']<2.1
print('Actual Korean overlap aggregate checks PASS; same holdout and single-source failure retained')
freq=json.loads((root/'korean-overlap-frequency-ab.json').read_text())
for snr,errors in [('10',(275,274,185)),('0',(288,288,294))]:
 a=freq['aggregates'][snr]
 assert a['chars']==314 and a['pairs']==4
 assert tuple(a[k]['char_edits'] for k in ('raw','fft','temporal'))==errors
 assert a['fit_improved']==4
assert freq['source_pins']['dataset_sha256']==raw['dataset_sha256']
print('FFT background versus learned temporal separator aggregate PASS; severe noise regression retained')
i=json.loads((root/'independent-whisper-report.json').read_text())
assert i['source_revision']=='8661332b248e58ac6c1e21e8e3e7da190a9692e2'
assert i['aggregates']['whisper']['words']==418 and i['aggregates']['normal']['words']==284
for style,expected in [('whisper',(72,21,73)),('normal',(10,10,10))]:
 assert tuple(i['aggregates'][style][m]['edits'] for m in ('raw','level','tilt'))==expected
assert sum(r['raw']['word_edits']-r['level']['word_edits'] for r in i['rows'] if r['style']=='whisper')==51
print('Independent public English whisper aggregate PASS; no Korean claim')
d=json.loads((root/'whisper-error-decomposition.json').read_text())
assert all(d[k]==i[k] for k in ('source_revision','reference_repo_revision','model_revision','reference_sha256','model_sha256'))
rows=d['rows']
assert len(rows)==19
assert len({(r['ordinal'],r['requested_db'],r['no_repeat_ngram_size'],r['repetition_penalty']) for r in rows})==19
for r in rows:
 assert r['word_edits']==r['substitutions']+r['deletions']+r['insertions']
 assert r['recognized_words']==r['reference_words']-r['deletions']+r['insertions']
 assert 0<=r['applied_db']<=r['requested_db']+0.0001
def tally(style,gain,ngram,penalty):
 a=[x for x in rows if (x['style'],x['requested_db'],x['no_repeat_ngram_size'],x['repetition_penalty'])==(style,gain,ngram,penalty)]
 return tuple(sum(x[k] for x in a) for k in ('reference_words','substitutions','deletions','insertions','word_edits'))
assert tally('whisper',0,0,1)==(418,15,0,57,72)
assert tally('whisper',6,0,1)==(418,15,1,5,21)
assert tally('whisper',0,5,1)==(418,15,0,57,72)
for g,n,p in ((0,0,1),(6,0,1),(0,5,1)):
 assert tally('normal',g,n,p)==(284,6,2,2,10)
assert [tally('whisper',g,0,1)[-1] for g in (1,2,3)]==[10,60,60]
assert tally('whisper',0,0,1.1)==(142,7,0,2,9)
print('Paired decoder diagnostics PASS; insertion reduction, nonmonotonic gain and unchanged five-token control')
v=json.loads((root/'repeat-validation-report.json').read_text())
f=json.loads((root/'repeat-validation-fixtures.json').read_text())
assert len(f)==19 and len(v['rows'])==38
assert len({(r['ordinal'],r['repetition_penalty']) for r in v['rows']})==38
assert v['model_sha256']==i['model_sha256']
for r in v['rows']:
 assert r['word_edits']==r['substitutions']+r['deletions']+r['insertions']
 assert r['recognized_words']==r['reference_words']-r['deletions']+r['insertions']
 assert 0<=r['reference_repeat_5grams_matched']<=min(r['reference_repeat_5grams'],r['hypothesis_repeat_5grams'])
 assert r['set']==f[r['ordinal']-1]['set']
def rep_tally(s,p):
 a=[r for r in v['rows'] if (r['set'],r['repetition_penalty'])==(s,p)]
 return tuple(sum(r[k] for r in a) for k in ('reference_words','substitutions','deletions','insertions','word_edits'))
assert rep_tally('en-dictation-whisper',1)==(931,162,34,67,263)
assert rep_tally('en-dictation-whisper',1.1)==(931,164,20,55,239)
assert rep_tally('en-dictation',1)==(141,3,1,1,5)
assert rep_tally('en-dictation',1.1)==(141,1,1,1,3)
assert rep_tally('nonspeech',1)==(0,0,0,103,103)
assert rep_tally('nonspeech',1.1)==(0,0,0,62,62)
assert all(r['reference_repeat_5grams']==r['reference_repeat_5grams_matched']==2 for r in v['rows'] if r['ordinal']==9)
by_key={(r['ordinal'],r['repetition_penalty']):r['word_edits'] for r in v['rows']}
assert by_key[10,1]==0 and by_key[10,1.1]==1
assert by_key[16,1]==52 and by_key[16,1.1]==54
assert [sum(r['word_edits']>0 for r in v['rows'] if r['set']=='nonspeech' and r['repetition_penalty']==p) for p in (1,1.1)]==[8,9]
print('Independent-corpus repetition validation PASS; legitimate repeat counter and nonspeech regressions retained')
