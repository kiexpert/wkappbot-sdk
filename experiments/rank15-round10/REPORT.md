# 🎚️ 속삭토큰(Rank15) 10차 — VAD 선행 활성 프레임 게이트 + F0-독립 보코더 피처 Top 3

> **English summary:** Round 10 adds a lightweight VAD active-frame gate and F0-independent band-energy features to Rank15.
> On synthetic speech with synthetic interference, both recover or improve recognition; no human recordings are used.

**To rerun** (folders under `experiments/`): in this repo: `rank15-expansion`, `rank15-round8`, `rank15-round10`, `speech-sep-light`; local, not published: `rank15-pool`, `rank15-round5`, `rank15-round6` (and every `work/` data folder).

작성: 2026-12-28 KST
실험 디렉터리: `experiments/rank15-round10/`
공용 풀: `experiments/rank15-pool/main_pool.sqlite` (WAL, `busy_timeout=15000`)
**원본 무변경** (`rank15-public-syllables-v2.bin` sha256 `ab14ad06…a1ff`, `rank15-observations-exp-v2.bin` `a7a5984a…3f37`; `wkappbot-sdk` `git status` 비어 있음, HEAD `020e9d5`, `git push` 없음). **주 DTW(`r4_best`) 불변** — 새 피처는 전부 DTW 밖 `+β·z_pair` 가산만 했다. 모든 음원은 합성(eSpeak-NG WASM 1.52-dev + 자체 합성 간섭)이며 사람 음성 0건이다.

> **한 줄 요약**
> ① **축 1 — VAD 선행 활성 프레임 게이트는 채택(강한 회복)**: `POWER_FLOOR(-60 dBFS)`만 쓰던 스케치 앞에 **경량 에너지+스펙트럴 VAD(14차원 프레임 피처 로지스틱, 호스트 14 MAC/프레임)**의 활성 프레임 게이트를 두면, 질의 코드 수가 깨끗한 43.1개로 정상화(비트 99.5→45.5, 바람 114.5→38.4, 타건 57.8→48.1)되고, rate1 200라벨×2모드×3간섭×3SNR에서 `r4_best` top-1_equiv가 **normal 14.4→42.0%(+27.6pp), whisper 7.1→38.2%(+31.1pp)**로 회복(전 조건 페어드 McNemar p=1.2e-11~1.6e-79; 10 dB normal 비트 3.0→52.0·바람 0→49.0, whisper 비트 1.5→55.5·바람 0.5→44.0). 단 **깨끗한 말 손실이 남는다**(rate1 normal 100→98.0, −2.0pp, 0/4 p=0.12; rate3 normal 58.3→50.0, 0/5 p=0.062)이며 3× 정상 타건은 −5pp다. **B_fluxgate를 VAD 위에 더 얹는 것은 기각**(VAD 단독 우수, 0 dB 비트에서만 소폭 우세). **활성 앵커 `F3(active_onset01)`는 조건부 채택**: 깨끗한 whisper에서 수용 앵커와 동등(77.0→86.5 @β128, C 앵커 88.0)이고 잡음에서 C 앵커의 역효과를 대부분 제거(비트@10 dB normal 52.0 → C 12.0 → active 41.0)하지만 **β=128은 과대**여서 잡음에서는 β≈4–16에서 중립~+1.5pp다(β128: 52.0→41.0). **θ-PLL 유령 음절은 악화 없음 → 95% 감소**: 간섭 단독 135클립 182→9개(비트 24→0, 바람 136→0, 타건 22→9), 깨끗한 문장 15클립 경계는 15/15클립에서 동일(합 148→148), 믹스 경계는 1,253→1,282(+2.3%).
> ② **축 2 — F0-독립 보코더 피처**: gen2 독립실현 13,024질의에서 **`bc[1..6]`(8밴드 로그에너지 DCT-II k=1..6)이 최강 보조 피처** — 통합 기준선(`k256+trans β4+F3(C) β128` = equiv 82.287/strict 72.420)에 가산하면 **β64: equiv 88.007(+5.720pp, flip 940/195, p=2.25e-117), strict 77.979(+5.559pp), top-5 equiv 99.102, normal 96.929 / whisper 79.085**; 보수 β16도 85.127(+2.840pp, 422/52, p=4.4e-73). `k256` 단독 위 `bc` β64만으로 81.941(+6.887pp, 1,166/269). F3가 고친 질의 집합과 겹침은 **2.6%(24/940)** — 가산적이다. `LPF` 단독은 무의미(+0.15pp, 103/83, p=0.16), `G` +0.84pp, `R0` +1.67pp(@β16), `bc+LPF+R0` 합치는 오히려 bc 단독보다 낮다(87.247@β64). **3-class 모드 게이트(normal/whisper/noise)**: **bc6 acc 99.03%, macro-F1 0.970, macro-AUC 0.9998**(noise AUC 0.9996) vs **LPF+R0(+G, 3차원) acc 95.44%, macro-F1 0.869, macro-AUC 0.979**(whisper-noise AUC 0.95) vs LPF+R0 2차원은 81.9%·0.630(whisper↔noise 혼동 687/153) → **스펙트럴 형태(bc)가 잡음 vs 속삭임을 가르는 축**이다. `bc+LPF+R0` 9차원이 최고(acc 99.75%, macro-F1 0.993, AUC 1.000). 잡음 섞인 말은 VAD 활성 프레임으로 토큰 피처를 제한하면 게이트가 유지된다(C: 10 dB 93.0%·0 dB 84.4% 말 유지, 제한 없으면 26%/24%). 추가 지연(호스트 CPython): `bc` 140 µs/q(자체 FFT 포함, 밴드에너지 재사용 시 거의 0) + 후보 250개 6차원 거리 8.3 µs/q ≈ **+0.15 ms/q**(r4_best fine 11.29 ms의 +1.3%); LPF+R0 전체 토큰 피처는 **2.86 ms/q**(+25%). `main_pool.sqlite`에 R10 **5,744행** 적재(전부 `noisy`+`잡음포함`; 무노이즈 신규 0) → **총 108,509행**.

---

## 0. 최종 확정 코드 기준본 (재사용·실인용)

