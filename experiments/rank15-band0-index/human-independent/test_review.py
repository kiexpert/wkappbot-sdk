"""Offline receipt checks; actual cross-recording label support audited."""
import collections,hashlib,json,struct,unittest
from pathlib import Path
D=Path(__file__).resolve().parent
H=lambda b:hashlib.sha256(b).hexdigest()
PACK=lambda x:struct.pack('<'+'H'*len(x),*x)
def summary(old,now):
    old_groups=collections.defaultdict(set);new_groups=collections.defaultdict(set)
    for r in old:
        group=r['speaker'];group='호로조' if group in ('호로조','Jeebeen (호로조)') else group
        old_groups[r['label']].add(group)
    for r in now:new_groups[r['source_label_hint']].add(r['source_family'])
    combined={k:old_groups.get(k,set())|new_groups.get(k,set()) for k in old_groups.keys()|new_groups.keys()}
    test_labels=[k for k in new_groups if len(combined[k])>=2]
    return dict(new_cross_group_matched_labels=sorted(test_labels),cross_group_score=None if not test_labels else 'NOT_RUN',
         source_count=len(now),source_group_count=len({r['source_family'] for r in now}),labels=sorted(new_groups))
class TestReceipt(unittest.TestCase):
    def test_receipt(self):
        q=json.loads((D/'receipt.json').read_text());src={r['pageid']:r for r in q['sources']}
        self.assertEqual(len(src),4);self.assertEqual(len(q['observations']),16)
        self.assertEqual(len({r['pcm_sha'] for r in q['observations']}),16)
        self.assertEqual(len({r['rank_sha'] for r in q['observations']}),16)
        self.assertEqual(sum(len(r['codes']) for r in q['observations']),553)
        for r in q['observations']:
            self.assertEqual(r['source_sha'],src[r['pageid']]['source_sha'])
            self.assertEqual(r['rank_sha'],H(PACK(r['codes'])))
            self.assertTrue(all(0<=c<32768 and len({c>>j&7 for j in range(0,13,3)})==5 for c in r['codes']))
            self.assertEqual(r['bit15'],'UNKNOWN')
            self.assertFalse(r['hits'] or r['confirmed'] or r['training'] or r['standard'] or r['autoaccept'])
        self.assertEqual(len(q['errors']),8)
    def test_previous_exclusions(self):
        q=json.loads((D/'receipt.json').read_text());old=D.parent/'human-ko'
        previous=(old/'sources.json').read_bytes();oldobs=(old/'human-observations.json').read_bytes()
        pins=json.loads((D/'repository-inputs.json').read_text())
        self.assertEqual(H((D/'receipt.json').read_bytes()),pins['acquisition_receipt_sha256'])
        self.assertEqual(H((D/'source-selection.json').read_bytes()),pins['source_selection_sha256'])
        self.assertEqual(H(previous),pins['prior_repo_sources_sha256'])
        self.assertEqual(H(oldobs),pins['prior_repo_observations_sha256'])
        p=json.loads(previous);o=json.loads(oldobs)
        self.assertFalse({r['pageid'] for r in p}&{r['pageid'] for r in q['sources']})
        self.assertFalse({r['sha256'] for r in p}&{r['source_sha'] for r in q['sources']})
        self.assertFalse({r['pcm_sha256'] for r in o}&{r['pcm_sha'] for r in q['observations']})
        self.assertFalse({H(PACK(r['codes'])) for r in o}&{r['rank_sha'] for r in q['observations']})
        x=summary(p,q['sources'])
        self.assertEqual(x['new_cross_group_matched_labels'],[])
        self.assertIsNone(x['cross_group_score'])
if __name__=='__main__':unittest.main()
