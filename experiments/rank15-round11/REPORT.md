# 🎚️ 속삭토큰(Rank15) 11차 — 3구간 `bc`(초/중/종)·`Δbc` + `k512` | VAD 자동 바이패스 | 잡음에서 `F3(active)+bc` 적응 β

> **English summary:** Round 11 splits the band-energy feature into three segments, bypasses the VAD gate on clean input,
> and adapts feature weights in noise. All numbers come from synthetic speech with synthetic interference.

**To rerun** (folders under `experiments/`): in this repo: `rank15-expansion`, `rank15-round8`, `rank15-round10`, `rank15-round11`, `speech-sep-light`; local, not published: `rank15-pool`, `rank15-round5`, `rank15-round6` (and every `work/` data folder).

작성: 2026-12-28 KST
실험 디렉터리: `experiments/rank15-round11/`
공용 풀: `experiments/rank15-pool/main_pool.sqlite` (WAL, `busy_timeout=15000`)
**원본 무변경** (`rank15-public-syllables-v2.bin` sha256 `ab14ad06…a1ff`, `rank15-observations-exp-v2.bin` `a7a5984a…3f37`; `wkappbot-sdk` HEAD `020e9d5` worktree clean, 커밋·푸시·PR 없음). **주 DTW(`r4_best`) 불변** — 모든 새 피처는 DTW 밖 `+β·z_pair` 가산만. 모든 음원은 합성(eSpeak-NG WASM 1.52-dev + 자체 합성 간섭)이며 사람 음성 0건이다. 10차 원본(`round10/` 산출물·`r8_gen2.sqlite`·`r8_base.sqlite`)도 수정하지 않았다.

> **한 줄 요약**
> ① **축 1 — 3구간 `bc[1..6]`(18차원)으로 whisper 79.09%→84.0% (전체 88.01%→91.25%, +3.24pp)**. 10차 토큰 평균 `bc`(6)를 **dur25 3구간**(활성 프레임 구간의 앞 25% 초성 / 25–75% 중성 / 뒤 25% 종성, 각 `bc[1..6]`)으로 시간 정보를 살리면 **dev선택 β=128 → TEST(라벨 50/50 분리, 1,628라벨=6,512질의) equiv 91.23%(normal 98.68 / whisper 83.78), 통합 기준선 82.37%(71.71) 대비 +8.86pp(whisper +12.07pp; flip 717/140, McNemar p=4.8e-94)**. `k512`(재계산한 top-512 shortlist DTW)와 함께면 **equiv 91.34% (normal 98.65 / whisper 84.03), strict 81.42 / top-5 99.80** — 10차 최고(전체 13,024, r8 관례 z) **88.007 → 91.247 (+3.24pp), whisper 79.085 → 83.999 (+4.91pp)**. **whisper 85% 문턱은 0.8~1.0pp 못 미침**(단일 규칙 84.03, dev에서 고른 β 재조정(t4/f256/s160) 84.09, 구간별 β 84.21). `Δbc`(기울기 12차원) 단독·`seg+Δbc`·`seg+bc6`·L2 거리·구간별 β는 **dev 이득이 test로 이전하지 않거나 열위 → 기각**. `k512`는 shortlist recall whisper 99.14→99.80%(+43질의 회복)로 test +0.11pp, 대가로 후보 수 263→523(2.0×)·fine DTW 12.8→24.9 ms/q(1.95×). 추가 지연(호스트 CPython): 3구간 피처 204 µs/q(자체 FFT 포함; 스케치 밴드에너지 재사용 시 수십 µs) + 후보 512개 18차원 거리 16.7 µs/q ≈ **+0.22 ms/q**(k256 fine 12.8 ms의 +1.7%); 저장 18×float32 양모드 **458 KB**(int8 115 KB).
> ② **축 2 — `pad_frac > 0.25` VAD 자동 바이패스: clean 손실 0.0% 정확히 복원 + 잡음 생존율 유지**. 10차 VAD 게이트의 유일한 잔여 손실(clean rate1 normal 100→98.0, rate3 normal 58.3→50.0)을 없애기 위해 **초저잡음 감지기**를 같은 프레임 파워에서 계산(추가 FFT 0): `pad_frac` = 전체 프레임 중 `POWER_FLOOR(−60 dBFS)` 미만(=주변 고요) 비율. `pad_frac > 0.25`면 VAD를 끄고 프로덕션 스케치(POWER_FLOOR만)를, 아니면 VAD 게이트를 쓴다. **TEST(130라벨)**: clean 4셀 **rate1 normal 100.0(=기준선), rate1 whisper 72.0(=기준선), rate3 normal 50.0(=기준선), rate3 whisper 36.67(=기준선)** — VAD 단독(99.0/73.0/43.33/36.67) 대비 **clean 손실 0 (paired vs 기준선 0/0, n=260)**. 잡음 12셀 3-SNR 평균 **29.60%**(VAD 29.59, 기준선 11.10) — **잡음 회복 100% 유지(bypass vs 기준선 594/40, p=1.3e-127; vs VAD 11/20, net −9, p=0.15 ns)**, 3× 정상 타건은 오히려 27.78→35.56. clean 바이패스율 100%, 잡음 바이패스율은 percussive 0%(rate3 6.7%)·wind 0%·tap 12–17%(rate3 50–60%). **새 합성 잡음 90클립(다른 시드)에서 검출률 percussive 100%·wind 100%·tap 86.7%**.
> ③ **축 3 — 잡음에서 `F3(active_onset01)` 적응 β + `bc[1..6]`: 잡음 중립 유지·clean 회복**. 10차 `β128 고정`은 잡음 3-SNR 평균을 29.59→**20.07%로 망가뜨린다**. 축 2의 clean 감지기로 **clean→`F3A β128 + bc β64`, 잡음→`F3A β4 + bc β16`** 적응 규칙을 dev에서 고르면 TEST 잡음 평균 **29.56%**(기준선 29.59; vs F3A128 325/60, p=3.9e-45로 회피), **clean 평균 63.0→70.75%**(rate1 whisper 73→87, rate3 normal 43.33→53.33, whisper 36.67→46.67; vs 기준선 25/8, p=0.0046). **잡음에서 `bc[1..6]`의 추가 이득은 미확인**: dev 소폭 +(noise eq1 +0.43pp, β16), TEST `F3A16+bc16` vs `F3A16` **42/41, net +1, p=1.0 (ns)**, β32는 −12 → **중립 판정**.
> ④ 풀 적재: **R11 4,770행(전부 noisy+`잡음포함`) → 누적 113,279행** (ko 109,699 + en-us 3,580; clean 83,253 + noisy 30,026).