모든 실험은 아래 **최신 확정 코드를 import/호출 그대로 재사용**했다(재발명 0). `wkappbot-sdk` 로컬 HEAD = `020e9d59948b1d1ee115311e992109c7ea410268` (worktree clean). 참고로 `origin/main`(`90a339a1…`)은 rank-4 커밋(`69cf8d6`) 이전이라 `rank15_round4.py`가 없으므로, 확정 기준본은 **HEAD `020e9d5`의 파일 내용**이다(`git diff HEAD -- <file>` 없음 = worktree와 동일).

| 역할 | 파일 | 실제 사용한 함수/정의 | SHA256 |
|---|---|---|---|
| Rank15 검색 기준 | `wkappbot-sdk/experiments/rank15-expansion/rank15_core.py` | `sketch`, `POWER_FLOOR`, `EDGES`, `BAND_BINS`, `HANN`, `POPCOUNT`, `MAX_CODES`, `pack_codes/unpack_codes` | `b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a` |
| 주 DTW `r4_best` | `wkappbot-sdk/experiments/rank15-expansion/rank15_round4.py` | `variants()['cmvn48_huber_hyb_setrank0.5_b8']`, `feat_from_codes`, `feat_cost`, `_setrank_fast`, `fast_dtw` | `71ac79643324c16212712fb55046593a12a9d6f18fe76491ce07163edcd7009b` |
| 8차 F3 | `experiments/rank15-round8/r8_features.py` | `extract_anchor_features`, `_spectrum_feats`, `CORE3`, `ANCHORS` | `b01e3655839812a1de5b076c88e6e473973f72083e5ea34f902ec77588dd4aa3` |
| gen2 평가 엔진 | `experiments/rank15-round8/r8_gen2.py`, `r8_eval.py` | `build_gen2_state`, `load_gen2_dump`, `evaluate`, `combine_modes`, `paired`, `zscore_pairs`, `mcnemar_p`; r8 산출물 `work/gen2_dump_k256_{0,1}.npz`, `gen2_auxz_k256_{0,1}.npz`, `r8-gen2-masks.npz` 그대로 읽기 | `1b1a99642d7b92378ccd2d77cc20909fd87c20323838ca21591bfca6c871c94b` · `524fec7f1e9d43dfcfc1aab1ee3b7ec3a3a32330eb868a6ef3648369b6eb3fa4` |
| θ-PLL+3차 베지어 | `experiments/rhythm-bezier-pll/theta_pll_bezier.py` | `ThetaPLLBezier` (기본 설정 그대로, 호출부는 r9 `run_stress_bench.py`와 동일한 20 ms 프레임 프런트엔드) | `98dff0deb8efa96e3ff41a3e90b07687f6063eabfe0350958dec0a26940b54a1` |
| 분리 벤치 B | `experiments/speech-sep-light/sep_core.py` | `process_batch(..., 'B_fluxgate')`, `DEFAULT_FLUX` (`hpf 125 Hz, tau 40 ms, β1, p2`); `SepStream`은 이번 라운드 미측정(재사용만) | `8919703c8dccaf61c8e63970792b178a8bbaeaa85bdd824ad8b7872e306ca521` |
| 간섭·믹스·r9 평가셋 | `experiments/speech-sep-light/interference.py`, `eval_rank15.py` | `make_interference`, `mix_snr`, `to_pcm`, `INTERFERENCES`, `SNRS`, `SEED=20261228`; `load_gallery`, `_labels`, `_atempo3`, `metrics_from_scores` | `3c332ac188b26a79a57472c2d5ad6d0b436897124efc38afdaa665f37ff0f65c` · `fa3c40fe9e540b234d450eb485a7865fb6d2dd9e779155a5edcc4169f964f89a` |
| 풀 DB 적재 | `experiments/rank15-pool/pool_ingest.py` | `connect` (WAL·busy_timeout), `sha_key`, `tags_for`, `insert_rows`, `SOURCE_WASM`, `SYNTH_WASM` | `8c73ac807ab3a38e3f7a4c71231f104ee14af34b3edefda6e3c41437fc5f20b5` |

**신규 (r10, `experiments/rank15-round10/`)**

> The SHA256 values below are of the files as first run; a later run-guard edit changed some scripts, so their hashes differ now.

| 파일 | 내용 | SHA256 |
|---|---|---|
| `vad_gate.py` | 경량 VAD: `frame_features`(512/160·8밴드·flatness·lo/mid·zcr·hf 14차원), `vad_prob`, `smooth_mask`, `gate_frames`, `gated_sketch`, `active_onset_frames`, `audio_gate` | `b0f0cb76937d391b66f443e110e79469c058ce7f993428c3121c8ad4dbbe96cb` |
| `train_vad.py` → `work/vad_model.json` | VAD 로지스틱 학습(dev 120라벨, 평가 260라벨 제외) | `dfe5c970567cd81a1c7e819fb4919a60b826e74983153c13b7088a41da630570` |
| `vocoder_feats.py` | `token_features` → `bc[1..6]`, `lpf_median/mean`, `G_median`, `R0_mean/max/p90`, zcr/hf (`frame_mask` 옵션= VAD 활성 프레임) | `94b798316a5fb6c5a3de47d50c0b0cdd8d7905e8c4e42451e1be220aca5d7c33` |
| `axis1_eval.py` → `results-axis1.json` | 260라벨×2모드×{clean,9믹스}×4 프런트엔드(baseline/vad/B_fluxgate/B_vad), 19,760레코드 | `e401643a0a901487747e6fba300ae9b40b9c110cf20c5e5d2484f7dacf253bd2` |
| `axis1_analyze.py` → `results-axis1-agg.json` | 3-SNR 평균·페어드 합산 McNemar | `98e657d5f0dacffe03a3c1581379bc79a08462f019f82edf1b71b90db38060f8` |
| `axis1_theta.py` → `results-axis1-theta.json` | θ-PLL 유령(간섭 단독 135·믹스 135·깨끗 15) | `68aa41729fb6060a5b1719be6a34059c669ea4558420b9fdc87bb23a5d6c46bd` |
| `axis2_gen2_eval.py` → `results-axis2-gen2.json` | gen2 13,024질의 보조비용 스윕·중복 분석 | `7ec11867b0caf084be1dad8afaf7e7bb976c9530ef8df78b83358ba2fd110c9a` |
| `axis2_gate.py` → `results-axis2-gate.json` | 3-class 모드 게이트(835 잡음 토큰, 70/30 분할) | `a15c2696753b6d05aff54e1890a6f538334ff06266dfb0dd90077a85dc3d53c9` |
| `axis2_latency.py` → `results-axis2-latency.json` | µs/q 지연 | `e8692e6f553f8aaaf83562bd646b4d779afb4389796aef14065b36d11f93c8a6` |
| `pool_ingest_r10.py` → `pool-ingest-r10.json` | 풀 적재(멱등, 결정론적 순서) | `4e9f0e94f07fe2ca8933e76deea068062ce20f971036fade0cf04209ec2b6dfc` |

