# Adaptive and fair preview scheduling (host research only)

No product wiring, no downloads, no microphone or identity access. Aggregate metrics and source checksums only; no raw speech, transcriptions, hypotheses, executable or model included. The following records the prior actual decoder runs, not a newly measured result. The public scheduler and tests use synthetic text or mocked decoder results; a new actual decoder run may be performed only with independently acquired, verified public input and model. Use the explicit optional runner described below.

# Adaptive live preview with exact text replacement
Use actual multilingual Tiny hypotheses only as provisional text. Decode only captured PCM, one in-flight task, latest pending prefix replaces old pending jobs. Keep existing final full-utterance decode independent. Fixed comparator first tick2s/cadence2s; new candidate first tick1.5s, latest available prefix quantized 100ms, EMA measured wall inference cost divided by .40, interval [1.7,4]s for this bounded experiment. Relative quiet check uses recent 320ms vs 80th quantile historical 40ms RMS: it pauses preview work only, no audio discarded, no VAD endpoint or whisper rejection. Actual endpoint event discards stale partial and triggers existing full decode. Replaced text is exactly the decoder output, not auto-completion or inferred characters. Longest-common-prefix+suffix edit or multi-span diff (SequenceMatcher autojunk false) reconstructs actual hypothesis exactly, permits revision, preserves unchanged interiors.

