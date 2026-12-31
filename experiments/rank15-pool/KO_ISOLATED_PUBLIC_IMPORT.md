# Korean CC0 isolated word/coda review-only append

Exact prior copy SHA7df7d29715c3967c1086612eae71e2f23fd42f4f7fe0c5bd3fccbec8c270a446 (117962). Inputs:
- candidates.json SHA e933f3bd37b32f3eeed0f1e4abe51363be9e9919ba1451d93e674c927b1e26e8
- source-manifest.json SHA b6b0197876d3014bfc062e90b1d6d7ebea81eb8bb12034c1fd6e8694d6d79843
- provenance-correction.json SHA a68d2d83d07690c5687fd65f1294ad01ac9971c493956b9c6db982eb49d1607d
- design.json SHA 0548d3c19134baf3f0a0779d16b96119cbd3ea19914b2a2ed40daf0e41c7500c

Use explicit path arguments:
    python import_ko_isolated_candidates.py --base PRIOR.sqlite --base-sha256 7df7d29715c3967c1086612eae71e2f23fd42f4f7fe0c5bd3fccbec8c270a446 --output-copy NEW.sqlite --receipt candidates.json --receipt-sha256 e933f3bd37b32f3eeed0f1e4abe51363be9e9919ba1451d93e674c927b1e26e8 --manifest source-manifest.json --manifest-sha256 b6b0197876d3014bfc062e90b1d6d7ebea81eb8bb12034c1fd6e8694d6d79843 --correction provenance-correction.json --correction-sha256 a68d2d83d07690c5687fd65f1294ad01ac9971c493956b9c6db982eb49d1607d --design design.json --design-sha256 0548d3c19134baf3f0a0779d16b96119cbd3ea19914b2a2ed40daf0e41c7500c

Actual CC0 source license and metadata attribution preserved. 11 isolated distinct WAVs and metadata labels, two public-speaker groups (10 Q1357738, 1 Q19861), not 11 speakers. P10369 Lingua record ID explicitly separate from corrected Artist Speaker group. No source groups interpreted as unique new speakers. Only one of eleven supplemental unconditioned Vosk labels matched; source P9533 metadata hints are not human-audited lexical ground truth. 1x originals plus 1.5/2/3x dependent transforms, 3x chained atempo. No true whisper or lexical recognition rate claimed.

Measured prior117962→118006; +44 actual candidates; zero known source/PCM and frame overlap, replay zero, all prior rows and metadata equal, integrity/FK pass. Final copy SHA0cee253bb8cbe713be53fd98b05e5584e6351335ce4f3e6b3c95207033216056. Exact identity comparisons cover prior known digests only, not missing digests. No lexical hit, standard, auto acceptance or training enrollment. Same one-table review copy, no production/phone change.

Tests: python test_ko_isolated_candidates.py. Optional ISO_BASE, ISO_FINAL, ISO_RECEIPT, ISO_MANIFEST, ISO_CORRECTION, ISO_DESIGN paths enable full actual comparison. Four tests passed including 19 malformed row mutations and six metadata contradictions rejected; old rate3/Korean word smoke tests pass.