---

> The SHA256 values below are of the files as first run; a later run-guard edit changed some scripts, so their hashes differ now.

## 0. 최종 확정 코드 기준본 (재사용 · 직접 인용 · SHA256)

`wkappbot-sdk` HEAD `020e9d59948b1d1ee115311e992109c7ea410268` (worktree clean). 10차와 동일한 기준본을 재사용했고 파일 내용은 변하지 않았다.

| 역할 | 파일 | 실제 사용한 정의 | SHA256 |
|---|---|---|---|
| Rank15 검색 기준 | `wkappbot-sdk/experiments/rank15-expansion/rank15_core.py` | `sketch`, `HANN`, `BAND_BINS`, `POWER_FLOOR`, `MAX_CODES`, `pack_codes` | `b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a` |
| 주 DTW `r4_best` | `wkappbot-sdk/experiments/rank15-expansion/rank15_round4.py` | `variants()['cmvn48_huber_hyb_setrank0.5_b8']`, `_attach_g1`, `fast_dtw` | `71ac79643324c16212712fb55046593a12a9d6f18fe76491ce07163edcd7009b` |
| shortlist 규칙 | `experiments/rank15-round6/rank15_round6.py` | `shortlist_by_rule`(hamm32 top-512), `_b_dump_chunk`, `_count_truth`, `aux_vectors` | `2a829685f970506ad05073f4eac9594a2ec5aa775de52989b488daca90a06f1c` |
| 8차 F3 | `experiments/rank15-round8/r8_features.py` | `_spectrum_feats`, `CORE3`, `ANCHORS` | `b01e3655839812a1de5b076c88e6e473973f72083e5ea34f902ec77588dd4aa3` |
| gen2 평가 엔진 | `experiments/rank15-round8/r8_gen2.py`, `r8_eval.py` | `build_gen2_state`, `gen2_f3_pair_cost`, `evaluate`/`prepare_dump`/`combine_modes`/`zscore_pairs` (산출물 `gen2_dump_k256_{0,1}.npz`, `gen2_auxz_k256_{0,1}.npz`, `feat_base/gen2.npz` 그대로 읽기) | `1b1a99642d7b92378ccd2d77cc20909fd87c20323838ca21591bfca6c871c94b` · `524fec7f1e9d43dfcfc1aab1ee3b7ec3a3a32330eb868a6ef3648369b6eb3fa4` |
| 10차 VAD | `experiments/rank15-round10/vad_gate.py` | `frame_features`, `vad_prob`, `smooth_mask`, `gate_frames`, `audio_gate`, `load_model` (`work/vad_model.json` 그대로) | `b0f0cb76937d391b66f443e110e79469c058ce7f993428c3121c8ad4dbbe96cb` |
| 10차 `bc` 피처 | `experiments/rank15-round10/vocoder_feats.py` | `token_features` (`bc[1..6]`, `frame_mask` 옵션) + `work/voc_feat_base.npz`(갤러리 bc) | `94b798316a5fb6c5a3de47d50c0b0cdd8d7905e8c4e42451e1be220aca5d7c33` |
| 간섭·평가셋·시드 | `experiments/speech-sep-light/interference.py`, `eval_rank15.py` | `make_interference`, `mix_snr`, `to_pcm`, `INTERFERENCES`, `SNRS`, `SEED=20261228`; `load_gallery`, `_labels`, `_atempo3` | `3c332ac188b26a79a57472c2d5ad6d0b436897124efc38afdaa665f37ff0f65c` · `fa3c40fe9e540b234d450eb485a7865fb6d2dd9e779155a5edcc4169f964f89a` |
| 풀 DB 적재 | `experiments/rank15-pool/pool_ingest.py` | `connect`, `sha_key`, `tags_for`, `insert_rows`, `SOURCE_WASM`, `SYNTH_WASM` | `8c73ac807ab3a38e3f7a4c71231f104ee14af34b3edefda6e3c41437fc5f20b5` |

**신규 (r11, `experiments/rank15-round11/`)**

