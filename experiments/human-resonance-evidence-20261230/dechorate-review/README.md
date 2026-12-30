# dEchorate measured early-reflection controlled replay (review only)

One verified actual Korean isolated spoken word from Lingua Libre/Wikimedia
Commons (CC0, speaker attribution in receipt) is replayed mathematically through
two actual measured 48 kHz, five-channel room impulse responses. This is **not**
a field recording of that person in either room and not a TTS source. No
per-word or per-frame T0/echo ground truth, verified hits or lexical acceptance.

Sources: [dEchorate paper](https://doi.org/10.1186/s13636-021-00229-0) by Di Carlo,
Tandeitnik, Foy, Bertin, Deleforge and Gannot, 2021; [original data CC BY 4.0](https://zenodo.org/records/4626590);
[official SOFA distribution](https://sofacoustics.org/data/database/dechorate/).
Both SOFA files contain embedded MIT license attribution; full embedded
license preserved in measurement.json. Exact filenames and hashes are in
measure.py. No raw speech or IR files need to be committed.

Both SOFA Src1/Arr1 geometry matches annotation source1 and microphones1–5
exactly. Direct peak matches direct annotation within 1–3 samples at 48 kHz
across all ten channels. Both files have identical inconsistent embedded
RoomDescription ('020002' rather than filename code), so we identify files
A/B without claiming wall states. Echo timing annotations overlap;
±0.75 ms masks around six annotated arrivals are unioned. Front cut at direct
annotation +1.25 ms is operational, not a perfectly separated physical direct
path. The remainder contains everything not in these masks. Components are
resampled separately, convolved with the same source, and their sum matches
full convolution within 1e-10. Shared per-channel gain across variants gives
matched comparison; quiet has a further -30 dB gain. The same Rank15 v1 and
native ABI4 are used. No new threshold/classifier.

| Controlled condition (10 channels each) | Rank15 words | Native active | Provisional |
| --- | ---: | ---: | ---: |
| Front | 300 | 20 | 126 |
| Front + annotated-window component | 319 | 20 | 147 |
| Full | 327 | 16 | 144 |
| Full -30 dB | 188 | 11 | 103 |

596 10ms grid windows had both front and annotated early component power
above the existing Rank15 floor. 4 front-only, 52 annotated-only, 1278 neither
(not selected-frame counts). Early/front median energy -6.64 dB; range
-11.23..-4.62 dB. Every condition emitted Rank15 words; full and quiet both
had accepted native events in nine of ten channels. Median first provisional
time 40 ms (front/full) vs 250 ms quiet; no echo-suppressed rows in these runs.
This does not establish absence of echoes: the constructed echo component is
known present. CLI legitimately emits zero terminal rows if no syllable was
accepted; the harness verifies EOF, duration and row ledger, not fabricated
terminal rows. All 1,134 observed words retain original lower-15-bit identity,
bit15 clear **unknown**, no correct hits.

Reproduction: install NumPy 2.3.5, SciPy 1.17.0, h5py 3.15.1 and FFmpeg;
provide the exact three file hashes from official SOFA distribution above as
inputs, original source receipt (CC0, exact source and PCM hash),
the source-built native CLI and C API reader whose SHA256 are pinned in
measure.py, and the exact Rank15 core Python port.

```sh
python -S measure.py # help only
python measure.py --run --ir-dir DIR --source-root ROOT \
  --receipt SPEECH_RECEIPT --reader CAPI_READER --output NEW_MEASUREMENT_JSON
```

The script verifies exact bytes and uses a single explicit source download,
holding original and derived human PCM only in memory. No production or DB
changes. A repeat may be blocked by source transport; do not substitute audio.
