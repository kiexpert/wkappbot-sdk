"""Source-only causal path verification. No fabricated oracle, decoding or device actions."""
import argparse,hashlib,json,pathlib
COMMIT='4cabf2efebab035558331f97e6470eb62a734d19'
PINS={
'OwnerOfflineDictation.kt':'ce1b6c9a75028ba7867b10ec8885d95a4ed94008',
'WkHushRank15Capture.kt':'e81962735dd406ba73b97ed64f74ef1064f91b41',
'Rank15AdvisoryEngine.kt':'c900420ac032a1056b60f0874661e8ab04169197',
'DeferredReviewCanary.kt':'1217fa27ee5b8f67439245b6b51a5e0d4e85b3c1',
'Rank15LocalCaptureOutput.kt':'d7f4e93a980afc513a6b7419ff9f2dbdde3cf739',
'Rank15LocalCandidateWriter.kt':'a8e62f2ed3e1729ff318c8db4ad98ecc3e5d6b45',
'Rank15AdvisoryWorker.kt':'95e3505973c532d397b2852fc67d1af84a95e855',
'Rank15PublicCandidateBundle.kt':'506d8b261dbe8ec23b43685e4e87828aa6e7e6a4',
'OfflineDictationPipeline.kt':'7997e475aeef2b0a1d5de7dbbd7eacc53de5a926',
'AsyncDictationPump.kt':'a0c4d1800e0f2e49162e2616ffd351bd35c95af9',
'LiveWordStream.kt':'c19581a4996c872ce59322c877dd38643cd6cd01',
'DictationWindowEngine.kt':'65911b4a302e2b765daef6f3f779fd96e78b43ca',
'DictationStreamEngine.kt':'f0bf7591f466e0ddebe7144df77ef8444f477ed2',
'OfflineWhisperSession.kt':'0df590704829a1cc235c5b3d16ac4a12a72e0203',
'WhisperReviewStore.kt':'cdf578f6e896ee3b7804ac07d505ee0a97f357df',
}
ANCHORS={
'OwnerOfflineDictation.kt':['Rank15LocalCaptureOutput.open(app)','Rank15AdvisoryContract.productionAlignment()','if (Rank15AdvisoryContract.productQualified() && alignment != null)','decoder.decodeReviewOnly(pcm, count)','decoder.decodeLivePrefix(pcm, count)','DictationWindowEngine.current(app) ?: DictationStreamEngine.current()','candidateOutput = localRank15'],
'WkHushRank15Capture.kt':['Rank15 code nor a syllable boundary','private const val PRE = 640','private const val POST = 2240','pending.addLast(Pending(id, maxOf(0L, at-PRE), at+POST))','output.offer(w.generation, w.pending.ordinal, codes, w.pcm.size, gain)'],
'Rank15AdvisoryEngine.kt':['private const val PRODUCT_QUALIFIED = false','fun productionAlignment(): AlignmentProvider? = null','RAM-only diagnostics, not a recognized label','fun review(pcm: ShortArray, count: Int, verifiedQuietPrefix: Int?): Metadata?'],
'Rank15LocalCaptureOutput.kt':['writer.offer(routeGeneration, spanOrdinal, codes, spanSamples, gainDb)'],
'Rank15LocalCandidateWriter.kt':['Kind.UNCLASSIFIED_CAPTURE','Kind.GAIN_RECOVERED_CAPTURE','correct_hit_count,gain_db'],
'DeferredReviewCanary.kt':['rankAdvisory != null && rankAlignment != null','rankAlignment.alignedSpan(key, count)','review?.showRankReview(it.key,it.metadata)'],
'Rank15AdvisoryWorker.kt':['No archive, renderer, ASR, speaker or text callbacks','engine.review(w.pcm,w.pcm.size,w.prefix)'],
'Rank15PublicCandidateBundle.kt':['data class Label(val spelling: Char','val spelling = u16().toChar()','Rank15CandidateSearch.build(observations)'],
'OfflineDictationPipeline.kt':['candidateOutput = candidateOutput','onFinalText(final.key, decoded.endpoint.text)'],
'AsyncDictationPump.kt':['WkHushCaptureTracker.open(candidateOutput)','tracker?.feed(pcm, count)'],
'LiveWordStream.kt':['data class Token(val startSeconds: Float, val text: String)','private fun words(tokens: List<StreamingAsr.Token>)','t.text.startsWith(" ") || t.text.startsWith("▁")','asr.feed(lifted, 0, count)'],
'DictationWindowEngine.kt':['DictationWindowNative.decode(handle, pcm, count)'],
'DictationStreamEngine.kt':['fun load(context: Context)'],
'OfflineWhisperSession.kt':['WhisperPcmBridge.decode(ptr, frame, count','WhisperPcmBridge.decodeWithLexicalProbabilities'],
'WhisperReviewStore.kt':['rows[key] = row.copy(rankReview = metadata)','never returns text for archive or IME'],
}
def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--source-dir',type=pathlib.Path);v=p.parse_args()
    if v.source_dir is None:return p.print_help()
    records=[]
    for name,expected in PINS.items():
        raw=(v.source_dir/name).read_bytes();got=hashlib.sha1(b'blob '+str(len(raw)).encode()+b'\0'+raw).hexdigest()
        assert got==expected,(name,got,expected)
        lines=raw.decode().splitlines()
        proof=[{'anchor':a,'lines':[i for i,l in enumerate(lines,1)if a in l]}for a in ANCHORS[name]]
        assert all(p['lines'] for p in proof),name
        records.append(dict(file=name,git_blob=got,anchors=proof))
    receipt=json.loads(pathlib.Path(__file__).with_name('receipt-field-proof.json').read_text())
    assert receipt['source_count']==10 and receipt['query_count']==40 and receipt['annotated_internal_boundaries']==0
    print(json.dumps(dict(commit=COMMIT,source_checks=records,receipt=receipt,oracle_status='NOT_RUN_NO_RANK15_COMPOSER_OR_INDEPENDENT_BOUNDARIES',recognition_score=None,production_change=False),ensure_ascii=False,indent=2))
if __name__=='__main__':main()