| 파일 | 내용 | SHA256 |
|---|---|---|
| `r11_feats.py` | 3구간 `bc`(18)·`Δbc`(12) 피처·추출(`extract base/gen2`)·통계·지연 | `54068126cff938bfddf21fdacc3b8e1e18aceaf7f1861faf1a57d8ed032e3537` |
| `r11_k512_dump.py` | gen2 `k512` shortlist·`r4_best` DTW 페어 덤프(256질의 청크 재개) | `16a4985074b2737b39c4e56817ea67f27acd01312ed7e8fbdb144e600155303c` |
| `r11_axis1_eval.py` → `results-axis1-gen2.json` | gen2 dev/test 분리 평가·17개 피처 패밀리 β 스윕·k256/k512 | `672cad9a47ee8620bf9b996345a7b61859bdee3c5643aa4142e121ccada9ec99` |
| `r11_axis1_combo.py` → `results-axis1-combo.json` | dev 조합 스윕(seg+Δbc, seg+bc6, L2, k512, β 세분) | `591825515856ade3754292008869f44fa4282bb60e9fad32f7291015e80a081e` |
| `r11_axis1_segweights.py` → `results-axis1-segweights.json` | 구간별 β(초/중/종 독립) dev 탐색 | `1d53c357c26c03d2171e8cab1da7881421d30ddab40f3388690a774b7bbf8f4e` |
| `r11_axis1_betatune.py` → `results-axis1-betatune.json` | β_trans×β_F3×β_seg dev 공동 튜닝(105점) | `b59aff0584a34af1d08d6d8479361e79d071fd5b8ffd307de43313c58fb64d8b` |
| `r11_axis2_bypass.py` → `results-axis2-bypass.json` | 잡음바닥 프록시 6종·바이패스 규칙 dev 선택·test 평가 | `b1d34d8ef44369a0bc51e8f59a7cd32f574f52c27392686cfe226d401fb924ed` |
| `r11_axis3_noise.py` → `results-axis3-noise.json` | 잡음 환경 `F3(active)+bc` 적응 β (dev 선택·test) | `3358acef0d607532c03b655a5eeed77204988f8a7125a69f6582f26b11d2e42c` |
| `pool_ingest_r11.py` → `pool-ingest-r11.json` | 풀 적재(멱등) | `05f9dc67327f39905b04ff6e0a855c7dec294aef470a0132c181ab9b9d845db8` |
| `work/seg_feat_base.npz` / `seg_feat_gen2.npz` | 3구간 피처(2,3256,[2],…) | `807d468f…15bc4` / `d80db783…a7091` |
| `work/gen2_dump_k512_0.npz` / `_1.npz` | k512 페어 덤프(3.41M/3.43M 페어) | `565ea20f…5188e8` / `490228ce…5471b2` |
| `work/axis2_proxy.npz`, `work/axis3_bc.npz` | 5,200클립 프록시 / bc 피처 | `8465240d…aab19` / `8d10fac5…b7a11` |
| `results-axis1-latency.json`, `results-axis1-perspeed.json`, `r11-feature-stats.json` | 지연·저장량 / 속도별 / 피처 통계 | `17bc6e28…d5546` · `791d5ec1…7ab4` · `eea87da6…3cedd` |

---

## 1. 엄격한 dev/test 분리 (라벨 단위)

10차의 문제(β 선택과 채점이 같은 gen2 13,024질의에서 이뤄짐)를 피하기 위해 **해석·선택은 DEV, 최종 채점은 TEST**로 라벨 단위 분리했다.

| 축 | 데이터 | DEV | TEST | 분리 방식 |
|---|---|---|---|---|
| 축 1 (gen2 13,024질의) | 3,256 라벨 × 2모드(normal/whisper) × 2속도(120/200 wpm) | **1,628 라벨 = 6,512질의** (normal 3,256 / whisper 3,256) | **1,628 라벨 = 6,512질의** | 라벨 codepoint 기준 50/50 (`np.random.default_rng(20261228).permutation(3256)`), 동일 분할을 축 2·3과 공유하지 않는 별도 라벨 집합 |
| 축 2·3 (r10 축1 평가셋) | 260 라벨(200 @1× + 60 @3× atempo) × 2모드 × {clean + 3간섭×3SNR} = 5,200클립 | primary 100 + fast 30 라벨 (DEV 2,600클립) | primary 100 + fast 30 라벨 (TEST 2,600클립) | primary 라벨 `default_rng(20261228)`, fast 라벨 `default_rng(20261229)` 각 50/50 |

* **z-표준화 누수 차단**: 모든 보조비용의 pair-z(평균/표준편차)를 **DEV 페어에서만 적합**하고 같은 통계로 TEST 페어에 적용했다(trans·F3C·bc 계열 전부). 갤러리 z(3,256 라벨)는 갤러리(기준) 통계로 학습과 무관하다.
* **β 선택**: 각 피처 패밀리의 β는 DEV top-1 equiv 최대로 선택(동률 시 whisper). TEST는 선택된 한 점을 한 번만 채점.
* **재현 확인(전체 13,024, r8 관례)**: `k256 r4_best` **75.054** (strict 65.533, top5eq 97.221; normal 85.473 / whisper 64.635); `k256 + trans4 + F3C128` 통합 기준선 **82.287** (strict 72.420, top5 98.411; 93.351 / 71.222) — 8·10차 수치와 소수점 셋째 자리까지 일치. `r11_feats.bc` == `vocoder_feats.bc` 최대 오차 **0.0** (동일 산식 확인).

---

## 2. 축 1 — 3구간 `bc[1..6]` + `Δbc` (+ `k=256/512` shortlist)

### 2.1 피처 정의 (`r11_feats.py`)

* 프레임 격자·활성 프레임은 10차와 동일: 패딩(앞뒤 0) 제거 음성 격자, 512/160 Hann, 활성 = 프레임 파워 ≥ `POWER_FLOOR`(−60 dBFS).
* 프레임별 `bc[1..6]` = 10차 `vocoder_feats`와 동일 산식(8밴드 에너지 비율 → `ln(r+1e-6)` → 밴드 평균 제거(c0 제거) → DCT-II `k=1..6`).
* **3구간 분할(활성 프레임 순서·위치 기준)**: `pos=(frame_idx−first)/(last−first)`.
  - `dur25`(채택): onset `pos<0.25` · vowel `0.25≤pos<0.75` · coda `pos≥0.75`
  - 비교 분할: `count3`(활성 프레임 3등분), `time3`(1/3·2/3 컷), `energy3`(누적 전력 1/3·2/3 컷). 빈 구간이 나오면 count3로 폴백(이번 데이터에서는 폴백 0; 활성 프레임 최소 15개).