---

## 1. 축 1 — VAD 선행 활성 프레임 게이트 + 활성 앵커 `F3(active_onset01)`

### 1.1 게이트 정의 (재현 가능한 전부 수치)

* **프레임 격자 = 스케치와 동일한 512/160 Hann**, 밴드 경계 `EDGES=(70..11197)` 8밴드 그대로(추가 FFT 0회: 스케치가 쓰는 밴드 에너지를 그대로 씀).
* **프레임 피처 14차원**: `rel_db=clip(10log10 P_t − floor,−20,40)/10` (floor = 클립 활성 프레임 dB의 15퍼센타일), `log(band_frac_b+1e-4)` ×8, `log10 flatness`(70–8000 Hz), `log10(70–300 Hz 비율)`, `log10(300–1400 Hz 비율)`, `10·zcr`, `10·hf_ratio`.
* **로지스틱 VAD** `p_t = σ((x−μ)/σ·w + b)`: **학습 dev = 평가에 쓰지 않는 OBS2 라벨 120개**(2,637−260=2,377개 풀에서 seed 7로 추출; 두 모드 × 9믹스, 0/5/10 dB, 같은 시드 규칙) = 251,631 프레임; 프레임 정답 = *깨끗한 클립*의 프레임 파워 ≥ `POWER_FLOOR`; 클래스 밸런스 가중. dev 프레임 recall 0.8975 / 잡음 거부 0.9541.
* **게이트 규칙**: `p_t>0.5`(minrun 2프레임=20 ms, hangover 3프레임=30 ms) **그리고** `POWER_FLOOR`(침묵 가드 — VAD가 −60 dBFS 아래 프레임을 새로 넣지 않게; 이 가드가 없으면 깨끗한 클립에서 저에너지 꼬리 프레임이 추가돼 clean top-1이 86.5%까지 떨어졌다: 98.0%로 회복).
* **`gated_sketch`**: `rank15_core.sketch`와 **똑같은 산술·디시메이션**(step=ceil(F/128), top-5 밴드 순위)로 게이트 통과 프레임만 코드화.
* **활성 앵커 `active_onset01`**: 패딩을 벗긴 음성 격자에서 같은 VAD를 돌려 **첫 활성 프레임 t_a와 t_a+1 두 프레임의 8밴드 에너지**로 r8 `_spectrum_feats` → CORE3 (`hb47`, `centroid_khz`, `tilt_db_oct`) → gallery z-정규화 L1 → r9와 같은 **(모드, rate) 전체 쌍 z-스코어** → `+128·z_pair`.
* 평가셋·갤러리·`r4_best`·shortlist(hamm32 top-96)·시드 규칙은 r9 `eval_rank15.py`와 **완전 동일**. 기준선 재현: r9 `results-rank15.json`의 모든 baseline 셀이 소수점까지 일치(ex. rate1 normal 비트@0 2.5/5.5/23.5, 바람@10 0/0/4.0, whisper clean 76.0, rate3 normal clean 58.3 …).

### 1.2 질의 코드 수 정상화 (rate1, 3 SNR 평균; 깨끗한 정답 코드 수 43.11/43.33)

| 모드 | 간섭 | 기준선(POWER_FLOOR만) | **VAD 게이트** | B_fluxgate | B+VAD |
|---|---|---:|---:|---:|---:|
| normal | percussive_135bpm | 99.5 | **45.5** | 67.6 | 48.3 |
| normal | tap_irregular | 57.8 | **48.1** | 58.1 | 49.8 |
| normal | wind_gust | 114.5 | **38.4** | 114.0 | 46.0 |
| whisper | percussive_135bpm | 98.8 | **46.4** | 65.5 | 49.2 |
| whisper | tap_irregular | 58.3 | **49.5** | 58.4 | 52.2 |
| whisper | wind_gust | 114.6 | **44.5** | 112.7 | 49.8 |

rate3(3×, 60라벨): clean 21.5/21.7 → 비트 29.1→20.2, 바람 34.4→18.2, 타건 22.5→20.5(거의 동일).

### 1.3 `r4_best` / F3 생존율 — rate1 200라벨·모드별, 3 SNR 평균 (top-1_equiv / top-5_equiv / recall %)

| 모드 | 간섭 | 기준선 | **VAD** | +F3 active β16 | +F3 active β128 | +F3 C β128 | B_fluxgate | B+VAD |
|---|---|---|---|---|---|---|---|---|
| normal | percussive_135bpm | 2.3 / 5.5 / 23.8 | **44.0 / 69.3 / 83.8** | 44.0 | 34.8 | 9.2 | 9.0 / 25.2 / 57.7 | 40.2 / 67.0 / 86.0 |
| normal | tap_irregular | 41.0 / 58.5 / 71.2 | **55.7 / 73.2 / 80.7** | 53.3 | 32.2 | 23.5 | 28.0 / 47.2 / 64.3 | 38.7 / 56.5 / 72.2 |
| normal | wind_gust | 0.0 / 0.0 / 6.0 | **26.3 / 47.3 / 66.0** | 23.8 | 15.3 | 7.3 | 0.0 / 0.0 / 7.2 | 12.8 / 31.5 / 56.5 |
| whisper | percussive_135bpm | 0.8 / 1.5 / 12.5 | **46.5 / 72.8 / 80.5** | 45.3 | 32.2 | 23.0 | 10.2 / 28.5 / 41.3 | 36.8 / 64.7 / 77.3 |
| whisper | tap_irregular | 20.2 / 34.3 / 46.8 | **37.7 / 60.8 / 70.3** | 36.8 | 22.5 | 15.8 | 18.8 / 35.3 / 48.0 | 28.2 / 49.8 / 61.0 |
| whisper | wind_gust | 0.2 / 1.5 / 10.0 | **30.3 / 56.5 / 69.2** | 28.8 | 15.7 | 9.5 | 0.3 / 1.7 / 11.0 | 20.7 / 39.3 / 52.8 |

