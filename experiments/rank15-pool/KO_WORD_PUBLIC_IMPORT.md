# Korean actual-read word hint import (copy-only)

Explicit new output from pinned prior review copy, no new table or prior edits. The prior 117524 was reproduced byte-identically from released official DB + exact two Korean public manifests + prior English receipts, as documented in HUMAN_PUBLIC_IMPORT.md and TECH_PUBLIC_IMPORT.md. Prior SHA256 9abfb0899cb275263c446e5b6f3b9106ee6c198d21e5f7906ff268d8b9463f6c.

Input: Korean word receipt SHA256 35b906835c5ab903d9aa92bd4598b102ef29292004361fab4866d546ed34ef44 and accompanying design SHA256 70b84c04fbc5de6ddb65b7d47a22342a9dbbfb145a43f7ef87d1e1ef4c786c38. Use explicit paths:
    python import_korean_word_candidates.py --base PRIOR.sqlite --base-sha256 9abfb0899cb275263c446e5b6f3b9106ee6c198d21e5f7906ff268d8b9463f6c --output-copy NEW.sqlite --receipt candidates.json --receipt-sha256 35b906835c5ab903d9aa92bd4598b102ef29292004361fab4866d546ed34ef44 --design design.json

Zeroth Project (Lucas Jo, Wonkyum Lee), CC BY 4.0, official corpus train split and public mirror immutable revision. Actual human normal read speech; Vosk unconditioned word and corpus transcript agreement only; possible model/corpus overlap. Not actual Korean technical video, real whisper, or independently human-adjudicated lexical gold. No new training enrollment; all word hints stay in extra, not active labels. Source hashes, provenance, timestamps, sample offsets, mode, license, and original source group hash preserved. No raw audio or full transcript.

Measured 117524→117578. 54 actual codes from 18 acoustic intervals, 17 contributing clips and 8 corpus groups, 14 terms. Receipt has 19 total acquired clips including two without accepted intervals. Exact known PCM/source overlap 0, frame hash overlap 0, repeat inserts 0. Prior all rows and metadata equal, integrity/FK pass. Final copy SHA256 503142a5803502159541f0a3b28142edf9decbbe3b8386774fbdd6cf01b247f2. No proof against prior null PCM digests or missing source digests. Zero verified labels/hits/auto/join; not production safe.

Self-contained tests: python test_korean_word_candidates.py. Optional exact copies RANK15_TEST_PRIOR_COPY and RANK15_TEST_KO_WORD_COPY enable full preservation test. All four passed; 19 unsafe mapped-row mutations and 9 malformed receipt mutations rejected. English contract smoke unaffected. Source-only change; no APK/release or phone operation.
