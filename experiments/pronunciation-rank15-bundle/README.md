# Public synthetic rank15 candidate bundle

One physical read-only candidate asset, 619 Unicode syllable labels and 4,770 unique unchanged original RetrySoundCode observations. The public subset manifest contributes 264 labels and 2,640 native-parity observations. Public basic CV runner #1321 contributes 399 labels and 2,394 reference observations; 798 holdouts are excluded. For 44 overlapping labels, all 264 shared rows are identical in PCM digest and rank bytes. Provenance mask retains both links without duplicate rank payloads. The 264 public canonical IDs are preserved, while the 355 additional spellings have no canonical ID and use bundle-local review ordinals only, not invented standards.

The checksum-pinned 299,504-byte asset contains no PCM, human data, private corpus or holdout. Optional worker APIs expose candidate-only review for a prealigned isolated syllable span; they do not recognize live microphone input, choose or accept a word, or mutate the dictionary. Live capture lacks the required authoritative syllable boundary and default retry path is disabled (retainRetryPcm=false). A separate production integration, with OOV/noise validation, is required before live use.

Reproduce from public generated runner artifacts and verified native attestation:
```
python experiments/pronunciation-rank15-bundle/export.py --public-runner /path/to/subset.sqlite --native-attestation /path/to/attested.sqlite --public-basic /path/to/basic-cv.sqlite --output android-appbot/app/src/main/assets/dictation-candidates/rank15-public-syllables-v2.bin
```
The attestation database is an input, never packaged. The export projects only manifest-approved public rows. Verify printed metadata against committed metadata. No network or phone access is required. Host JVM loader tests exercise the real bundle, corruption, truncation and candidate status. Signed APK inclusion must be checked in release CI; source ZIP inclusion is not APK proof.