**SNR별 상세 (rate1, r4_best top-1 / top-5 / recall, 기준선 → VAD, 그리고 VAD 위 F3 β16 / C β128)**

| 조건 | 기준선 | **VAD** | VAD +F3 active β16 | VAD +F3 C β128 |
|---|---|---:|---:|---:|
| normal 비트 @0 dB | 2.5 / 5.5 / 23.5 | **36.5 / 61.5 / 81.0** | 35.5 | 6.5 |
| normal 비트 @5 dB | 1.5 / 5.0 / 25.0 | **43.5 / 68.5 / 84.5** | 43.0 | 9.0 |
| normal 비트 @10 dB | 3.0 / 6.0 / 23.0 | **52.0 / 78.0 / 86.0** | 53.5 | 12.0 |
| normal 타건 @0 dB | 39.0 / 60.0 / 73.0 | **52.0 / 72.0 / 79.0** | 47.0 | 21.5 |
| normal 타건 @5 dB | 37.0 / 56.0 / 67.0 | **55.5 / 73.5 / 81.5** | 54.5 | 22.5 |
| normal 타건 @10 dB | 47.0 / 59.5 / 73.5 | **59.5 / 74.0 / 81.5** | 58.5 | 26.5 |
| normal 바람 @0 dB | 0.0 / 0.0 / 7.5 | **8.0 / 20.0 / 44.5** | 7.0 | 1.5 |
| normal 바람 @5 dB | 0.0 / 0.0 / 6.5 | **22.0 / 45.5 / 66.5** | 18.0 | 4.5 |
| normal 바람 @10 dB | 0.0 / 0.0 / 4.0 | **49.0 / 76.5 / 87.0** | 46.5 | 16.0 |
| whisper 비트 @0 dB | 0.0 / 1.5 / 10.5 | **36.0 / 60.5 / 72.0** | 35.5 | 15.0 |
| whisper 비트 @5 dB | 1.0 / 1.0 / 12.5 | **48.0 / 75.5 / 82.0** | 46.0 | 25.5 |
| whisper 비트 @10 dB | 1.5 / 2.0 / 14.5 | **55.5 / 82.5 / 87.5** | 54.5 | 28.5 |
| whisper 타건 @0 dB | 20.5 / 34.5 / 47.0 | **35.0 / 60.5 / 72.5** | 35.0 | 14.0 |
| whisper 타건 @5 dB | 18.5 / 35.0 / 49.0 | **36.5 / 59.0 / 67.0** | 34.5 | 14.5 |
| whisper 타건 @10 dB | 21.5 / 33.5 / 44.5 | **41.5 / 63.0 / 71.5** | 41.0 | 19.0 |
| whisper 바람 @0 dB | 0.0 / 1.0 / 10.0 | **17.0 / 37.5 / 55.0** | 13.5 | 5.0 |
| whisper 바람 @5 dB | 0.0 / 1.5 / 8.5 | **30.0 / 51.5 / 66.0** | 29.5 | 12.0 |
| whisper 바람 @10 dB | 0.5 / 2.0 / 11.5 | **44.0 / 80.5 / 86.5** | 43.5 | 11.5 |

**페어드 McNemar (VAD vs 기준선, 같은 질의, 3 SNR 합산, equiv top-1)**

| rate·모드·간섭 | gain / loss | net | p (two-sided) | VAD+F3 active β128 대비 gain/loss · p |
|---|---|---:|---:|---|
| rate1 normal 비트 | 252 / 2 | +250 | 2.2e-72 | 197/1 · 9.9e-58 |
| rate1 normal 타건 | 130 / 42 | +88 | 1.2e-11 | 71/28 · 1.8e-05 |
| rate1 normal 바람 | 158 / 0 | +158 | 5.5e-48 | 92/0 · 4.0e-28 |
| rate1 whisper 비트 | 276 / 2 | +274 | 1.6e-79 | 190/2 · 5.9e-54 |
| rate1 whisper 타건 | 133 / 28 | +105 | 1.4e-17 | 76/17 · 4.5e-10 |
| rate1 whisper 바람 | 181 / 0 | +181 | 6.5e-55 | 91/0 · 8.1e-28 |
| rate3 normal 비트 | 34 / 3 | +31 | 1.2e-07 | 16/0 · 3.0e-05 |
| rate3 normal 타건 | 11 / 20 | −9 | 0.15 | 8/12 · 0.50 |
| rate3 normal 바람 | 14 / 1 | +13 | 0.00098 | 7/0 · 0.016 |
| rate3 whisper 비트 | 32 / 1 | +31 | 7.9e-09 | 25/0 · 6.0e-08 |
| rate3 whisper 타건 | 10 / 5 | +5 | 0.30 | 10/5 · 0.30 |
| rate3 whisper 바람 | 15 / 0 | +15 | 6.1e-05 | 7/1 · 0.07 |

**rate3 (atempo 3×, 60라벨·모드별, 3 SNR 평균 top-1_equiv)** — normal: 비트 4.4→**21.7**, 타건 36.1→31.1(−5.0), 바람 0.6→**7.8**; whisper: 비트 4.5→**21.7**, 타건 25.0→27.8, 바람 1.1→**9.4**. B+VAD는 whisper 비트 22.2·normal 비트 21.1로 VAD와 동급, 바람은 VAD가 더 낫다(7.8 vs 6.7).

**깨끗한 말 보존 (손실 고지)**: rate1 normal 100.0→**98.0**(flip 0/4, p=0.12, recall 100→99.5), whisper 76.0→**77.0**(3/1, p=0.62); `+F3 C β128` normal 100→99.5 · whisper 88.0→87.5; `+F3 active β128` normal 97.5 · whisper 86.5(기준선+active 99.5/87.0). rate3 clean: normal 58.3→**50.0**(0/5, p=0.062), whisper 43.3→41.7(0/1, p=1.0). → **깨끗한 입력에서의 VAD 비용은 rate3 normal에 몰려 있다**.

### 1.4 활성 앵커 `F3(active_onset01)` — 수용 앵커 C와의 정면 비교

