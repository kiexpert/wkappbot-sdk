# wkhush-phys-whisper-synth — 약한발음·무성·기식 물리 속삭 합성기 (+ v2 11,172 한글·인기도·화자지문 + v3 ㅐ/ㅔ·받침·tempo·factorized·multitempo + v4 남여애노·구강구조 + v5 조음 로커스·조음동화·STT 자연 프리셋)

`wkhush` 약한발음 강화·미세조정·평가용 **결정론적 물리 `source-filter` 속삭임 합성기**와
정답 라벨 JSONL 생성기다. Python 표준 라이브러리만 사용(외부 패키지 0), 오디오 바이너리
커밋 0, 기존 프로덕션 코드 무변경.

- **v1 (#1620)**: 3개 훈련 프리셋(`breathy_voiced`, `pure_whisper_no_f0`, `weak_consonant_t0`), 계약 테스트 11종.
- **v2 (#1630)**: **현대 한글 11,172자 전수(19×21×28)**, **인기도 비례 가중 샘플링**, **혼동 쌍 하드네거티브**,
  **화자지문(스피커프린트) 변조/타게팅**, 계약 테스트 11종 추가.
- **v3 (#1652)**: ① **ㅐ/ㅔ 미세 포먼트 분리**(기본 ON, `--ae-e-merged` 하위호환), ② **받침 코다 음향 구분**
  (무종성 / 폐쇄음 release tail / 비음 저역 공명 / 유음 포먼트 전이, `--legacy-coda` 하위호환),
  ③ **`--tempo` = duration multiplier** 문서 명시(0.7 빠름 / 2.5 느림, 동작 무변경),
  ④ **`--weight-mode factorized`** (priority.csv 1,022행 자모 주변 확률로 미순위 10,150음절 가중),
  ⑤ **`--preset whisper-multitempo`** (순수 무성 속삭 × tempo 0.7/1.0/1.5 원샷, 3샘플/카운트).
  계약 테스트 8종 추가 → **합계 30/30 PASS** (`-O` 동일, ASCII 출력).
- **v4 (이 PR, #1652 위 스택)**: **남·여·아이·노인(5 프로파일) + 구강/성도 물리 파라미터**
  (`--tract-len-cm` 8.5–21.0 cm, `--lip-rounding`, `--nasality`, `--jitter`, `--shimmer`,
  **`--wall-loss`** 연조직 구강벽 손실, `--formant-nonlinear`), `--preset all-demographics` /
  `--age-group` / `--whisper`(f0=null 무성 속삭임 조합). 전부 옵트인이고 중립 기본값에서는
  v1–v3 합성과 바이트 단위로 동일. v4 계약 테스트 9종 추가 → **합계 39/39 PASS**,
  wkhush 5군집 교차 불변성 실측 `results/wkhush_v4_demographics_matrix.json` 포함.

> ⚠️ **한계**: 실제 인간 음색이 아니다. 하모닉/대역 노이즈 음원 + 3개 모음 포먼트
> 공명기로 만든 물리 대리 데이터이며, 경계·비율·강화 학습용 정답 라벨이다. 음성 인식기
> 또는 자연 발화 측정 t₀가 아니다. 실제 인간 음색·조음 결합(coarticulation)·실음원 WER은
> 별도 검증이 필요하다(§한계).

## 파일

| 파일 | 설명 |
|---|---|
| `phys_whisper_synth.py` | v1 합성기 + 3 프리셋 + 라벨 JSONL/CLI (stdlib only). v2 확장: 19 초성/28 종성, VTLN·tempo·tilt·speaker perturbation |
| `test_phys_whisper_synth.py` | v1 계약 테스트 11종 (무인자, 약 1 s) |
| `hangul_weighted.py` | **v2**: 11,172 한글 분해·인기도 가중·혼동 쌍·화자지문 프로파일/타게팅 CLI. **v3**: ㅐ/ㅔ 분리·코다 음향·factorized·tempo 문서화 |
| `test_hangul_weighted.py` | **v2** 계약 테스트 11종 (무인자, 약 3 s) |
| `test_v3_gaps.py` | **v3** 계약 테스트 8종 (무인자, 약 2 s) |
| `test_v4_anatomy.py` | **v4** 계약 테스트 9종 (무인자, 약 3 s): 해부 파라미터·5군집·`wall_loss`·whisper×5·결정론 |
| `test_v5_locus.py` | **v5** 계약 테스트 8종 (무인자, 약 2 s): 로커스 방향·종성 글라이드·`--coarticulate` 경계 연속성·`--text`/CLI·stt-natural·결과 스키마 |
| `results/wkhush_v4_demographics_matrix.json` | **v4 보너스 실측**: wkhush 0.3.2(ABI 4) × 5군집 × 16음절 Top-5 토큰/hint 일치율 매트릭스 + 붕괴 지점(JSON만, WAV 0) |
| `results/v5_stt_ab.json` | **v5 STT A/B 실측**: 3엔진 × (25음절+12단어) × 3조건, v4 OFF vs v5 `stt-natural` exact·jCER·빈출력·환각 + 행별 결과(JSON만, WAV 0) |
| `SPEC.md` | 신호 모델, 라벨 정의, 프리셋, v2/v3 분해·가중·혼동·화자지문·코다·tempo 스펙, v4 해부 §19–22, 실측치, 한계 |
| `README.md` | 이 문서 |

## 빠른 실행

```bash
# v1 계약 테스트 (11/11)
python test_phys_whisper_synth.py
# v2 계약 테스트 (11/11)
python test_hangul_weighted.py
# v3 계약 테스트 (8/8)
python test_v3_gaps.py
# v4 계약 테스트 (9/9)
python test_v4_anatomy.py
# v5 계약 테스트 (8/8)
python test_v5_locus.py
# v5: STT 자연 프리셋 + 단어/구절 조음동화 (--text 공백 토큰 하나가 샘플 하나)
python phys_whisper_synth.py --preset stt-natural --text "가나다 바나나 사과" --seed 20261230 --out-dir out --wav
python phys_whisper_synth.py --preset stt-natural --text "가나다" --f0-hz 0 --out-dir out --wav   # 무성 속삭임
python phys_whisper_synth.py --preset stt-natural --seed 20261230 --out-dir out                   # --text 없으면 CV 16음절

# v1 라벨 생성
python phys_whisper_synth.py --preset all --count 8 --seed 20261230 --out-dir out --wav --snr-db 10

# v4: 5군집(남/여/아이/노인남/노인여) × 핵심 CV 음절 매칭 원샷 (--count 2 → 10샘플)
python phys_whisper_synth.py --preset all-demographics --count 2 --seed 20261230 --out-dir out --wav
# v4: 단일 군집 + 무성 속삭임(f0=null) 조합, 해부 인수 오버레이
python phys_whisper_synth.py --age-group elder_female --whisper --count 2 --seed 20261230 --out-dir out
python phys_whisper_synth.py --age-group child --formant-nonlinear --tract-len-cm 10.8 --wall-loss 0.3 --out-dir out
python phys_whisper_synth.py --preset breathy_voiced --count 2 --tract-len-cm 14.1 --lip-rounding 0.4 --nasality 0.3 --jitter 0.02 --shimmer 0.1 --wall-loss 0.45 --out-dir out

# v3: 순수 무성 속삭임 × tempo 3속도 (0.7 빠름 / 1.0 보통 / 1.5 느림) 원샷 프리셋 (--count 2 → 6샘플)
python phys_whisper_synth.py --preset whisper-multitempo --count 2 --seed 20261230 --out-dir out --wav

# v2: 11,172 전 음절 커버리지 계획(가중 sqrt, 총 44,688 샘플)만 출력
python hangul_weighted.py --count 44688 --weight-mode sqrt --plan-only
# v3: 미순위 10,150음절까지 자모 주변 확률로 가중하는 factorized 모드
python hangul_weighted.py --count 44688 --weight-mode factorized --plan-only
# v3: ㅐ/ㅔ 분리·코다 음향 기본 ON; v2 바이트 동일이 필요하면 --ae-e-merged --legacy-coda

# v2 타게팅: 특정 화자지문 × 특정 혼동 쌍만 집중 생성 (고정 인수)
python hangul_weighted.py --confusion-group onset_velar --target-syllables 가,각,간 --speaker-profile adult_male_low --vtln 1.10 --f0-hz 108 --breathy-ratio 0.4 --tempo 0.9 --spectral-tilt -0.2 --snr-db 12 --count 12 --out-dir out --wav
# v2 타게팅: 무성 속삭임(F0=0) + 받침 중화 그룹 + 범위 인수
python hangul_weighted.py --confusion-group final_rep_D --speaker-profile whisper_voiceless --f0-hz 0 --vtln 0.85:1.15 --snr-db 8:16 --count 8 --out-dir out
# v2 타게팅: JSON 프로파일 파일 + 모음 혼동 쌍
python hangul_weighted.py --confusion-group vowel_a_eo --speaker-profile my_profile.json --count 10 --out-dir out
```

- 무인자 실행은 사용법을 출력하고 exit 0(Windows CI no-arg 가드), 출력 ASCII, `-O` 동일.
- `--wav`로 만든 `.wav`는 커밋하지 않는다.
- 같은 `--seed`는 바이트 단위로 같은 WAV·JSONL을 만든다.

## v1 프리셋 (#1620, 무회귀)

| 프리셋 | 핵심 | 라벨 특징 |
|---|---|---|
| `breathy_voiced` | 유성 음절 안에 성문 기식 겹침 | `f0_hz` 100–200, `breath_ratio` 0.35–0.75 |
| `pure_whisper_no_f0` | 성대음 0, 순수 무성 속삭임 | `f0_hz = null`, `breath_ratio = 1.0` |
| `weak_consonant_t0` | 약한 초성/종성 파열 + 상수에너지 전이 + 선택 SNR 노이즈 | `equal_rms = true`, `strength` weak/ultra_weak |

모든 샘플 라벨(JSONL) 필수 키: `t0_ms`, `closure_ms`, `burst_ms`, `vowel_ms`,
`f0_hz`, `breath_ratio`, `strength`, `vowel`, `consonant_class`, `equal_rms`, `seed`.

## v2: 11,172 현대 한글 전수 커버리지

- `INITIALS` 19 × `MEDIALS` 21 × `FINALS` 28 = **11,172 음절 (`U+AC00`..`U+D7A3`)**.
- 초성 19종 전부 매핑: 기존 8종(ㄱㄷㅂㅋㅌㅍㅅㅎ) + 경음(ㄲㄸㅃㅆㅉ)·파찰음(ㅈㅊ)·비음/유음(ㄴㅁㄹ)·묵음 ㅇ.
- 중성 21종: 7개 기본 모음 포먼트 + 이중모음은 글라이드(예: ㅘ = 우→아, ㅢ = 으→이). **v3부터 ㅐ/ㅔ는 별도 미세 포먼트**(ㅐ F1 560/F2 1820 Hz, ㅔ F1 470/F2 1960 Hz)이고 이중모음 ㅒ/ㅖ/ㅙ/ㅞ의 끝도 ㅐ/ㅔ로 분리된다. `--ae-e-merged`는 v2의 에 공유 근사를 그대로 재현한다.
- 종성 28종(빈 종성 포함): 27개 받침을 **7종 중화 대표음** ㄱ/ㄷ/ㅂ/ㄴ/ㄹ/ㅁ/ㅇ에 매핑한다.
  v3부터 코다 음향이 무종성/폐쇄음/비음/유음 4범주로 실제 구분된다(§v3).
- `allocate_counts(total, weight_mode, min_samples=1)`: 전 음절에 `min_samples` 바닥(기본 1) 보장,
  나머지 예산만 인기도 가중 분배 → **누락 0, unique == 11,172**.
- `--count`가 `11172 × min_samples` 미만이면 명시적 오류.

## v2: 인기도 비례 가중 (`--weight-mode`)

**기본 입력은 레포에 이미 있는 `experiments/pronunciation-tts/priority.csv`를 재사용**한다
(`cp,frequency_rank,token_count`, 1,022행; 1,347개 정규화 문장 59,411 토큰; 출처 Google FLEURS
Korean train.tsv CC BY 4.0 — `experiments/pronunciation-tts/README.md` 참조).
`frequency_rank` 1위는 `다`(cp 45796), 토큰 합 59,411, **나머지 10,150 음절은 순위 없음**이므로
동일한 최저 티어(rank 1023)로 두고 추가 예산 없이 `min_samples >= 1` 바닥만 받는다.
레포에 그 파일이 없을 때만 내장 해석적 자모 prior 근사(명시적으로 "말뭉치 빈도표 아님")를 쓴다.
`--freq-table FILE`로 사용자 **JSON**(`{"가": 123.4}` 또는 `{"syllables": {...}}`)이나
**CSV**(`cp,frequency_rank,token_count` 또는 `syllable,weight`)로 교체 가능.

| 모드 | 가중치 | 특징 |
|---|---|---|
| `zipf` | 양수 score 순위의 `1/rank` | 가장 급함(고빈도 쏠림 있음, top1 ≈ 10%) |
| `log` | `log(1+score)` | 가장 완만 |
| `sqrt` **(기본)** | `sqrt(score)` | 완만·단조, top1 < 1% |
| `factorized` (v3) | 순위 있음 `sqrt(score)`, 미순위 `sqrt(total·P(초)·P(중)·P(종))` | `priority.csv` 1,022행에서 추정한 자모 주변 확률(Laplace α=1)로 **10,150 미순위 음절에 자연스러운 가중**; 바닥 1 보장 |
| `uniform` | 1 | 인기도 무시, 균등(각 4개) |

실측 (`total = 44,688 = 11,172×4`, `min_samples=1`, 기본 `priority.csv`):

| 모드 | top1 비율 | top100 비율 | 평균 top300 | 평균 bottom3000 | 최대 count | 최소 count | 누락 |
|---|---|---|---|---|---|---|---|
| `zipf` | 9.99% | 52.1% | 94.5 | 1.0 | 4,465 | 1 | 0 |
| `log` | 0.22% | 16.5% | 59.98 | 1.0 | 97 | 1 | 0 |
| `sqrt` (기본) | 0.65% | 27.5% | 76.03 | 1.0 | 291 | 1 | 0 |
| `uniform` | 0.01% | 0.9% | 4.0 | 4.0 | 4 | 4 | 0 |

→ 고빈도 그룹 평균 샘플 수 > 저빈도 그룹(단조), 전 모드 11,172 전 음절 커버(누락 0).

v3 `factorized` 실측(`total = 44,688`, 기본 `priority.csv`, `p=initial·medial·final marginals`):

| 모드 | top1 비율 | top100 비율 | 평균 top300 | 평균 bottom3000 | 최대 count | 최소 count | 누락 |
|---|---|---|---|---|---|---|---|
| `factorized` | 0.35% | 14.9% | 41.87 | 1.00 | 157 | 1 | 0 |

- 미순위 10,150음절이 균등 바닥 1이 아니라 **31개 count 단계(최대 42)**로 퍼지고, 상위 500 미순위 평균 **12.48** vs 하위 500 평균 **1.00**.
- 순위표 밖 흔한 자모 조합(`갓` 13, `뎌` 42, `엉` 등)이 희귀 조합(`뷁`, `쀍`, `쒜` → 1)보다 높은 가중을 받는다.
- 기본값은 `sqrt` 그대로(무회귀: max 291, min 1, 누락 0).

## v2: 혼동 쌍 하드네거티브 (`confusion`)

16개 명명 그룹:
- **초성 5**: `onset_velar`(ㄱ/ㄲ/ㅋ), `onset_alveolar`(ㄷ/ㄸ/ㅌ), `onset_bilabial`(ㅂ/ㅃ/ㅍ),
  `onset_sibilant`(ㅅ/ㅆ), `onset_affricate`(ㅈ/ㅉ/ㅊ)
- **중성 4**: `vowel_a_eo`(ㅏ/ㅓ), `vowel_o_u`(ㅗ/ㅜ), `vowel_ae_e`(ㅐ/ㅔ), `vowel_eo_eu`(ㅓ/ㅡ)
- **종성 7 중화**: `final_rep_G/D/B/N/R/M/NG` (27개 받침 → 7 대표음)

타게팅 생성 시 **같은 seed·같은 화자지문 perturbation을 공유하는 최소대립쌍 2샘플**을 만들고
라벨에 `target_syllable`, `confusion_group`, `error_pair_of`(상대 sample_id),
`error_pair_syllable`(상대 음절), `jamo_initial/medial/final`, `final_rep`을 기록한다.
라벨 예: `가` ↔ `까`/`카` (`onset_velar`), `가` ↔ `거` (`vowel_a_eo`), `갇` ↔ `갓/갔/갖/갗/같/갛` (`final_rep_D`).

## v2: 화자지문(스피커프린트) 변조 & 타게팅 인수

샘플마다 결정론적 시드로 변조하고 JSONL에 `speaker_profile_id` + `perturbation`
(`vtln`, `f0_hz`, `breathy_ratio`, `tempo`, `spectral_tilt`, `snr_db`)을 정확히 기록한다.

| 프로파일 | vtln | f0_hz | breathy_ratio | tempo | spectral_tilt | snr_db |
|---|---|---|---|---|---|---|
| `adult_male_low` | 1.05–1.15 | 85–115 | 0.15–0.40 | 0.90–1.05 | −0.5..−0.1 | – |
| `adult_male_high` | 0.98–1.08 | 120–165 | 0.20–0.55 | 0.95–1.10 | −0.2..0.2 | – |
| `adult_female_low` | 0.93–1.02 | 165–210 | 0.25–0.65 | 1.00–1.15 | 0.0..0.4 | – |
| `adult_female_high` | 0.85–0.94 | 210–265 | 0.30–0.75 | 1.05–1.20 | 0.1..0.5 | – |
| `adult_male_cabin` | 1.02–1.14 | 90–140 | 0.20–0.50 | 0.95–1.10 | −0.3..0.1 | 8–18 |
| `adult_female_cabin` | 0.88–1.00 | 160–230 | 0.25–0.65 | 1.00–1.15 | 0.0..0.4 | 10–20 |
| `whisper_voiceless` | 0.85–1.15 | **0 (null)** | **1.0** | 0.95–1.15 | −0.2..0.3 | – |

- 프로파일 미지정 시 시드로 7개 중 하나를 자동 선택(동일 음절 반복 시 지문 분산).
- 인수: `--vtln`(단일값/`min:max`), `--f0-hz`(`0`=무성 속삭임 유지, 단일값/`min:max`),
  `--breathy-ratio`, `--tempo`, `--spectral-tilt`, `--snr-db`, `--speaker-profile <id|json파일|인라인JSON>`.
- 개별 인수는 프로파일에 덮어쓴다. `f0_hz=0`이면 `breathy_ratio=1.0` 강제(상충 값은 오류).
- `--target-syllables 가,각` / `--confusion-group <name>`와 조합해 **특정 화자지문 × 특정 혼동 쌍**만 집중 생성.
- `spectral_tilt`는 1 kHz 고역 셸프(−1..+1 → −6..+6 dB), `vtln`은 모든 포먼트 중심·대역폭을 `1/vtln` 배율.
- **`--tempo` = duration multiplier**: 모든 구간 길이(closure/burst/aspiration/vowel/coda)에 곱하는 **길이 배율**이다.
  **`0.7` = 빠름(30% 짧음), `1.0` = 원본, `2.5` = 느림(2.5배 길음)** — 배속(speed)이 아니라 반대 방향이므로 주의.
  `--help`, 이 README, `SPEC.md` §14에 명시되어 있고 기존 CLI 계약·동작은 바뀌지 않았다(0.7이 1.0보다 짧고 2.5가 더 길다).

## v2 계약 테스트 실측 (`test_hangul_weighted.py`, 11/11 PASS, 약 3 s)

| # | 계약 | 실측 |
|---|---|---|
| 1 | 11,172 전 음절 분해·합성 왕복, 19/21/28 전부 등장, 할당 합=total·바닥≥1·누락 0 | unique **11172**, missing **0**, min 1 |
| 2 | 기본 prior = `priority.csv` 1,022 ranked·토큰합 59,411, 10,150 unranked 공통 티어 | rank1 `다`, unranked rank 1023 |
| 3 | 인기도 단조성 (zipf/log/sqrt top300 > bottom3000, uniform 균등) + 완만성 | sqrt top1 0.65%, log 0.22%, zipf 9.99% |
| 4 | `--freq-table` JSON/CSV 주입(우선순위·바닥 유지), 잘못된 표 거부 | JSON counts [98,4,1], CSV 통과 |
| 5 | 동일 음절 40회 반복 → 화자지문 분산 | 프로파일 **7/7**, vtln 40종·범위 0.287·SD 0.084, F0 35종, WAV 40/40 상이 |
| 6 | 고정 타게팅 CLI: vtln/f0/br/tempo/tilt/snr 메타 정확 + 음향 실측 | F0 추정 108.1 Hz×6, SNR 11.0–12.3 dB(목표 12), vtln centroid 1181/1077/1017 Hz, tempo 비 0.88, tilt 고저역비 0.58/2.78/11.56 |
| 7 | JSON 프로파일 범위 6샘플 전부 범위 내 | vtln·f0·br·tempo·tilt·snr 모두 in-range |
| 8 | 무성 속삭임 타게팅 `f0_hz=0` → null·br 1.0·voicing<0.20, 상충 인수 거부 | voicing **0.0928** |
| 9 | 혼동 쌍 라벨 정합성: 16그룹·상호 대칭·쌍 공유 seed/perturbation·상대 sample_id | 갇↔갓/갔/갖/갗/같/갛 등 |
| 10 | 19 초성+21 중성+28 종성 전 자모 합성, 표 검증, 이중모음 글라이드 | 66 대표 음절, ㅘ=우→아 |
| 11 | 동일 시드 바이트 결정론(PCM·라벨·JSONL·WAV·계획) + 공개 안전 마커 0 | PASS, 로컬 hit 0 |

- 기존 #1620 계약 테스트 **11/11 PASS 무회귀** (지표 동일: 0.153 dB, 0.7049, 0.0486/0.9641 등).
- 합계 **22/22 PASS** (`-O` 동일, ASCII 출력).
- `scripts/public-safety-scan.sh experiments/wkhush-phys-whisper-synth` → **0 hits**;
  `scripts/private-name-check.py` → **hits=0** (PR 검증 기록).

## CI 메모

- 이 실험 루트는 `research-selftest-routing.mjs` 라우팅 테이블에 등록하지 않았다.
  미등록 `.py`는 `script-selftest.yml` / `script-selftest-artifact.yml`(windows-latest)이
  변경 커밋의 스크립트를 인자 없이 직접 실행한다 → 4개 `.py` 모두 무인자 exit 0, 출력 ASCII.
- 외부 패키지 0이라 setup 단계가 필요 없다. `priority.csv`는 레포 파일(13 KB)만 읽는다.

## v3 보강 (#1652, 2026-12-30 극한 스트레스 리포트의 구멍 4종 + multitempo)

### ① ㅐ / ㅔ 미세 포먼트 분리 (기본 ON)

| 중성 | F1 (BW) Hz | F2 (BW) Hz | F3 (BW) Hz |
|---|---|---|---|
| ㅐ | **560** (85) | **1820** (120) | 2600 (190) |
| ㅔ | **470** (80) | **1960** (120) | 2600 (190) |
| (legacy `에`) | 500 (80) | 1900 (120) | 2600 (190) |

- 한국어 음향학의 보수적 서울 기준(ㅐ가 ㅔ보다 더 열림=높은 F1·조금 낮은 F2)의 **소규모 실제 차이**다. 현대 화자의 ㅐ/ㅔ 합류는 한계로 명시한다.
- 같은 시드 실측: WAV 상이, 스펙트럼 중심 **ㅐ 1265.6 Hz < ㅔ 1337.0 Hz**, F1 대역(430–650 Hz) 비 **0.454 > 0.407**, F2 대역(1750–2050 Hz) 비 **0.251 < 0.282**.
- 기존 v1 프리셋 7모음(`VOWELS`)과 legacy `에` 포먼트는 무변경. `--ae-e-merged`(또는 `ae_e_distinct=False`)는 v2 바이트 동일.

### ② 받침(종성) 코다 음향 구분 (`coda_detail=true` 기본, `--legacy-coda`로 v2 복원)

| 코다 범주 | 구현 | 실측(모음 아, 시드 123456–123459 평균) |
|---|---|---|
| 무종성(open) | 모음 페이드아웃 뒤 추가 에너지 없음 | 꼬리 RMS **0.0** |
| 폐쇄음 ㄱ/ㄷ/ㅂ | 폐쇄 무음(25–45 ms) → burst(5–10 ms) → **무성 release tail**(14–22 ms, 고역 대역 노이즈 감쇠) | 꼬리 고역(1–6 kHz) 비 **0.73–1.00**, 꼬리/모음 **0.19** |
| 비음 ㄴ/ㅁ/ㅇ | **저역 공명 murmur**(F1 300/270/330 Hz + 약한 F2 1500/850/1100 Hz) | 저역(60–600 Hz) 비 **0.89–0.90**, 중심 **374–434 Hz**, F2 밴드 우세비 **2.7–19.5배** |
| 유음 ㄹ | **포먼트 전이**(직전 모음 포먼트 → 유음 320/1450/2500 Hz 글라이드) | 저역 비 **0.16**, 중심 **1329 Hz**, 전이 Hellinger **0.641**, 모음 의존 Hellinger **0.588** |

- 무종성+7대표음 = **8종 WAV 전부 상이**. 비음은 직전 모음과 무관한 정지 공명(같은 시드에서 ㅏ/ㅜ 코다 본체 바이트 동일), 유음은 직전 모음에 따라 달라져 "포먼트 전이"임을 정량 확인한다.
- 라벨에 `coda_type`(`open|plosive|nasal|liquid`), `coda_tail_ms`, `coda_detail` 추가. 기존 `coda_class`/`coda_closure_ms`/`coda_burst_ms`/`coda_t0_ms` 키·산술은 그대로다.
- `--legacy-coda`(또는 spec `coda_detail=false`)는 v2 합성을 바이트 동일 재현한다(폐쇄음 release tail 0).

### ③ `--tempo` 방향 문서화

`--help`(hangul_weighted `--tempo` + epilog), 이 README, `SPEC.md` §14에
"**tempo = duration multiplier (0.7 fast / 2.5 slow), NOT a speed multiplier**"를 명시했다. CLI 동작·라벨 계약 무변경.

### ④ `--weight-mode factorized`

`priority.csv` 1,022개 순위 행(토큰 합 59,411)에서 초성 19 / 중성 21 / 종성 28의 주변 확률을 추정한다(Laplace α=1, 순위표에 없는 종성 ㄿ·중성 ㅒ 등도 양수).
순위가 있는 음절은 실제 score, 미순위 10,150음절은 `total × P(초) × P(중) × P(종)`의 `sqrt` 가중으로 채운다. `min_samples=1` 바닥·11,172 커버리지·`sqrt` 기본값은 그대로다. 상세 수치는 §인기도 가중 표 참조.

### ⑤ `--preset whisper-multitempo` (원샷 프리셋)

- `f0_hz=0`(→ `null`), `breathy_ratio=1.0` 순수 무성 속삭임을 **tempo 0.7(빠름) / 1.0(보통) / 1.5(느림)** 3속도로 한 번에 생성한다.
- `--count N` → **3N 샘플**(동일 seed·음절·자음·강도 공유, 길이만 tempo로 스케일).
- 실측(seed 20261230, count 2): 그룹0 길이 `303.3 / 386.1 / 524.2 ms`, 그룹1 `255.2 / 317.4 / 421.1 ms` → 0.7 < 1.0 < 1.5, 전부 `f0_hz=null`·`breath_ratio=1.0`, 최악 voicing **0.1433 < 0.25**.
- 라벨: `preset="whisper-multitempo"`, `tempo`, `tempo_group`, `sample_id="whisper-multitempo-%04d-t07|t10|t15"`.

### v3 계약 테스트 (`test_v3_gaps.py`, 8/8 PASS)

| # | 계약 | 실측 |
|---|---|---|
| 1 | ㅐ/ㅔ 포먼트 분리·WAV 상이·F1/F2 방향·`--ae-e-merged` 하위호환 | centroid 1265.6/1337.0 Hz, F1 0.454/0.407 |
| 2 | 무종성 꼬리 0 vs 폐쇄음 closure+burst+무성 tail, legacy coda 0 | 꼬리 고역 0.73–1.00, legacy tail 0 |
| 3 | 비음 저역 공명(ㄴ/ㅁ/ㅇ F2 구분)·정지성(모음 무관) | 저역 0.886–0.904, F2 비 2.7–19.5 |
| 4 | 유음 포먼트 전이(모음 의존·전이 H)·8종 WAV 상이 | H 0.641 / 0.588, 8/8 상이 |
| 5 | `tempo` duration multiplier `--help`·README·SPEC + 길이 순서 | 0.7 < 1.0 < 2.5, vowel 비 0.700 |
| 6 | `factorized` 11,172 커버·미순위 비균등·기본 sqrt 무회귀·CLI | 미순위 max 42, 31단계, top500 12.48 vs 1.00 |
| 7 | `whisper-multitempo` 3속도 원샷·무성·길이 순서·결정론 | 6샘플, 0.7<1.0<1.5, voicing 0.1433 |
| 8 | v3 경로 시드 결정론·로컬 공개 안전 마커 0·WAV 파일 0 | hits 0, wav 0 |

- 기존 v1 11/11 + v2 11/11 = **22/22 무회귀**, 합계 **30/30 PASS**.
- `scripts/public-safety-scan.sh experiments/wkhush-phys-whisper-synth` → **0 hits**.

## v4 확장 (이 PR, 2026-12-30) — 남여애노 5군집 + 구강/성도 구조 물리 모델

> 모든 v4 파라미터는 옵트인. 중립 기본값(`tract_len_cm=17.5, lip_rounding=0, nasality=0,
> jitter=0, shimmer=0, wall_loss=0, formant_nonlinear=false`)이면 v1/v2/v3와 **바이트 동일**
> → 기존 30/30 테스트 무회귀.

### 구강/성도 물리 파라미터 (`phys_whisper_synth.py`)

| 인수 | 범위(기본) | 모델 | 실측(아, voiced f0=120/br=0.3) |
|---|---|---|---|
| `--tract-len-cm` | 8.5–21.0 (17.5) | `s = 17.5/L` → F1/F2/F3/F4 중심·대역폭 스케일; 비중립이면 F4(3400 Hz/BW 240/gain .22) 합류 | F1 672→804→994→1281→1648 Hz (L 21→17.5→14.1→10.8→8.5), F2 1027→2511, F3 2116→5194 |
| `--formant-nonlinear` | flag | `m_k = 1+(s-1)·gamma_k`, gamma (1.0, 0.92, 0.80, 0.70): F1은 그대로, F2–F4 압축 | 아이(10.8): F3 4051→3741, F4 5509→4877 Hz |
| `--lip-rounding` | 0–1 (0.0) | 실효 성도 길이 +최대 12%(우/오는 1.0, 다른 모음은 0.6 가중) → F1–F4 하향 | F2 비: 아 0.932 vs 우 0.884 (lr=1.0), 원순 모음에 더 강함 |
| `--nasality` | 0–1 (0.0) | 275 Hz(BW 90) 비음 공명 가산 + 1 kHz(BW 260) 반공명 노치(깊이 0.55·nasality) | 저역(220–330 Hz) 0.0023→0.1126→0.2955, 노치(850–1150) 0.0321→0.0249→0.0158; 속삭임 저역 0.0000→0.0278 |
| **`--wall-loss`** | 0–1 (0.0; 프리셋 0.25–0.50) | 연조직 구강벽 손실: `B_eff = B·(1+wall_loss·k)`, k=(1.0, 0.55, 0.32, 0.20) **F1>F2>F3>F4 대역폭 확대**(중심 이동 0) + 1차 저역통과 고역 감쇠(5.2→2.2 kHz) | F1 첨예도 0.566→0.511→0.492→0.440, 고역(3.5–7.8k) 비 0.0105→0.0077→0.0069→0.0037 (wl 0→0.35→0.5→1.0), F1 BW ×2.0 |
| `--jitter` | 0–0.05 (0.0) | 성대 주기마다 `T_k = T0·(1+jitter·u)`, 위상 연속(유성 성문원 전용) | jitter 0→0.05: voicing coherence 0.660→0.062 |
| `--shimmer` | 0–0.30 (0.0) | 성대 주기마다 진폭 `1+shimmer·w` (전용 시드 RNG) | shimmer 0→0.30: 20 ms 블록 RMS CV 0.044→0.120 |

- `f0_hz=null` 무성 속삭임에는 성대 주기 운동이 없으므로 jitter/shimmer는 무변(라벨에는 기록). nasality·tract·lip·wall_loss는 속삭임에도 적용.
- 라벨 기록: `age_group`, `tract_len_cm`, `lip_rounding`, `nasality`, `jitter`, `shimmer`, `wall_loss`, `formant_nonlinear`.

### 5군집 프리셋 (`--preset all-demographics` / `--age-group <id>`)

| age_group | tract_len_cm | f0_hz | breath_ratio | spectral_tilt | tempo | jitter | shimmer | wall_loss |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `adult_male` | 17.5 | 120.0 | 0.20 | −0.20 | 1.00 | 0.008 | 0.03 | 0.35 |
| `adult_female` | 14.1 | 215.0 | 0.32 | +0.25 | 1.00 | 0.010 | 0.04 | 0.35 |
| `child` | 10.8 | 300.0 | 0.10 | +0.20 | 1.00 | 0.006 | 0.02 | 0.25 |
| `elder_male` | 17.8 | 112.0 | 0.42 | −0.30 | **1.18** | 0.020 | 0.15 | 0.50 |
| `elder_female` | 14.5 | 180.0 | 0.48 | +0.05 | **1.18** | 0.022 | 0.17 | 0.50 |

- `--preset all-demographics --count N` → **5N 샘플**. index i는 5군집에서 **같은 seed·같은 핵심 CV 음절**(가/나/다/라/마/바/사/아/자/하/고/구/기/노/도/보) 공유 → 매칭 비교. sample_id `all-demographics-<group>-<i:04d>`.
- `--age-group <id>`: 단일 군집. `--whisper`: 같은 해부 메타로 `f0_hz=null, breath_ratio=1.0` 무성 속삭임. 개별 해부 인수는 프리셋 값을 덮어쓴다.
- 실측(seed 20261230, count 2): F0 추정 119.7/213.8/298.1/111.9/179.8 Hz, 스펙트럼 중심 아이 1252 > 여 1184 > 남 795 Hz, 노인 tempo 1.18로 길이 ×1.18, 노인 voicing coherence 하락(남 0.839→0.394, 여 0.602→0.274).
- `--whisper` × 5군집: 10샘플 전부 `f0_hz=null`·`breath_ratio=1.0`, 최악 voicing 0.0813 < 0.25, 군집별 WAV 5/5 상이.

### wkhush 5군집 교차 불변성 실측 (`results/wkhush_v4_demographics_matrix.json`)

- origin/main `3a6458d` wkhush **0.3.2 (ABI 4)** 빌드 · `--shorthand --jsonl --fingerprints --phase0 --fast` (+`--hint-calib`) · 16 핵심 CV 음절 × 5군집 × 2 seed × voiced/whisper = 320클립(합성, clean, WAV 0).
- **accepted 80/80 voiced · 80/80 whisper** (그룹별 16/16).
- **Top-5 토큰 순서 일치율**(교차군집): voiced 평균 **0.0875** (남↔여 0.3125, 남↔노인남 0.1875, 여↔노인여 0.375, **아이↔누구나 0.00**); whisper 평균 0.1187. 그룹 내 다른 seed 일치 0.725(voiced) → 하락은 해부 이동 탓.
- **Top-5 집합 일치율**: voiced 평균 **0.631** (아이 0.50–0.62), whisper 평균 **0.444** (아이↔누구나 **0.00**).
- **speaker_hint (`--hint-calib`)**: 교차군집 평균 0.013(voiced)/0.063(whisper) ≈ 0 → 군집을 다른 화자로 태깅. 다만 그룹 내 다른 seed 일치도 0.00–0.44(평균 0.175/0.238), 고유 hint 7–13/16(기본 6–13) → hint는 클립별 태그이지 안정적 군집·음절 id가 아니다.
- **강점**: wkhush 검출은 해부 변동에도 80/80 견고; voiced 남↔여↔노인 Top-5 집합 보존.
- **붕괴**: ① 아이 — voiced 순서 0.00, whisper 집합 0.00(짧은 성도로 F1 1296 Hz가 1021–1397 밴드 경계를 넘음). ② 노인 거칠기 — 같은 성별 성인↔노인도 순서 0.19/0.38. ③ whisper는 상위 밴드(B5–B7) 순위 불안정으로 voiced보다 낮음.

### v4 계약 테스트 (`test_v4_anatomy.py`, 9/9 PASS)

| # | 계약 | 실측 |
|---|---|---|
| 1 | 중립 기본값 바이트 동일·v4 메타·범위 검증 | PCM/sha 동일, 검증 9건 |
| 2 | tract 길이 단조(F1–F4↑)·대역폭 스케일·비선형 압축 | F1 672→1648, F3 4051→3741 |
| 3 | lip_rounding F1–F3 하향·원순 모음 강화 | F2 비 아 0.932 < 우 0.884 |
| 4 | nasality 저역↑·노치↓·속삭임 유지 | 저역 0.0023→0.2955 |
| 5 | wall_loss F1 첨예도↓·고역↓·k F1>F2>F3>F4 | 0.566→0.440, 0.0105→0.0037 |
| 6 | jitter 응집↓·shimmer CV↑·속삭임 무변·결정론 | voicing 0.660→0.062, CV 0.044→0.120 |
| 7 | 5군집 프리셋·all-demographics 결정론·F0·중심·tempo·노인 | 10샘플, F0 119.7–298.1 Hz |
| 8 | 순수 속삭임(f0=null) × 5군집 무회귀 | 최악 voicing 0.0813 |
| 9 | v4 시드 결정론·안전 스캔·WAV 0 | hits 0, wav 0 |

- 기존 v1 11/11 + v2 11/11 + v3 8/8 = **30/30 무회귀**, 합계 **39/39 PASS** (`-O` 동일, ASCII 출력).

## v5 확장 (이 PR, 2026-12-30) — 자음 조음 로커스 전이 + 조음동화 + STT 자연 프리셋

> 모든 v5 파라미터는 옵트인. 중립 기본값(`locus_transition=0.0, coarticulate=0.0, vowel_scale=1.0`)이면
> v1–v4와 **바이트 동일** → 기존 39/39 테스트 무회귀 + v5 8/8 = **47/47 PASS**.
> 근거: `.synth-stt-check/REPORT.md`(일반 STT 6모델 검증)의 1순위 결함 — 초성 뒤 F2/F3 전이 부재로
> 전부 `아`로 인식, 음절 간 100 ms 무음, 짧은 모음 — 을 보강.

### ① 조음 위치별 로커스 전이 (`--locus-transition`, 0–1, 기본 0.0)

| 초성 | F1/F2/F3 로커스 (Hz, 17.5 cm 성인남 기준) | 전이 T (0→1) |
|---|---|---|
| 양순 ㅂ/ㅍ/ㅃ | 250 / **800** / 2200 | 35→65 ms |
| 치조 ㄷ/ㅌ/ㄸ/ㅅ/ㅆ/ㅈ/ㅊ/ㅉ | 300 / **1800** / 2600 | 35→65 ms |
| 연구개 ㄱ/ㅋ/ㄲ (후설) | 300 / **1300 = 1300** (velar pinch) | 35→65 ms |
| 연구개 ㄱ/ㅋ/ㄲ (전설) | 300 / **2150 = 2150** (velar pinch) | 35→65 ms |
| 비음 ㄴ / ㅁ | **270**/1550/2600 · **260**/900/2200 (저역 머머 로커스) | 20→30 ms |
| 유음 ㄹ | 320 / 1450 / **2100** (F3 하강) | 25→35 ms |

- 모음 핵 첫 35–65 ms를 raised-cosine으로 로커스→모음 목표로 글라이드(biquad 상태 연속, 40샘플 블록).
  로커스는 모음 목표와 같은 성도 스케일(tract/lip/vtln/nonlinear/wall_loss)을 따른다. `--locus-transition`은
  로커스 시작점과 전이 길이를 함께 블렌딩(0=레거시 바이트 동일).
- 비음(ㄴ/ㅁ/ㅇ)·유음(ㄹ) **종성**은 모음 끝 20–35 ms가 종성 로커스로 글라이드하고 비음 머머에 ~1 kHz
  반공명 노치를 건다. 실측: `간` 꼬리 220–330 Hz 비 0.000→**0.0605**, 1000–1350 Hz 비 0.1078→**0.0283**.
- 실측(voiced f0=130, 모음 초입 3–28 ms): `바` 650–950 Hz 0.0362 vs `다` 0.0056 vs `가` 0.0023;
  `다` 1650–1950 Hz 0.0097 vs `바` 0.0001; `기` 1950–2350 Hz 0.0134 vs `구` 0.0006. `locus=0`은 `바/다/가` 모두 0.6827로 같다.

### ② 조음동화와 단어/구절 헬퍼 (`--coarticulate`, `--text "가나다"`)

- `synthesize_text(text, seed, ...)`: 한글 음절 문자열을 한 클립으로 합성(음절 j는 시드 `seed+j*7`의
  `hangul_weighted` 레시피 그대로). `coarticulate=0`이면 레거시 100 ms 무음으로 이어 붙임(기존 단어 조립과 바이트 동일).
- `coarticulate>0`: 인접 음절을 **등가전력 크로스페이드**(겸침 `12 ms × coarticulate`, 프리셋 0.8 → **9.6 ms**)로
  겹쳐 무음 간격을 없애고, 유성 F0를 단어 전체에서 최대 `6% × coarticulate`(프리셋 0.8 → 4.8%) 하향한다.
  실측 `가나다`: 최장 저에너지(< −40 dB) 구간 **145 → 45 ms**, 길이 **1311.8 → 1092.5 ms**, F0 [130,130,130] → **[130, 126.9, 123.8] Hz**.
- CLI `--text "가나다 바나나"`: 공백 토큰 하나가 샘플 하나. `--f0-hz`(0=무성), `--breathy-ratio`로 음성 조건 선택(기본 130 Hz / 0.2).

### ③ `--preset stt-natural`

`locus_transition=1.0`, `coarticulate=0.8`, `wall_loss=0.35`, `vowel_scale=1.32`(모음 핵 +32%, 요구 +25~40% 안).
개별 인수(`--locus-transition`, `--coarticulate`, `--vowel-scale`, `--wall-loss`)로 덮어쓸 수 있고,
`--text` 없이 `--preset stt-natural`만 주면 핵심 CV 16음절을 한 음절씩 만든다.

```bash
python phys_whisper_synth.py --preset stt-natural --text "가나다 바나나 사과" --seed 20261230 --out-dir out --wav
python phys_whisper_synth.py --preset stt-natural --text "가나다" --f0-hz 0 --out-dir out --wav
python phys_whisper_synth.py --text "가나다" --locus-transition 0 --coarticulate 0 --vowel-scale 1.0 --out-dir out  # v4 OFF
```

### ④ STT A/B 실측 (`results/v5_stt_ab.json`, WAV 커밋 0)

같은 시드로 단음절 25 + 단어 12 × `voiced`/`breathy`/`pure_whisper` = 111클립을 v4 OFF(commit `845e49d`)와
v5 ON(`--preset stt-natural`)으로 짝지어(222클립) 일반 STT 3엔진으로 측정했다. faster-whisper small은
`temperature=0.0` 고정(기본 fallback 샘플링은 같은 WAV에도 출력이 16/99 바뀌는 비결정론이어서 결정론 greedy로 측정).

| 엔진 | v4 OFF exact (단/단어) | v5 exact (단/단어) | v4 jCER (단/단어) | v5 jCER (단/단어) | v4→v5 빈출력 | v4→v5 환각 |
|---|---|---|---|---|---|---|
| sherpa-onnx 한국어 zipformer | 4.0% / 0.0% | 4.0% / 0.0% | 0.776 / 0.793 | 1.000 / 0.888 | 43%→40% | 1%→2% |
| faster-whisper small (temp 0) | 0.0% / 2.8% | **5.3% / 0.0%** | 0.980 / 0.902 | **0.891 / 0.745** | **78%→49%** | 1%→5% |
| whisper.cpp large-v3-turbo q4_0 | 4.0% / **11.1%** | **8.0%** / 0.0% | 1.298 / 0.789 | 1.462 / 0.825 | 3%→1% | 17%→23% |

- **좋아짐**: Whisper small은 빈 출력이 78%→49%(단음절 96%→67%)로 크게 줄고 단음절 exact 0%→5.3%(breathy 12%),
  전체 jCER 0.955→0.844. turbo는 단음절 exact 4%→8%(세 조건 모두)이고 voiced/pure_whisper 단어 jCER도 개선.
- **안 좋아짐**: sherpa zipformer는 exact 2.7% 무변·jCER 0.781→0.964 악화(`짜/쫙/진짜`로 인식). turbo 단어 exact는
  11.1%→0%(v4의 `사과`·`감사` 정확 일치 소실, ㅅ 계열을 `자`로 읽음), 전체 6.3%→5.4%. **word-level exact는 아직 v4보다 낫지 않다.**
- 원인 일부(isolate, 로컬 탐색): `coarticulate=0`이면 small 단어 jCER 0.705 vs 0.8일 때 0.745; `wall_loss=0`도
  ㅅ→사 회복 없음; turbo words 0% 그대로 — 물리 파라미터만으로는 일반 STT의 성분 파형·VOT·운율 요구를 채우지 못한다.
- 전체 18칸 표·행별 결과·엔진 메타는 `results/v5_stt_ab.json`. 상세 스펙은 `SPEC.md` §23–27.

### ⑤ v5 계약 테스트 (`test_v5_locus.py`, 8/8 PASS)

| # | 계약 | 실측 |
|---|---|---|
| 1 | 중립 v5 기본값 바이트 동일·v5 메타 키·범위 검증 6건 | PCM/sha 동일 |
| 2 | 로커스 표 방향·전이 길이(35–65/20–30/25–35 ms)·amount 블렌딩·성도 스케일 | 800/1800/1300·2150 Hz |
| 3 | 실측 초입 F2 전이 방향·수렴·`locus=0` 평탄 | `바` 0.0362 vs `다` 0.0056 |
| 4 | 비음/유음 종성 글라이드 + `locus=0` 무변화 | 30/35 ms, 꼬리 0.0605 |
| 5 | `--coarticulate` 경계 연속성·길이·F0 하향·등가전력 산술 | 145→45 ms, F0 130→123.8 |
| 6 | `--text` 결정론·CLI·whisper 무성·16 CV·exit 2 | JSONL/WAV 바이트 동일 |
| 7 | `stt-natural` 값(locus 1.0·coarticulate 0.8·wall_loss 0.35·vowel_scale 1.32) | 신장비 1.32 |
| 8 | 속삭임 voicing 최악 0.0331 · 결정론 · `v5_stt_ab.json` 스키마 · 공개 안전 0 · WAV 0 | hits 0, wav 0 |

- 기존 v1 11/11 + v2 11/11 + v3 8/8 + v4 9/9 = **39/39 무회귀**, 합계 **47/47 PASS** (`-O` 동일, ASCII).

## 한계 (정직)

- **물리 대리 합성 데이터다.** 하모닉+대역 노이즈 음원과 3–4개 모음 공명기 근사로 실제 인간 음색,
  조음 결합(coarticulation), 화자 개성, 자연 운율이 없다. 실음원 WER/인식률과 별개 검증 필요.
- **v4 해부 모델은 1차 물리 대리다**: tract 스케일은 균일관 `17.5/L`(비선형 옵션은 경험적 압축), lip rounding은 실효길이 가산,
  nasality는 275 Hz 비음 공명(pole)+1 kHz 노치, wall_loss는 대역폭 확대+1차 저역통과, jitter/shimmer는 주기별 백색 변조다.
  실제 사람 성대·벽 진동·비강 음향 측정이 아니다. 받침 코다·초성 자음은 성도 스케일 대상이 아니며(모음 핵만),
  `hangul_weighted.py` 11,172 음절 CLI에는 v4 군집 인수를 배선하지 않았다.
- v4 wkhush 매트릭스는 clean(잡음 0) · 16 CV 음절 · 2 seed · 기본 Top-5 토큰만(#1654 `--ortho` 미머지)이며, 잡음/연속 스트림·실제 화자 일반화 수치가 아니다.
- `priority.csv`는 FLEURS 한국어 1,347문장(59,411토큰)에서 나온 **철자 빈도 근사**로 1,022음절만
  순위가 있다. `factorized`의 미순위 10,150음절 가중은 **독립 가정(total×P(초)P(중)P(종))의 추정**이지 실측 빈도가 아니다(예: `뎌`가 과대 추정될 수 있음). `min_samples=1` 바닥 보장.
- ㅐ/ㅔ 분리는 보수적 서울 기준의 **소규모 포먼트 오프셋**이고 현대 한국어의 ㅐ/ㅔ 합류·개인차·조음 결합은 반영하지 못한다. 이중모음은 2모음 글라이드 근사. 받침은 여전히 7종 중화 대표음 단위이며 27개 받침 자모별 차이(ㄳ/ㄺ 등)는 없다 — v3 코다 보강은 **무종성/폐쇄음/비음/유음 4범주** 구분이다.
- `spectral_tilt`는 1 kHz 고역 셸프 ±6 dB, VTLN은 포먼트 일괄 1/vtln 스케일의 단순 근사다.
- 화자지문 변조는 합성 파라미터 공간의 분산이며 실제 화자 인식 성능/화자 구분도 수치가 아니다.
- `whisper-multitempo`는 같은 음절을 길이만 바꾼 합성 triplet이며 실제 말하기 속도 변화의 스펙트럴 재조정(감쇠·협화음 변화)은 없다.
- v3/v4 음향 지표는 고정 시드 픽스처 기준의 계약 수치이며 실제 음성에서의 분리 성능이 아니다.
- **v5 로커스·조음동화는 1차 대리 모델이다**: 로커스 값은 문헌 대표값 기반(자연 발화 LPC 측정 아님), 전이 1구간
  raised-cosine으로 협화음·VOT·성문 파형·운율은 여전히 단순하다. STT A/B는 단일 시드·111클립·결정론 greedy 측정이며
  통계적 신뢰구간이 없다. v5 프리셋을 v4 5군집·`hangul_weighted.py` CLI와 조합하는 배선은 하지 않았다.

## 관련

- 이슈 #1432 (WkHush 추적), PR #1620 (v1 합성기), PR #1630 (v2 합성기), PR #1652 (v3), PR #1660 (v4, 이 PR의 스택 base), PR #1654(직교 토큰 `--ortho`, 미머지), PR #1613의 24 log 밴드 Hellinger 지표 공유.
- `wkhush` C++ 코어(`experiments/wk-shorthand-cpp/`)와 프로덕션 코드는 변경하지 않는다.