* **`seg18`** = `[mean_bc(onset) ‖ mean_bc(vowel) ‖ mean_bc(coda)]` (18 float).
* **`delta12`** = `[mean_bc(vowel)−mean_bc(onset) ‖ mean_bc(coda)−mean_bc(vowel)]` (12 float, 초→중·중→종 기울기).
* **거리**: 갤러리 3,256 라벨(속도 160 base PCM)의 dim별 z-통계로 질의·갤러리 피처를 z화 → **후보별 mean |Δz|**(차원 평균 L1) → DEV 페어에서 pair-z 적합 → `final = r4_best(DTW) + 4·z(trans) + 128·z(F3 C_onset01) + β·z(피처)`.
* 갤러리 피처는 base PCM(160 wpm), 질의 피처는 gen2 PCM(120/200 wpm) — 누수 없음(8·10차와 동일).

### 2.2 DEV 패밀리 스윕 → TEST (k256, 라벨 분리 6,512질의; β는 DEV 선택, z는 DEV 적합)

기준선: DEV 통합 82.22% / TEST 통합 **82.37%** (normal 93.03 / whisper 71.71; strict 72.82 / top5 98.54). TEST `r4_best` 단독 75.15% (85.44 / 64.87).

| 피처 패밀리 | β (DEV 선택) | DEV equiv (n / w) | **TEST equiv** | TEST normal | TEST whisper | TEST strict | TEST top5eq |
|---|---:|---:|---:|---:|---:|---:|---:|
| `bc6` (10차 토큰 평균) | 64 | 88.14 (97.08/79.21) | 87.85 | 96.78 | 78.93 | 78.06 | 99.12 |
| `count3:seg` | 128 | 90.74 (97.94/83.54) | 90.11 | 98.10 | 82.12 | 80.39 | 99.36 |
| `time3:seg` | 128 | 90.53 (97.48/83.57) | 89.91 | 97.76 | 82.06 | 80.14 | 99.42 |
| `energy3:seg` | 128 | 89.53 (97.76/81.30) | 89.44 | 97.97 | 80.90 | 79.62 | 99.22 |
| **`dur25:seg` (채택)** | **128** | **91.25 (98.31/84.18)** | **91.23** | **98.68** | **83.78** | **81.31** | **99.46** |
| `dur25:delta` | 128 | 89.76 (98.06/81.45) | 89.51 | 98.03 | 80.99 | 79.67 | 99.36 |
| `dur25:segdelta` (30) | 128 | 90.91 (98.34/83.48) | 90.86 | 98.53 | 83.20 | 80.96 | 99.48 |
| `dur25:bcdelta` (18) | 128 | 90.53 (98.13/82.92) | 90.56 | 98.22 | 82.89 | 80.65 | 99.40 |
| count3:segdelta | 128 | 90.00 | 89.57 | 97.82 | 81.33 | 79.76 | 99.39 |
| time3:segdelta | 128 | 89.97 | 89.56 | 97.57 | 81.54 | 79.81 | 99.39 |
| energy3:delta | 64 | 86.64 | 86.90 | 97.60 | 76.20 | 77.14 | 98.97 |

* **채택: `dur25:seg` β128 (k256)** — TEST 91.23%(normal 98.68 / whisper 83.78), 통합 기준선 대비 **+8.86pp**, paired(equiv) **gain 717 / loss 140, p=4.77e-94**. 10차 `bc6`(78.93) 대비 whisper **+4.85pp**.
* **`Δbc`는 단독으로 약함**(89.51%, whisper 80.99). `seg+Δbc`(90.86)·`seg+bc6`(dev 91.124)·`count3+time3`(dev 91.186) 모두 `dur25:seg` 단독보다 낮아 기각. `L2` 거리(dev 90.71 최고)도 L1보다 열위 → 기각.
* **구간별 β**(초/중/종 독립 β): dev 최고 (128,128,64) → dev 91.85%/whisper **85.44%**지만 **TEST 91.35% / whisper 84.21%** — dev 이득이 test로 이전하지 않음(과적합) → 기각(균일 β 유지).

### 2.3 `k=512` shortlist (r4_best 그대로, top-512 hamm32 재계산) + 최종 후보

`r11_k512_dump.py`로 gen2 13,024질의의 top-512 shortlist를 새로 뽑아 `r4_best` DTW를 다시 계산(청크 재개, 모드당 226 s/4워커). k256 덤프는 그대로 재사용.

| shortlist | mean 후보 수 | shortlist recall normal / whisper | TEST `r4_best` | TEST 통합 기준선 | TEST + `dur25:seg` β128 | TEST + β재조정(dev) |
|---|---:|---|---:|---:|---:|---:|
| k256 | 262.6 / 264.4 | 6512/6512 · **6456/6512 (99.14%)** | 75.15 | 82.37 | **91.23** (98.68 / 83.78) | — |
| **k512** | 523.5 / 526.0 | 6512/6512 · **6499/6512 (99.80%)** | 75.11 | 82.42 | **91.34 (98.65 / 84.03)**, strict 81.42 / top5 99.80 | **91.55 (99.02 / 84.09)**, strict 81.67 / top5 99.79 |

* k512가 k256이 놓친 질의 **43개 회복, 0개 상실** → TEST equiv +0.11pp (91.23→91.34). paired vs 통합 기준선 **720/139, p=3.30e-95**.
* dev 공동 β 튜닝(trans×F3×seg 105점, DEV 최고 t4/f256/s160 → dev 91.52): **TEST 91.55% (normal 99.02 / whisper 84.09)**, paired 735/140 **p=4.31e-98** (테스트 한 번 채점). 이득 대부분은 normal(98.65→99.02)이고 whisper는 84.03→84.09로 정체.
* 속도별(TEST, k512): 통합 기준선 whisper 120 wpm 72.73 / 200 wpm 70.95 → `dur25:seg` β128 **83.66 / 84.40**; normal 91.95/94.04 → 98.34/98.96.
* **전체 13,024 참고치(r8 관례 z, k256 `dur25:seg` β128)**: equiv **91.247** (strict 81.096, top5eq 99.501, normal 98.495 / whisper **83.999**) — 10차 최고(88.007 / 79.085) 대비 **+3.240pp / whisper +4.914pp**.
* **85% 도전 결과**: 최고 TEST whisper **84.21%**(구간별 β, dev 과적합), 단일 규칙(β128) **84.03%** — 10차 79.085 대비 +4.9pp지만 **85%에는 0.9pp 부족**함을 명시한다.