| 상황 | r4_best | +F3 C β128 | **+F3 active β128** | **+F3 active β16** |
|---|---:|---:|---:|---:|
| 깨끗한 whisper (rate1, VAD 스케치) | 77.0 | 87.5 | **86.5** | 79.5 |
| 깨끗한 whisper (기준선 스케치) | 76.0 | 88.0 | **87.0** | 79.0 |
| 비트@10 normal (VAD 스케치) | 52.0 | 12.0 | **41.0** | **53.5** |
| 바람@10 normal (VAD) | 49.0 | 16.0 | 30.0 | 46.5 |
| 비트@0 whisper (VAD) | 36.0 | 15.0 | 25.0 | 35.5 |
| rate1 3-SNR 평균 normal (VAD) | 42.0 | 13.3 | 27.4 | 40.4 |
| rate1 3-SNR 평균 whisper (VAD) | 38.2 | 16.1 | 23.4 | 37.0 |
| rate1 3-SNR 평균 normal (기준선 스케치) | 14.4 | 5.9 | 9.1 | 14.0 |

* **활성 앵커는 C 앵커의 잡음 악화를 크게 줄인다**(비트@10 normal 12.0→41.0; 평균 13.3→27.4). **그러나 β_z=128(r8 값)은 잡음에서 과대**다 — β16이면 r4_best와 동등하거나 소폭 상회(+1.5pp@비트@10)하고, β4도 거의 중립(42.0→41.8). 깨끗한 whisper 이득은 β128에서 나온다(77.0→86.5). → **β는 모드/SNR(또는 2절의 모드 게이트)에 따라 스위치해야 한다**(깨끗한/고SNR 속삭임 β64–128, 잡음 β4–16 또는 F3 생략).
* 기준선 스케치 위에서도 같은 경향(active β128 27.4 vs C 13.3 at rate1 normal mean): 앵커만 고쳐도 §1.3의 VAD 회복(42.0)에는 못 미친다 — **프레임 선택(VAD)이 1차 레버, 앵커는 2차**다.

### 1.5 θ-PLL 유령 음절 — 악화 없음(95% 감소), 깨끗한 문장 경계 100% 보존

오디오 도메인 게이트 = `vad_gate.audio_gate`(비활성 10 ms hop 블록을 0으로). `ThetaPLLBezier` 기본 설정 그대로(r9와 동일 20 ms 프레임 프런트엔드).

| 대상 | 기준선 | **VAD 게이트** | 비고 |
|---|---:|---:|---|
| 간섭 단독 135클립 유령 합계 | **182** (74클립) | **9** (9클립) | **−95.1%** |
| · percussive_135bpm (45) | 24 (18클립) | **0** (0) | |
| · tap_irregular (45) | 22 (15) | **9** (9) | |
| · wind_gust (45) | 136 (41) | **0** (0) | |
| SNR 0 / 5 / 10 dB (각 45) | 64 / 54 / 64 | 2 / 4 / 3 | |
| 게이트 개방률(간섭 단독 평균) | — | 0.158 | θ-PLL 자체 gate_frac 0.368→0.130 |
| 깨끗한 문장 15클립 경계 | **148** | **148** | 15/15클립 동일(스피치 손실 0) |
| 믹스 135클립 경계 | 1,253 | 1,282 | +2.3% (20클립↑ 17클립↓ 98클립 동일, 최대 +7) |

→ 9차에서 B/C가 유령을 2.5×로 늘렸던 것과 정반대로, **VAD 게이트는 유령을 줄이고 말을 해치지 않는다**.

---

## 2. 축 2 — F0-독립 보코더 보조 피처 Top 3 (`bc[1..6]`, `LPF`, `R0`)

### 2.1 정의 (8차 r8 패딩 제거 격자·`POWER_FLOOR` 활성 프레임 그대로; 구현 `vocoder_feats.token_features`)

| 피처 | 차원 | 계산 | 토큰 요약 |
|---|---|---|---|
| **`bc[1..6]`** | 6 | 활성 프레임마다 `r_b=E_b/ΣE_b`, `l_b=ln(r_b+1e-6)`, 프레임 평균 제거(c0=이득 제거) → DCT-II `c_k=Σ_b l_b cos(πk(b+0.5)/8)`, k=1..6 | 활성 프레임 평균 |
| **`LPF` (+`G`)** | 1+1 | 512 Hann 자기상관 r[0..10] (대각 로딩 r0·(1+1e-4)) → Levinson–Durbin p=10 → `a[1..10]`, σ²; `G=r0/σ²`; 잔차 스펙트럼 `|A(ω)|²·|X(ω)|²` 70–7000 Hz 기하평균/산술평균 | `lpf_median`(평균도), `G_median` |
| **`R0`** | 1 | 64 ms(1024) Hann 자기상관, Boersma 창 보정 `r'(τ)=(R(τ)/R(0))/(R_w(τ)/R_w(0))`, τ=32..200샘플(80–500 Hz) 최대값 clip[0,1] | `R0_mean`(max, p90도) |

### 2.2 gen2 독립실현 13,024질의 — DTW 밖 가산 (r8 dump `k256`, 동일 분모, 페어드 McNemar)

기준선 재현: `k256` **strict 65.533 / equiv 75.054 / top5eq 97.221** ✓, 통합 기준선(`k256 + trans β4 + F3 C_onset01 β128`) **strict 72.420 / equiv 82.287 / top5eq 98.411 (normal 93.351 / whisper 71.222)** ✓ (8차 리포트와 정확히 동일).

**`bc[1..6]` marginal (통합 기준선 위에 가산)**

| β_z | strict | equiv | top5 eq | normal / whisper | flip (gain/loss) | p |
|---:|---:|---:|---:|---|---:|---:|
| 2 | 73.119 | 82.701 (+0.414) | 98.472 | 93.658 / 71.744 | 59 / 5 | 9.0e-13 |
| 4 | 73.564 | 83.223 (+0.936) | 98.503 | 94.195 / 72.251 | 135 / 13 | 9.5e-27 |
| 8 | 74.140 | 83.876 (+1.589) | 98.580 | 94.656 / 73.096 | 232 / 25 | 3.3e-43 |
| 16 | 75.292 | 85.127 (+2.840) | 98.764 | 95.654 / 74.601 | 422 / 52 | 4.4e-73 |
| 32 | 76.528 | 86.494 (+4.207) | 98.963 | 96.376 / 76.612 | 649 / 101 | 8.8e-99 |
| **64** | **77.979** | **88.007 (+5.720)** | **99.102** | **96.929 / 79.085** | **940 / 195** | **2.3e-117** |
| 128 | 77.887 | 87.822 (+5.535) | 99.125 | 96.330 / 79.315 | 1146 / 425 | 1.7e-76 |

