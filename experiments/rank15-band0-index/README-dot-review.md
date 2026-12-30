# B2 bounded shortlist expansion + human evidence (review only)

Based on #1690 exact head 11c99f9516561b0793f6b51db3b98259f4d09786. No production path, source DB, default cap40, signed policy, ABI or renderer changed.

## Full-denominator synthetic benchmark
Official pool SHA256 f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc (114,575 rows), existing 3,256-label gallery selector. Full two-condition evaluation, 6,512 query events, no overflow excluded. Increasing cap40→96 retains all members of coarse cutoff ties; >96 remains explicit overflow rather than slicing labels. Original B2 non-overflow results unchanged (6,042/6,042); 96 and 192 same observed recall, 96 lower resource ceiling.

| Query | full8 cap40 top1 / top5 / overflow | B2 cap40 | B2 cap96 |
|---|---:|---:|---:|
| Synthetic whisper→voiced, n=3256 | 97 / 368 / 117 | 609 / 1418 / 394 | 687 / 1585 / 0 |
| Synthetic normal→normal wpm200, n=3256 | 1673 / 2711 / 9 | 2023 / 3006 / 76 | 2062 / 3073 / 0 |

Host p95 (single timing run) B2 whisper old15.45→16.51ms, voiced old13.01→12.09ms; do not interpret one-run timing differences as a product latency promise. `results-full.json` and original 300-per-condition `results.json` retain counts and timing. Candidate-only review; do not extend product hard cap or metadata limit using synthetic results alone.

## Independent human sectors
- Newly acquired Korean isolated 25 actual CC0 recordings/24 labels, three dependent rates, 75 rows, 2,149 codes. APK bank Top1 0/75, Top5 B2=1/75 vs full8=0; overflow11→0 with B2 cap96. Same actual recordings against official synthetic gallery Top1/Top5 0/75, overflow15→0. Dependent human-reference speed retrieval 1.5×24→25/25, 3×24→24/25; not independent lexical accuracy. HTTP429 stopped further collection.
- Newly acquired 7 actual CC0 voiceless IPA reference recordings, four dependent rates, 28 rows, 2,295 codes. All Korean bank queries OOD, no expected Korean label. Frame distinct 204→164; 20 cross-source projected collision groups; no whole-sequence collapse. Full8 overflow0/28, B2 cap40 overflow3/28.
- Reused actual human 296 prior observations/16,089 code positions (no new data from this sector). Source-dependent whisper 55/75→60/75; at 3× 15/25→13/25 regression. Whole-sequence collisions 0 but frame projection loses information.

Raw audio, DB files, bank files and prior receipt duplicates not included. New candidate codes are preserved with public source attribution, mode/condition tags, high bit UNKNOWN, zero verified hits, no canonical label acceptance or auto-training. Full actual human Korean whispered pairs remain unavailable. Keep B2 opt-in until genuine independent human evidence supports a new default.

See `README-overflow.md`, `human-ko/README.md`, `voiceless/README.md`, `prior-human/README.md`. Offline fixture tests: 3+3+2 = 8 checks in both ordinary and optimized runs; prior-human measurement reproduced byte-identical ordinary and -O. Noarg entry points are safe. Separate production alignment, word composition and physical device testing remain necessary.

## Follow-up review: why the actual human queries miss
See `human-failure/README.md`. Exact PCM/rank replay 75/75, original bounded truth/overflow metric parity 300/300. Full shortlist removal on official3256 bank still Top1 and Top5 0/75 with either metric; fixed -20 dB edge trim (median232 ms) also 0/75. APK full exhaustive Top1 0/75, B2 Top5 1/75. Covered official human median true fine rank full8 536/B2 1011 vs same-label synthetic fast controls 1/1; synthetic control Top1 12/20→17/20. Restricting to the known 20 labels post-hoc still only 12/75 Top1 both. This supports acoustic reference/representation-domain mismatch, not a proof of a specific biological or segmentation cause. The enriched candidate receipt metadata was rerun; all measured fields were byte-equivalent after excluding only the input pin labels.

`test_b2_contract.py` adds 3 bounded tests: exact 24-cutoff including all ties, K=23/26 mutation red, and DTW helper-to-query consistency. Ordinary and -O pass. Explicit local `--header` cross-check compiled the exact #1681 header Git blob 1317422983c779f67c0e17920240848c7484b03f and compares all 65,536 raw u16 words (high bit included), SHA256 b6cca8fe7387ec4a15c68973eb482f5567038980dc027a2ba250738ef092637d, 65,536/65,536 equal. Do not commit the header snapshot or executable. This is a codec contract, not measured classification of actual T0.