Pinned current Tiny multilingual SHA256 be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21, revision fb5ed9369c26eaf08392504d8446da431e0fffb9, pywhispercpp1.5.1 two-thread Linux host, no-context. Fresh public Korean normal rows42/242 ([Bingsu/zeroth-korean](https://huggingface.co/datasets/Bingsu/zeroth-korean), CC BY4.0), actual English whispered rows97/103 ([hey-lemon/streaming-dictation-asr](https://huggingface.co/datasets/hey-lemon/streaming-dictation-asr), CC BY4.0, corpus metadata condition whispered). No public literal Korean whisper sample verified; English language explicitly set for the English corpus, not automatic language switching. Whisper clips27.9/26.54s exceed current product endpoint; complete-utterance research stress only, script-reference errors (not reviewed speech-transcript guarantee). 8 real conditions, alternating policy order, host wall inference RTF and separate process CPU RTF, virtual real-capture clock with measured inference duration, no device recording.

| Source | First raw s fixed→adaptive | Raw visible time % | Wall RTF | Endpoint delay s | final strict mixed edits both |
|---|---|---|---|---|---|
| KO42 normal 7.09s |3.410→3.033|51.9→57.2|.689→.573|1.305→1.405|2/33|
| KO242 normal 10.35s |3.371→2.777|67.4→73.2|.728→.451|2.070→1.206|12/47|
| EN97 whispered 27.90s |2.963→2.659|89.4→90.5|.647→.473|2.375→2.554|31/56|
| EN103 whispered 26.54s |3.272→2.787|87.7→89.5|.732→.462|2.653→1.490|24/54|

Across4 clips, fixed→adaptive duration-weighted host-wall RTF .694→.475, average first raw3.254→2.814s, weighted raw-visible time81.9→84.3%, mean endpoint delay2.101→1.664s. All8 conditions final equals independent baseline byte-for-byte. Individual endpoint delay worsened on2/4; genuine agreed prefix can appear later with fewer decodes, not certified text. Agreement to final differs from exact reference agreement: e.g. one whisper starts with wrong word in every preview, so strict reference LCP is zero even with visible text. Do not imply that earlier text is accurate.
Exact post-hoc multi-span display edits (not decoder changes): fixed contiguous replacement removes2066 Unicode codepoints→299 with multi-span; adaptive1569→163, preserving matching interiors; exact reconstructed output always identical, no UI performance claim. Use validated bounded UI-specific grapheme/UTF-16 adapter if later porting. This is useful to avoid replacing an entire active line when earlier words revise while later words remain. Original raw hypothesis retained; agreed text provisional only, never write to archive or IME until existing final confirmation.
10/10 unit tests exact causality, latest-wins, stale final priority, preview quiet pause without dropping input, silence exact-zero bypass, contiguous and multi-span exact reconstruction including repeated text/Unicode. No practical mobile speed, multi-source scheduling/thermal, Korean literal whisper, or product activation claims. Data/model not committed, source hashes and model checksum retained for reproducibility; actual device and independent broader holdout required.


# Fair latest-wins preview scheduling for independent streams
This experiment supplies separate public source recordings to one real host decoder worker; it makes **no source separation, speaker identity, or physical device claims**. Source IDs are anonymous scene slots and can be more numerous than available preview compute. Keep each live line independent, coalesce obsolete pending preview work, preserve each complete final audio. The queue regulates work, never limits UI source count or discards final utterances. A final endpoint takes priority over any pending preview; a native call already in flight is allowed to return, and its stale preview is ignored. No microphone or product behavior changed.

Public Korean Zeroth test rows42/242/52/252, CC BY4.0, exact audio SHA and row and checksum references in aggregate.json. Distinct recordings, no verified speaker IDs. Exact current multilingual Tiny GGML SHA256 be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21 revision fb5ed9369c26eaf08392504d8446da431e0fffb9, pywhispercpp1.5.1 two-thread Linux CPU, Korean/no-context. Each decode actually executed, its measured host wall cost feeds a virtual capture clock; not real microphone streaming or OS concurrency. Independent baseline full-utterance decode per clip, then fresh final each policy, exact full source bytes. Fixed2s latest-pending round-robin comparator; adaptive first1.5s, selects oldest eligible last-served stream, estimated global measured decode cost×active capture count / .72 preview duty with minimum1.7s, relative quiet hint suspends only preview work. Endpoint and PCM always preserved. A finite resource budget may space updates farther apart; no arbitrary source/UI limit. Model warm-up separate prior baseline.

## Observed actual host results

Scene A: source starts staggered .45s, two and four independently provided full utterances.
|Metric|2 fixed RR→adaptive|4 fixed RR→adaptive|
|---|---:|---:|
|Worker wall RTF over scene capture span|1.010→.750|1.041→.859|
|Process CPU core-time RTF|1.999→1.488|2.057→1.693|
|Max ready pending streams at dispatch|2→1|4→2|
|Mean first nonempty preview s since own start|3.766→3.145|5.038→3.725|
|Mean per-stream visible-time coverage|56.2→63.4%|47.9→61.4%|
|Mean/max final queue wait s|.922/.972→.116/.232|1.215/1.901→.274/.943|
|Mean/max final delay s|2.151/2.181→1.260/1.350|2.471/3.171→1.551/2.170|
|Discarded stale preview jobs|2→0|1→0|
|Streams with no nonempty preview|0→0|0→0|

Four-source per-stream first raw preview 3.50/4.45/5.66/6.54→2.66/3.35/4.06/4.83 seconds, per-stream coverage .51/.57/.41/.43→.62/.68/.58/.58. Maximum update gap including first/last tails 6.54→6.64 seconds, tradeoff from fewer late updates; no guarantee of starvation freedom for long-running overload.

Scene B: all four endpoints aligned exactly at 11.4621875s; unavoidable single-worker final burst. Wall RTF1.232→1.223; mean first3.376→2.973s, mean coverage63.5→67.4%, but mean/max endpoint delay2.952/4.744→3.091/4.940s, max queue wait3.493→3.709s and all four finals dispatched sequentially. Preview jobs8→7, stale1→0, max ready pending4 both, max no-update gap4.88→5.72s. At/after common endpoint every dispatched job is a final. Resource scheduling improves previews but cannot eliminate an unavoidable endpoint burst. No final dropped.

All20 final events across six conditions exactly equal independent per-recording baseline, strict mixed edit tokens per source 2/33,12/47,11/45,12/64. Preview content remains a fallible real model hypothesis, not certified correct text; no automatic IME.
4/4 deterministic tests verify exact input/priority, four-source fairness under a bounded mock workload, endpoint stale discard, quiet preview pause only. Use separate model proof for actual Android/Fold5 throughput, capture, affinity, all-day thermal, diarization and true source separation.


## Run tests

With Python 3 and NumPy installed, run `python test_scheduling.py --run`, `python test_edit.py --run`, `python test_multi.py --run`. No-argument invocations are inert. Run `python replay.py --help` to see the explicit local decoder experiment; the caller supplies model and audio, reference optional, output metrics printed only. Verify source and model hashes against aggregate.json. Text is consumed in memory solely for scoring and not printed or written. Results depend on hardware and public clips; do not claim Android performance or actual source separation.

The optional replay entry point is a new public wrapper around the tested scheduler, not itself a completed native replay. Example: `python replay.py --run --assets /path/to/verified/public-fixtures --mode all`. Place the pinned model as `ggml-tiny.bin`, fixtures as `ko42.audio`, `ko242.audio`, `ko52.audio`, `ko252.audio`, `en97.audio`, `en103.audio` from the cited datasets. If reproducing reference edit metrics, supply the corresponding public UTF-8 `.txt` reference explicitly next to each input; do not include those in the repo. Checksum and sample count validated before inference. The optional runner requires ffmpeg and pywhispercpp 1.5.1; no dependency installer is invoked. Read model license MIT and dataset CC BY 4.0 before use. Model source: https://huggingface.co/ggerganov/whisper.cpp/tree/fb5ed9369c26eaf08392504d8446da431e0fffb9 .