* `k256` 단독 위 `bc`만: β16 78.355(+3.301, 494/64, 2.7e-83), β64 **81.941(+6.887, 1166/269, 3.8e-133)**, β128 81.242 — F3 단독(+6.95)과 같은 급의 독립 신호.
* **가산성(중복 2.6%)**: 통합 기준선 위 bc β64가 새로 고친 940질의 중 F3(C) 단독이 고친 질의와 겹치는 것은 **24개(2.6%)**; β16 422개 중 18개(4.3%). F3 단독 이득집합 1,060개. → **초성(F3)과 토큰 전체 스펙트럴 형태(bc)는 서로 다른 질의를 고친다**.

**Top 3 및 조합 (통합 기준선 위, marginal)**

| 피처 | 차원 | 최고 β | equiv | Δpp | strict | flip | p |
|---|---|---:|---:|---:|---:|---:|---:|
| **`bc[1..6]`** | 6 | 64 | **88.007** | **+5.720** | 77.979 | 940/195 | 2.3e-117 |
| `R0` | 1 | 16 | 83.953 | +1.666 | 74.209 | 355/138 | 4.4e-23 |
| `G` (예측이득) | 1 | 16 | 83.131 | +0.844 | 73.318 | 232/122 | 5.2e-9 |
| `LPF+G` | 2 | 16 | 82.970 | +0.683 | 73.249 | 332/243 | 2.4e-4 |
| `LPF` 단독 | 1 | 4 | 82.440 | +0.153 | 72.896 | 103/83 | 0.16 (ns) |
| `bc+LPF+G+R0` | 9 | 64 | 87.247 | +4.960 | 77.296 | 964/318 | 7.2e-76 |

→ `LPF` 단독은 유의하지 않고, `R0`는 단독으로 +1.67pp(주기성 축), **`bc`가 압도적**이며 합치면 오히려 중복으로 bc보다 −0.76pp다. 주력은 **bc**, R0는 모드 게이트/보조로 쓴다.

### 2.3 3-class 모드 게이트 (normal / whisper / noise) — `LPF+R0` vs `bc`

* **데이터**: speech = 3,256라벨(라벨 단위 70/30 분할: train 2,279 · test 977라벨; base 160 wpm + gen2 120/200 wpm; whisper는 비결정 실현), noise = 835 잡음 토큰(9차 간섭형 3종×3SNR×60길이 540 + 3종×40 + white 20 + pink 20 + r9 stress noise 135; 70/30 분할 train 584 · test 251: 비트77·타건58·바람67·stress38·white6·pink5).
* **분류기**: 소프트맥스 로지스틱(numpy, 클래스 밸런스 가중, 표준화), LLM 0. test = base 1,954(977라벨×2모드) + gen2 3,908(977×2모드×2속도) + 잡음 251 = **6,113 토큰**.

| 게이트 | 차원 | accuracy | macro-F1 | macro-AUC | AUC normal / whisper / noise | 혼동행렬 (행=정답 normal/whisper/noise) |
|---|---:|---:|---:|---:|---|---|
| **A** `LPF + G + R0` | 3 | **95.44%** | **0.8694** | **0.979** | 0.992 / 0.995 / 0.950 | `[[2722, 27, 182], [35, 2894, 2], [13, 20, 218]]` |
| A2 `LPF + R0` | 2 | 81.92% | 0.6304 | 0.880 | 0.994 / 0.954 / 0.693 | `[[2707, 223, 1], [9, 2235, 687], [32, 153, 66]]` |
| **B** `bc[1..6]` | 6 | **99.03%** | **0.9701** | **0.9998** | 1.000 / 1.000 / 0.9996 | `[[2899, 13, 19], [5, 2908, 18], [0, 4, 247]]` |
| **C** `bc[1..6] + LPF + G + R0` | 9 | **99.75%** | **0.9929** | **1.000** | 1.000 / 1.000 / 1.000 | `[[2925, 6, 0], [0, 2922, 9], [0, 0, 251]]` |

* **`LPF+R0`은 속삭임 vs 잡음(특히 white/pink)을 가르지 못한다** (2차원: whisper→noise 687, noise→whisper 153; 3차원에서도 noise AUC 0.950로 white/pink를 whisper로 흡수, 잡음 251개 중 33개(13.1%)를 말로 오수용). **`bc`가 잡음 AUC 0.9996** — 스펙트럴 형태(포먼스)가 남는 속삭임과 평탄한 잡음을 가른다. 잡음 오수용: bc6 251개 중 4개(1.6%, 모두 속삭임으로), C는 0개; 말 오판(잡음→): bc6 37/5,862(0.63%), C는 9개(모두 whisper→noise).
* 잡음 종류별(게이트 B): percussive 100%·tap 93.1%(4/58 속삭임 오판)·wind 100%·stress 100%·white 100%·pink 100%를 noise로; 게이트 C는 전 종류 100%(작은 표본 주의: test 251).
* **잡음 섞인 말(보충, test 라벨 150×2모드×3간섭×{10,0 dB}=900질의)**: 토큰 피처를 일반 활성 프레임으로 뽑으면 A 42.0/39.8%·B 30.8/24.9%·C 26.1/24.3%만 말로 유지 → 무너진다. **축 1 VAD 활성 프레임(`frame_mask`)으로 제한하면** A 80.1/70.0%, B 88.2/82.0%, **C 93.0/84.4% 말 유지(모드 정확 91.8/83.0%)** → **모드 게이트도 VAD 선행이 필요**.

### 2.4 추가 지연 (호스트 CPython 3.12 / numpy 2.5, 4코어 컨테이너, base 400클립; **Android 실측 아님**)

| 작업 | 평균 µs/q |
|---|---:|
| `bc[1..6]` (자체 FFT·밴드에너지 계산 포함) | **139.6** (스케치 밴드에너지 재사용 시 DCT+로그만 = 수 µs) |
| `R0` 블록 (1024-cor FFT 자기상관) | 797.1 |
| `LPF+G` 포함 `token_features` 전체 | **2,856.1** (LPF LPC 루프 ~1.9 ms 지배) |
| 후보 250개 z-L1 거리: bc 6차원 / 3차원 / R0 1차원 | **8.3** / 8.7 / 4.4 |
| (참고) F3 피처 165.0 + 거리 15.2 (8차) · `r4_best` fine 11.29 ms/q (7차) | |