### 2.4 추가 지연·저장량 (호스트 CPython 3.12 / numpy 2.5.4, 4코어)

| 항목 | 측정값 | 비고 |
|---|---:|---|
| `token_seg_features` 1분할 (자체 FFT 포함) | **203.7 µs/q** | 10차 `bc6` 139.6 µs/q(같은 자체 FFT 포함) → 구간화 +64 µs |
| 4개 분할 전부 한 번에 | 285.3 µs/q | FFT 1회 공유; 분할당 추가 ~27 µs |
| 후보 512개 거리 (mean L1): D6 / **D18** / D30 | 11.1 / **16.7** / 20.2 µs/q | 10차 D6 250후보 8.3 µs/q와 동급 |
| 전체 갤러리(3,256) dense: D18 | 98.6 µs/q | 오프라인 harness용 |
| 피처+거리 합계(D18) | **≈ +0.22 ms/q** | `r4_best` fine k256 12.8 ms/q의 **+1.7%** |
| `k512` fine DTW 비용 | k256 12.8 → **k512 24.9 ms/q** (×1.95) | 후보 263→523(×2.0); 덤프 벽시계 3분→3.8분/모드(4워커) |
| 갤러리 저장(양 모드, float32): D6 / **D18** / D30 | 152.6 / **457.9** / 763.1 KB | `delta12`는 +305 KB; int8 양자화 시 D18 **114.5 KB** (D6 38.2 KB) |

→ 프로덕션에서는 스케치가 이미 계산한 밴드 에너지를 재사용하면 프레임별 `bc` FFT도 생략 가능(10차와 같은 경로). **Android 실측 아님.**

---

## 3. 축 2 — 초저잡음 감지 VAD 자동 바이패스

### 3.1 규칙 (추가 FFT 0: `vad_gate.frame_features`의 프레임 파워 재사용)

* **프록시 `pad_frac`** = 전체 512/160 프레임 중 `POWER_FLOOR(−60 dBFS)` 미만 프레임 비율(= 발화 앞뒤 패딩·고요 구간 비율). 깨끗한 클립은 패딩이 실제 0이라 `pad_frac` 0.36–0.66, 연속 잡음이 섞이면 잡음이 패딩까지 올려 `pad_frac`→0(통계: clean p10 0.361/p50 0.605/p90 0.658; percussive/tap/wind@모든 SNR p50 ≤0.16, wind p50 0.0).
* **규칙**: `pad_frac > 0.25` → **VAD 바이패스**(프로덕션 `POWER_FLOOR` 스케치 그대로 사용), 그 외 → VAD 활성 프레임 게이트(`vad_gate.gated_sketch`).
* 비교 프록시(모두 같은 프레임에서 계산, dev 66개 규칙 스윕): `off_ratio_db`(VAD-off/on 에너지 dB), `rej_ratio_db`(above-floor 중 VAD 거부/유지), `rej_frac`, `gate_frac`, `pad_noise_db`(패딩 구간 평균 전력 / above-floor 평균 전력 dB). `off_ratio_db<−25`는 dev 전체 40.50%(가장 높음)지만 **clean eq1 80.77% < 기준선 82.69%**(clean 손실)로 탈락.
* **선택 기준(dev)**: clean eq1 ≥ 기준선 clean(손실 0)인 23개 규칙 중 전체 eq1 최대 → **`pad_frac > 0.25`** (dev overall 39.77%, clean 82.69% = 기준선과 동일, noise 35.00%).

### 3.2 TEST 결과 (130라벨, 2,600클립; r10 raw 레코드의 `baseline`/`vad` 결과 재사용)

**clean (손실 0)** — top-1 equiv %

| 셀 | 기준선(POWER_FLOOR만) | VAD 단독 | **바이패스 규칙** |
|---|---:|---:|---:|
| rate1 normal | 100.0 | 99.0 | **100.0** |
| rate1 whisper | 72.0 | 73.0 | **72.0** |
| rate3 normal | 50.0 | 43.33 | **50.0** |
| rate3 whisper | 36.67 | 36.67 | **36.67** |
| 4셀 평균 | 64.67 | 63.00 | **64.67** |

* paired(equiv, TEST clean n=260): **바이패스 vs 기준선 0 gain / 0 loss (p=1.0)** — 정확히 손실 0. VAD vs 기준선 2/4.
* 바이패스율: clean 100%(rate1 normal/whisper, rate3 normal/whisper).

**잡음 (3-SNR 평균 top-1 equiv %)** — 바이패스 vs VAD vs 기준선

| rate·모드·간섭 | 기준선 | VAD | **바이패스** | 바이패스율 |
|---|---:|---:|---:|---:|
| rate1 normal percussive_135bpm | 3.00 | 47.67 | **47.67** | 0% |
| rate1 normal tap_irregular | 40.67 | 53.33 | 52.00 | 13–17% |
| rate1 normal wind_gust | 0.00 | 27.33 | **27.33** | 0% |
| rate1 whisper percussive_135bpm | 1.33 | 44.33 | **44.33** | 0% |
| rate1 whisper tap_irregular | 19.33 | 34.67 | 31.67 | 12–17% |
| rate1 whisper wind_gust | 0.00 | 30.00 | **30.00** | 0% |
| rate3 normal percussive_135bpm | 3.33 | 25.56 | **25.56** | 6.7% |
| rate3 normal tap_irregular | 32.22 | 27.78 | **35.56** | 50–60% |
| rate3 normal wind_gust | 1.11 | 7.78 | **7.78** | 0% |
| rate3 whisper percussive_135bpm | 7.78 | 18.89 | 15.56 | 6.7–13.3% |
| rate3 whisper tap_irregular | 22.22 | 24.44 | **24.44** | 50–60% |
| rate3 whisper wind_gust | 2.22 | 13.33 | **13.33** | 0% |
| **12셀 평균** | **11.10** | **29.59** | **29.60** | |

