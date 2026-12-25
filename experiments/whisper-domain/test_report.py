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