→ `bc` + 거리 ≈ **+0.15 ms/q (r4_best fine의 +1.3%)**; LPF+R0까지 쓰면 +2.86 ms (+25%) — LPF는 16프레임 샘플링 등 경량화가 필요하다. 3-class 게이트는 질의당 1회(후보 거리 없음)다.

---

## 3. 판정 (채택 / 기각)

| 항목 | 판정 | 근거 (핵심 수치) | 조건·주의 |
|---|---|---|---|
| **VAD 선행 활성 프레임 게이트** (14차원 로지스틱, minrun2/hang3, `POWER_FLOOR` AND) | **채택** | 코드 수 43 정상화(비트 99.5→45.5, 바람 114.5→38.4); rate1 top-1_equiv normal 14.4→42.0(+27.6pp)·whisper 7.1→38.2(+31.1pp), p=1e-11~1e-79; 10 dB 비트 3.0→52.0/1.5→55.5, 바람 0→49.0/0.5→44.0; θ-PLL 유령 182→9, 깨끗 문장 경계 148→148 | 깨끗한 말 −2.0pp(rate1 normal)·−8.3pp(rate3 normal), rate3 타건 −5pp → **무잡음/저에너지 판정 시 바이패스 또는 문턱 재튜닝 필요**; Android 미측정 |
| **활성 앵커 `F3(active_onset01)`** | **조건부 채택** | 깨끗한 whisper 77.0→86.5@β128(C 88.0과 동등); 잡음에서 C 앵커 악화 대부분 제거(비트@10 52.0: C 12.0 → active 41.0@β128, **53.5@β16**); 3-SNR 평균 normal 42.0→40.4@β16(중립) | **β는 SNR/모드 의존**: 깨끗한 속삭임 β64–128, 잡음 β4–16(또는 F3 생략). β128 고정은 잡음에서 손해 |
| **B_fluxgate를 VAD 위에 가산** | **기각** | VAD 단독이 평균 우수(normal 42.0 vs 30.6; whisper 38.2 vs 28.6). 0 dB 비트에서만 B+VAD 우세(42.0 vs 36.5 / 42.0 vs 36.0), 10 dB는 열세(40.0 vs 52.0 / 36.5 vs 55.5) | r9의 "선택적 B ON"도 VAD 선행 후에는 이득이 사라짐 |
| **`bc[1..6]` (8밴드 로그에너지 DCT k=1..6)** | **채택 (Top 1)** | gen2 marginal β64 **+5.720pp**(equiv 82.287→88.007, strict 72.420→77.979, 940/195, p=2.3e-117), β16 +2.840; `k256` 단독 위 β64 +6.887pp; F3와 겹침 2.6% | β 스윕 낙관(같은 평가셋) → held-out 캘리브레이션 필요; 보수 β16 |
| **`LPF` 단독** | **기각** | marginal 최고 +0.153pp(β4, 103/83, p=0.16 ns) | 3-class 게이트에서는 유용(§2.3 C) |
| **`G`/`R0` 보조** | **조건부 채택(게이트용)** | marginal G +0.844pp@16, R0 +1.666pp@16; 게이트에서 `LPF+G+R0` 3차원이 95.4%/0.869 | 단독 aux로는 bc에 열위 |
| **`bc+LPF+G+R0` 보조비용** | **기각(중복)** | β64 87.247 (+4.960) < bc 단독 88.007 | 게이트는 9차원 C가 최고 |
| **3-class 모드 게이트** | **채택: bc6(+LPF+R0)** | bc6 acc 99.03%/F1 0.970/AUC 0.9998 vs LPF+R0 95.44%/0.869/0.979(2차원 81.9%/0.630); C 99.75%/0.993/1.000 | 잡음 섞인 말은 **VAD 활성 프레임 제한** 필요(C 93.0%/84.4%, 없으면 26%) |

---

## 4. 한계 (정직 고지)

1. **합성 전용**: eSpeak-NG WASM `ko`/`ko+whisper` 음절·문장 + 자체 합성 간섭 3종(비트/타건/바람). 사람 음성·실마이크·실환경 0건. "whisper"는 `ko+whisper` 기계 합성음이다.
2. **VAD는 평가 라벨과 분리된 dev 120라벨로만 학습**(같은 엔진·같은 문장 유형). 다른 엔진·화자·잡음(비정형 음악, 말소리 간섭)으로의 일반화 미검증. 게이트 문턱(0.5, minrun 2, hang 3)은 dev에서 고정했고 평가셋에서 튜닝하지 않았다.
3. **깨끗한 말 비용**: rate1 normal −2.0pp, rate3 normal −8.3pp(60표본 ±6pp). 3× 정상 타건은 −5pp(p=0.15). "무잡음이면 바이패스" 같은 운영 규칙이 필요하며, 이는 모드 게이트로 판단할 수 있다.
4. **F3 active 앵커의 β**: β 스윕을 같은 평가셋에서 봤으므로 낙관적; 잡음에서 β16 중립은 "이득 없음"이지 호전은 아니다. 깨끗한/잡음 β 스위칭은 모드·SNR 추정에 의존한다.
5. **표본 크기**: rate1 셀당 200질의(±~3pp), rate3 60질의(±~6pp), 3-class 게이트 test 라벨 977·잡음 토큰 251. 잡음 종류별 세부(white 6·pink 5)는 표본이 작다.
6. **지연은 호스트 CPython 수치** — Android Kotlin/ART 실기기 측정 아님. LPF LPC 루프는 Python이라 과대평가(벡터화/샘플링 여지).
7. **z-스코어·β 통계**는 같은 평가셋에서 계산(라운드 8~9와 동일 관례) → 실전 β는 held-out 고정 필요.
8. **게이트 잡음 데이터**에는 white/pink를 우리가 추가했고, stress 잡음(135)은 r9 문장 클립의 잡음 스케일이다.

---

## 5. `main_pool.sqlite` 적재 현황 (2026-12-28)

스크립트 `pool_ingest_r10.py` (멱등: `INSERT OR IGNORE`, 결정론적 행 순서, 재실행 시 inserted 0 확인). **origin `R10_VAD_VOCODER`, round `r10-vad-vocoder` — 신규 5,744행, 전부 `noise='noisy'` + 태그 `"잡음포함"`**(무노이즈 신규 0; 태그 위반 0).