* paired(equiv, TEST 잡음 n=2,340): **바이패스 vs 기준선 594/40, net +554, p=1.27e-127** (VAD 회복 유지); **vs VAD 11/20, net −9, p=0.15 (ns)** — 잡음 생존율 유지.
* tap_irregular는 조각(불규칙 타건) 사이가 고요해 `pad_frac`가 높게 나와 rate3에서 50–60%가 바이패스됨 — rate3 normal tap은 오히려 +7.8pp(VAD가 빠른 발화를 깎는 손실 회피), rate1 tap은 −1.3pp(normal)/−3.0pp(whisper), rate3 whisper percussive는 −3.3pp.
* **새 합성 잡음 90클립 검출 확인**(다른 시드, `pool_ingest_r11.py`): `pad_frac ≤ 0.25`(잡음으로 검출) 비율 **percussive 100% · wind 100% · tap 86.7%** — 조각 잡음의 13%는 여전히 clean으로 오판(한계).

---

## 4. 축 3 — 잡음 환경 `F3(active_onset01)` + `bc[1..6]` 적응 β

10차 축1 평가셋의 `vad` 프론트엔드 레코드(5,200클립: sel, `r4_best` 점수 `sc`, `f3A` 원시 pair 비용)를 그대로 재사용. 새로 계산한 `bc[1..6]`은 **VAD 활성 프레임 마스크로 제한**(`vocoder_feats.token_features(pcm, frame_mask=mask)`; 마스크 없이 뽑으면 잡음에서 무너진다는 10차 §2.3 결과) + 평문(plain) 변형 비교. 갤러리 bc는 r10 `voc_feat_base.npz`의 clean base bc. pair-z는 DEV 레코드의 (모드×rate) 페어에서 적합.

**적응 규칙 (DEV 선택)**: 축 2의 clean 감지기 `pad_frac > 0.25` → clean이면 **`F3A β128 + bc β64`**, 잡음이면 **`F3A β4 + bc β16`**.
* DEV clean 4셀 평균: `f3A128+bc64` 78.42% (clean 단독 최고; `f3A64+bc64` 76.83, `f3A128`만 75.67, `f3A16` 74.5).
* DEV 잡음 12셀 평균: `f3A4+bc16` 30.68% (`f3A8+bc16` 30.61, `bc16`만 30.58, 기준선 30.40; `f3A16` 30.17, `f3A128` 19.77).

**TEST (2,600클립 = 1,300 clean + 1,300 잡음), top-1 equiv %**

| 설정 | 잡음 12셀 평균 | clean 4셀 평균 | clean r1 normal | clean r1 whisper | clean r3 normal | clean r3 whisper |
|---|---:|---:|---:|---:|---:|---:|
| `r4_best`(VAD) 기준선 | 29.59 | 63.00 | 99.0 | 73.0 | 43.33 | 36.67 |
| + `F3A β16` 고정 | 28.91 | 65.92 | 100.0 | 77.0 | 46.67 | 40.0 |
| + `F3A β128` 고정 (10차 방식) | **20.07** | 68.00 | 97.0 | 85.0 | 53.33 | 36.67 |
| + `F3A16 + bc16` | 29.26 | 68.08 | 100.0 | 79.0 | 50.0 | 43.33 |
| **적응 β (clean 128/64 · 잡음 4/16)** | **29.56** | **70.75** | 96.0 | **87.0** | **53.33** | **46.67** |

잡음 간섭별 3-SNR 평균(적응 β vs 기준선): r1 normal percussive 47.0 vs 47.67 · tap 51.0 vs 53.33 · wind 24.33 vs 27.33; r1 whisper percussive 46.0 vs 44.33 · tap 34.0 vs 34.67 · wind 28.0 vs 30.0; r3 normal 25.56/27.78/7.78 = 동일 · r3 whisper 18.89/31.11/13.33 vs 18.89/24.44/13.33.

* paired(equiv): **적응 vs `r4_best` clean 25/8, net +17, p=0.0046** (clean 회복); **잡음 50/65, net −15, p=0.19 (ns)**; **적응 vs `F3A β128` 잡음 325/60, p=3.9e-45** (β128 고정의 잡음 피해를 회피); **`F3A16+bc16` vs `F3A16` 잡음 42/41, net +1, p=1.0 (ns)**, `bc32`는 67/79 −12 (p=0.36).
* 정리: **F3 active 앵커의 β는 모드/SNR에 따라 반드시 스위치해야 한다(clean β128, 잡음 β4–16).** 잡음에서 `bc[1..6]`의 추가 이득은 **dev 소폭(±0.4pp) → TEST 미확인(중립)**; clean에서 `bc β64`는 whisper +2pp 기여.

---

## 5. 판정 (채택 / 기각)