| 묶음 | 행 수 | 태그 |
|---|---:|---|
| 문장 stress: 간섭 단독 135 · VAD 게이트 간섭 135 · VAD 게이트 믹스 135 | 364 | `noise-only`/`vad-gated`/`derived`, `noise:<kind>`, `snr:<x>dB` (빈 스케치 41행 스킵: 완전 0이 된 게이트 잡음) |
| 음절 믹스 VAD 오디오 게이트 출력 (260라벨×2모드×9) | 4,680 | `syllable-mix`, `vad-gated`, `derived`, `vad:energy_spectral_logistic` |
| 게이트 잡음 토큰 (간섭 3종×40 + white/pink 40 + 길이별 540) | 700 | `gate-noise`, `noise-only`, `derived`, `noise:<kind>` |
| **합계** | **5,744** | |

**풀 누적: 102,765 → 108,509행** (ko 104,929 + en-us 3,580; clean 83,253 + noisy 25,256). `SCHEMA.md`에 `origin=R10_VAD_VOCODER` 항목 추가. 프루닝·대표선발 0건.
(기록: 첫 적재 후 멀티프로세스 완료 순서가 비결정적이어서 재실행이 내용 동일(`frames_sha` 동일) 중복 2,178행을 만든 일이 있어, 그 중복만 제거하고 `pool.map` 정렬로 고쳐 R10 행을 한 번 깨끗이 재적재했다; 이후 재실행 inserted 0.)

---

## 6. 산출물 · 재현 · 검증

### 파일 (`experiments/rank15-round10/`)
| 파일 | 내용 |
|---|---|
| `vad_gate.py`, `train_vad.py`, `work/vad_model.json` | VAD 피처·게이트·학습(dev 120라벨) |
| `axis1_eval.py` → `results-axis1.json` (`work/r10_axis1_raw_{a,b,c}.jsonl`, 19,760레코드), `axis1_analyze.py` → `results-axis1-agg.json` | 축 1 생존율·β 스윕·페어드 McNemar |
| `axis1_theta.py` → `results-axis1-theta.json` | θ-PLL 유령 |
| `vocoder_feats.py` → `work/voc_feat_base.npz` (2,3256,14), `work/voc_feat_gen2.npz` (2,3256,2,14) | 축 2 피처 |
| `axis2_gen2_eval.py` → `results-axis2-gen2.json`, `work/r10-axis2-masks.npz` | gen2 가산·중복 분석 |
| `axis2_gate.py` → `results-axis2-gate.json`, `work/gate_noise_feats.npz` | 3-class 게이트 |
| `axis2_latency.py` → `results-axis2-latency.json` | µs/q |
| `pool_ingest_r10.py` → `pool-ingest-r10.json` | 풀 적재 |
| `work/probe_vad*.py`, `work/probe_gate_vad.py` | 탐색용 프로브(기록) |

### 재현 명령
```sh
cd experiments/rank15-round10
python3 train_vad.py                          # work/vad_model.json (7 s)
python3 axis1_eval.py a && python3 axis1_eval.py b && python3 axis1_eval.py c && python3 axis1_eval.py summarize
python3 axis1_analyze.py                      # results-axis1-agg.json
python3 axis1_theta.py                        # results-axis1-theta.json (~1 min)
python3 vocoder_feats.py extract base && python3 vocoder_feats.py extract gen2
python3 axis2_gen2_eval.py                    # results-axis2-gen2.json (12 s)
python3 axis2_gate.py                         # results-axis2-gate.json (~2 min)
python3 axis2_latency.py                      # results-axis2-latency.json
python3 pool_ingest_r10.py --ingest                    # 멱등 (재실행 inserted 0)
```

### 검증
* **원본 불변**: `rank15-public-syllables-v2.bin` `ab14ad0673…c0a1ff`, `rank15-observations-exp-v2.bin` `a7a5984a…63f37`; `wkappbot-sdk` HEAD `020e9d5`, worktree clean, 커밋·푸시·PR 없음.
* **주 DTW 불변**: `r4_best` 점수행렬은 r8 dump·r9 코드 그대로; 새 항은 모두 `final = r4_best + Σ β z_pair` 가산만.
* **r9 기준선 재현**: `results-axis1.json`의 `baseline` 셀 전부가 r9 `results-rank15.json`과 일치(위 §1.3 기준선 열).
* **r8 기준선 재현**: gen2 `k256` 75.054, 통합 82.287/strict 72.420/top5eq 98.411 소수점 3자리 일치.
* **스케치 등가**: `axis1_eval.sketch_from_feat(feat, None)`이 `rank15_core.sketch`와 바이트 단위 동일(테스트 3라벨×2모드×믹스 일치).
* **누수 분리 표기**: 축 2는 gen2 독립실현(120/200 wpm, 질의 피처=gen2 PCM, 갤러리=base 160 wpm PCM)만 사용; atempo 동일녹음 누수 트랙은 쓰지 않음. 축 1은 r9와 동일하게 별도 합성 믹스(질의=믹스 PCM)이며 갤러리는 원본 rate-1 코드 그대로.
* **동일 분모**: 축 1 모든 설정 = 셀 전체 질의(shortlist 미포함 질의 실패 처리), 축 2 = 13,024질의 전체.

---

## 7. 다음 단계 제안 (우선순위)

1. **깨끗한 말 비용 제거**: 모드 게이트(§2.3) 또는 SNR 추정으로 "무잡음이면 기준선 스케치 그대로" 바이패스; 3× normal 손실(−8.3pp) 원인은 VAD minrun/hangover가 빠른 음절 경계를 깎는지 확인.
2. **β 스위칭 규칙**: 깨끗한/고SNR 속삭임은 F3 active β64–128 + `bc` β16–64, 잡음은 β4–16(또는 F3 생략) + `bc`; 모드 게이트 확률로 β를 연속 가중하는 형태.
3. **`bc` Kotlin 경량 포트 + Android 실측**: DCT-II 6차원은 사실상 공짜(밴드에너지 재사용) → 10 ms 예산 내; LPF는 16프레임 샘플링 또는 벡터화 필요.
4. **사람 한국어 정상/속삭임/잡음 패널**에서 VAD·게이트·bc 재검증(합성 전용 한계의 최종 관문).
5. **모드 게이트 잡음 데이터 확장 + 잡음 섞인 말 재학습**: VAD 활성 프레임 피처로 학습하면 잡음 조건 게이트 성능이 더 오를 여지(현재 C 93.0%/84.4%는 VAD 프레임 제한만으로 얻은 것).