| 항목 | 판정 | 근거 (핵심 수치) | 조건·주의 |
|---|---|---|---|
| **3구간 `bc[1..6]` (dur25: 초 25%/중 50%/종 25%)** | **채택 (Top 1)** | TEST equiv 91.23%(whisper 83.78), 통합 82.37%(71.71) 대비 +8.86pp; 10차 `bc6` 78.93→83.78 whisper; paired 717/140 p=4.8e-94. 전체 13,024 r8-z: 91.247 (normal 98.495/whisper 83.999) = 10차 88.007/79.085 대비 +3.24pp/+4.91pp | **85% 미달(+0.9pp)**; β128은 DEV 선택, TEST 1회; 합성 전용 |
| **`Δbc`(초→중, 중→종) 12차원** | **기각 (단독)** | TEST 89.51%(whisper 80.99) < seg18 91.23%; `seg+Δbc` 90.86%로도 seg 단독 미만 | seg에 합치면 소폭 손해 |
| **구간 분할 정의** | count3/time3/energy3 | TEST 90.11/89.91/89.44 < **dur25 91.23** | dur25 채택 |
| **`k=512` shortlist** | **조건부 채택 (소폭)** | TEST 91.23→91.34 (+0.11pp), whisper 83.78→84.03; shortlist recall 99.14→99.80%(+43 회복, 0 상실); 대가: 후보 263→523(×2.0), fine DTW 12.8→24.9 ms/q(×1.95) | 10 ms 예산 관점에선 +12 ms/q는 큰 비용 → 정확도 우선 시만 |
| **β 공동 재조정 (t4/f256/s160, k512)** | **조건부 채택** | DEV 선택 → TEST 91.55% (99.02/84.09), paired 735/140 p=4.3e-98 | 105점 dev 그리드 선택(낙관 여지); whisper 이득 미미, normal 중심 |
| **구간별 β (초/중/종 독립), L2 거리, seg+bc6, count3+time3** | **기각** | dev 최고라도 TEST 이득 0.02~0.2pp 또는 열위; L2 dev 90.71 < L1 91.25 | dev 과적합 확인 |
| **`pad_frac > 0.25` VAD 바이패스** | **채택** | clean 4셀 기준선과 완전 동일(0/0, n=260) — rate1 100/72, rate3 50/36.67; 잡음 12셀 평균 29.60 vs VAD 29.59 vs 기준선 11.10; vs 기준선 594/40 p=1.3e-127; vs VAD 11/20 p=0.15 ns | 3× tap 50–60% 바이패스(rate1 tap −1.3~−3pp, rate3 normal tap +7.8pp); 새 잡음 tap 검출 86.7% |
| `off_ratio_db`/`rej_*`/`gate_frac`/`pad_noise_db` | **기각** | dev에서 clean 손실 발생(off_ratio −25: clean 80.77 < 82.69) 또는 전체 하위 | `pad_frac`가 최선 |
| **`F3(active_onset01)` 적응 β (clean 128 / 잡음 4–16)** | **채택** | TEST clean 평균 63.0→70.75(r1 whisper 73→87), 잡음 29.56 vs 기준선 29.59; F3A128 고정의 잡음 피해(20.07)를 회피(325/60, p=3.9e-45) | clean 감지기 의존(축 2와 동일 규칙) |
| **잡음에서 `bc[1..6]` 가산** | **기각/중립** | TEST `F3A16+bc16` vs `F3A16` 42/41 net +1 p=1.0; bc32 −12 | dev +0.4pp 신호가 TEST에서 재현 안 됨 |
| **clean에서 `bc β64` 가산** | **조건부** | clean 평균 68.08(F3A16+bc16) → 적응 70.75; r1 whisper 79→87 | bc 마스크=VAD, clean에서 사실상 plain |

---

## 6. 한계 (정직 고지)

1. **합성 전용**: eSpeak-NG WASM `ko`/`ko+whisper` 음절·문장 + 자체 합성 간섭 3종(비트/타건/바람). 사람 음성·실마이크·실환경 0건. "whisper"는 `ko+whisper` 기계 합성음이다.
2. **축 1 target 미달**: whisper TEST 최고 84.21%(구간별 β, 과적합), 단일 규칙 84.03%; 전체 r8-z 13,024 기준 83.999% — 85%에 0.9–1.0pp 못 미침. 남은 오류 원인 분석(초성/모음/종성 분해)과 추가 신호가 필요하다.
3. **dev/test 분리의 한계**: 라벨 단위 50/50 분리(seed 고정)로 β·임계값·z 통계를 DEV에만 적합했지만, DEV에서 여러 패밀리·105점 그리드를 비교해 최고를 고른 선택 낙관이 남는다(특히 β공동 튜닝·구간별 β). 반대로 10차 기준선의 β(trans4·F3C128)는 8차 전체셋에서 정해진 사전 상수로 그대로 썼다.
4. **축 2·3 표본**: TEST 130라벨(primary 100 + fast 30) → rate1 셀당 100질의(±~5pp), rate3 셀당 30질의(±~9pp). clean 셀 paired는 n=260으로 작다(p=0.0046은 25/8). 잡음 판정은 `pad_frac` 기반이라 조각 잡음(tap)에서 오판(새 잡음 검출 86.7%) — **다른 잡음(비정형 음악, 말소리 간섭, 저수준 연속 잡음)**으로의 일반화 미검증.
5. **축 3의 `bc`**: 잡음에서의 bc 가산은 dev 소폭(+0.4pp)·TEST 중립. 적응 규칙은 clean 감지기(pad_frac)에 의존하므로 축 2 감지기가 틀리는 조건(조각 잡음 rate3 등)에서는 clean β128이 잡음에 적용될 수 있다(적응 TEST 잡음 29.56은 그런 경우를 포함한 값).
6. **지연은 호스트 CPython 수치** — Android Kotlin/ART 실기기 측정 아님. 3구간 피처는 자체 FFT 포함 204 µs/q이며, 프로덕션에서 스케치 밴드에너지 재사용 시 더 낮아질 수 있다(미측정). `k512`는 fine DTW가 2배(12.8→24.9 ms/q, 단일 프로세스 샘플 128질의).
7. **`k512` 덤프는 재개 청크 파일(`work/k512_chunks/`, 모드당 26청크)**으로 조립했다. 조립 검증: 페어 수 3,409,049(mode0)/3,425,270(mode1), `rec` 6512/6512·6499/6512, shortlist recall과 일치.
8. **축 2·3은 r10 raw 레코드의 `baseline`/`vad` 점수행렬을 그대로 재사용** — 그 결과는 r10이 이미 고정한 shortlist·DTW·시드 규칙에 종속된다.

---

## 7. `main_pool.sqlite` 적재 현황 (2026-12-28)

스크립트 `pool_ingest_r11.py` (멱등: `INSERT OR IGNORE`, 결정론적 행 순서, 재실행 `inserted 0` 확인). **origin `R11_3SEG_BYPASS`, round `r11-3seg-bypass` — 신규 4,770행, 전부 `noise='noisy'` + 태그 `"잡음포함"`** (무노이즈 신규 0; 태그 위반 0). `SCHEMA.md`에 `origin=R11_3SEG_BYPASS` 항목 추가.

| 묶음 | 행 수 | 태그 |
|---|---:|---|
| 바이패스 규칙 출력 음절 믹스 (260라벨×2모드×9) | 4,680 | `r11-3seg-bypass`, `syllable-mix`, `derived`, `noise:<kind>`, `snr:<x>dB`, + `bypass:clean-pad_frac` 또는 `vad-gated`+`vad:energy_spectral_logistic` |
| 바이패스 감지기 검증용 새 합성 잡음 (3종×30시드) | 90 | `bypass-calib-noise`, `noise-only`, `derived`, `noise:<kind>` |
| **합계** | **4,770** | |

**풀 누적: 108,509 → 113,279행** (ko 109,699 + en-us 3,580; clean 83,253 + noisy 30,026). 프루닝·대표선발·삭제 0건.

---

## 8. 산출물 · 재현 · 검증

### 재현 명령
```sh
cd experiments/rank15-round11
python3 r11_feats.py extract base && python3 r11_feats.py extract gen2 && python3 r11_feats.py stats
python3 r11_feats.py latency                                   # µs/q · KB
python3 r11_k512_dump.py dump --mode 0 --budget 235            # 재개 가능(청크 단위)
python3 r11_k512_dump.py dump --mode 1 --budget 235
python3 r11_k512_dump.py assemble --mode 0 && python3 r11_k512_dump.py assemble --mode 1
python3 r11_axis1_eval.py                                      # results-axis1-gen2.json (~46 s)
python3 r11_axis1_combo.py                                     # results-axis1-combo.json (~22 s)
python3 r11_axis1_segweights.py                                # results-axis1-segweights.json (~20 s)
python3 r11_axis1_betatune.py                                  # results-axis1-betatune.json (~12 s)
python3 r11_axis2_bypass.py proxy && python3 r11_axis2_bypass.py eval   # results-axis2-bypass.json (~11 s)
python3 r11_axis3_noise.py feats && python3 r11_axis3_noise.py eval     # results-axis3-noise.json (~30 s)
python3 pool_ingest_r11.py --ingest                                     # 멱등 (재실행 inserted 0)
```

### 검증
* **원본 불변**: `rank15-public-syllables-v2.bin` `ab14ad0673…c0a1ff`, `rank15-observations-exp-v2.bin` `a7a5984ad…63f37`; `wkappbot-sdk` HEAD `020e9d5`, `git status` 비어 있음, 커밋·푸시·PR 없음. `round10/`·`round8/work/` 파일 수정 없음(읽기만).
* **기준선 재현**: gen2 전체 13,024에서 `k256 r4_best` 75.054 / 통합 82.287 (normal 93.351 / whisper 71.222) — 8·10차와 소수점 셋째 자리까지 일치. `r11_feats.bc`와 `vocoder_feats.bc` 최대 오차 0.0.
* **주 DTW 불변**: 새 항은 모두 `final = r4_best + Σ β·z_pair` 가산만. k512 덤프도 같은 `r4_best` 스펙(`variants()['r4_best']` = `cmvn48_huber_hyb_setrank0.5_b8`)·같은 `_b_dump_chunk`로 계산.
* **누수 분리 표기**: 축 1은 gen2 독립실현(질의=gen2 120/200 wpm PCM, 갤러리=base 160 wpm PCM)만 사용; z·β는 DEV 라벨만. 축 2·3은 r10의 합성 믹스(질의=믹스 PCM, 갤러리=원본 rate-1 코드)이며 라벨 50/50 분리·DEV 적합.
* **동일 분모**: 축 1 모든 설정 = TEST 6,512질의 전체(6,512 = 3,256 normal + 3,256 whisper). 축 2·3 = TEST 2,600클립(clean 260 + 잡음 2,340).
* **풀 적재 멱등**: 재실행 `inserted 0, skipped_existing 4770`, origin 행 4,770 전부 noisy+`잡음포함`(위반 0), 총 113,279행.

---

## 9. 다음 단계 제안 (우선순위)

1. **whisper 85%+ 마지막 1pp**: dur25 `seg18` 위에 **프레임 수준 시간 정보**(구간 내 기울기·구간 경계의 에너지 비율·구간 지속시간)를 dev에서 검증; 또는 `bc` 6→7차원(k=7) 추가. 남은 whisper 오류의 초성/모음/종성 분해부터 확인.
2. **k512 비용 절감**: k256 점수 + 신규 후보 257–512만 DTW(현재 2배 비용). 또는 `bc` 거리로 257–512 후보를 1차 프리필터(상위 64만 fine DTW).
3. **바이패스 감지기 강화**: `pad_frac` + `off_ratio` 2단 규칙(조각 잡음 tap 검출 86.7%→↑)을 dev에서 튜닝; clean β128의 오적용 위험 축소.
4. **축 2·3 결합 운영 규칙**: clean → 바이패스 스케치 + `F3A128+bc64`, 잡음 → VAD 게이트 + `F3A16+bc16` — 두 축을 한 파이프라인으로 합친 TEST 수치(현재는 축마다 별도 기준 프론트엔드) 측정.
5. **Kotlin 포트 + Android 실측**: 3구간 `bc`는 밴드에너지 재사용 시 DCT+구간평균뿐(수십 µs) — 10 ms 예산 내 여유. `k512`는 비용 재검토 후 결정.
6. **사람 한국어 정상/속삭임/잡음 패널**에서 3구간 bc·바이패스·적응 β 재검증(합성 전용 한계의 최종 관문).
