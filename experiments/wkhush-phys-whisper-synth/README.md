# wkhush-phys-whisper-synth — 약한발음·무성·기식 물리 속삭 합성기 (+ v2 11,172 한글·인기도·화자지문)

`wkhush` 약한발음 강화·미세조정·평가용 **결정론적 물리 `source-filter` 속삭임 합성기**와
정답 라벨 JSONL 생성기다. Python 표준 라이브러리만 사용(외부 패키지 0), 오디오 바이너리
커밋 0, 기존 프로덕션 코드 무변경.

- **v1 (#1620)**: 3개 훈련 프리셋(`breathy_voiced`, `pure_whisper_no_f0`, `weak_consonant_t0`), 계약 테스트 11종.
- **v2 (이 PR)**: **현대 한글 11,172자 전수(19×21×28)**, **인기도 비례 가중 샘플링**, **혼동 쌍 하드네거티브**,
  **화자지문(스피커프린트) 변조/타게팅**, 계약 테스트 11종 추가 → **합계 22/22 PASS**.

> ⚠️ **한계**: 실제 인간 음색이 아니다. 하모닉/대역 노이즈 음원 + 3개 모음 포먼트
> 공명기로 만든 물리 대리 데이터이며, 경계·비율·강화 학습용 정답 라벨이다. 음성 인식기
> 또는 자연 발화 측정 t₀가 아니다. 실제 인간 음색·조음 결합(coarticulation)·실음원 WER은
> 별도 검증이 필요하다(§한계).

## 파일

| 파일 | 설명 |
|---|---|
| `phys_whisper_synth.py` | v1 합성기 + 3 프리셋 + 라벨 JSONL/CLI (stdlib only). v2 확장: 19 초성/28 종성, VTLN·tempo·tilt·speaker perturbation |
| `test_phys_whisper_synth.py` | v1 계약 테스트 11종 (무인자, 약 1 s) |
| `hangul_weighted.py` | **v2**: 11,172 한글 분해·인기도 가중·혼동 쌍·화자지문 프로파일/타게팅 CLI |
| `test_hangul_weighted.py` | **v2** 계약 테스트 11종 (무인자, 약 3 s) |
| `SPEC.md` | 신호 모델, 라벨 정의, 프리셋, v2 분해/가중/혼동/화자지문 스펙, 실측치, 한계 |
| `README.md` | 이 문서 |

## 빠른 실행

```bash
# v1 계약 테스트 (11/11)
python test_phys_whisper_synth.py
# v2 계약 테스트 (11/11)
python test_hangul_weighted.py

# v1 라벨 생성
python phys_whisper_synth.py --preset all --count 8 --seed 20261230 --out-dir out --wav --snr-db 10

# v2: 11,172 전 음절 커버리지 계획(가중 sqrt, 총 44,688 샘플)만 출력
python hangul_weighted.py --count 44688 --weight-mode sqrt --plan-only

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
- 중성 21종: 7개 기본 모음 포먼트 + 이중모음은 글라이드(예: ㅘ = 우→아, ㅢ = 으→이). ㅐ/ㅔ는 에 포먼트 공유(근사).
- 종성 28종(빈 종성 포함): 27개 받침을 **7종 중화 대표음** ㄱ/ㄷ/ㅂ/ㄴ/ㄹ/ㅁ/ㅇ에 매핑.
  파열 대표음은 약한 폐쇄+burst, 비음/유음은 저역 murmur.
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
| `uniform` | 1 | 인기도 무시, 균등(각 4개) |

실측 (`total = 44,688 = 11,172×4`, `min_samples=1`, 기본 `priority.csv`):

| 모드 | top1 비율 | top100 비율 | 평균 top300 | 평균 bottom3000 | 최대 count | 최소 count | 누락 |
|---|---|---|---|---|---|---|---|
| `zipf` | 9.99% | 52.1% | 94.5 | 1.0 | 4,465 | 1 | 0 |
| `log` | 0.22% | 16.5% | 59.98 | 1.0 | 97 | 1 | 0 |
| `sqrt` (기본) | 0.65% | 27.5% | 76.03 | 1.0 | 291 | 1 | 0 |
| `uniform` | 0.01% | 0.9% | 4.0 | 4.0 | 4 | 4 | 0 |

→ 고빈도 그룹 평균 샘플 수 > 저빈도 그룹(단조), 전 모드 11,172 전 음절 커버(누락 0).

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

## 한계 (정직)

- **물리 대리 합성 데이터다.** 하모닉+대역 노이즈 음원과 3개 모음 공명기 근사로 실제 인간 음색,
  조음 결합(coarticulation), 화자 개성, 자연 운율이 없다. 실음원 WER/인식률과 별개 검증 필요.
- `priority.csv`는 FLEURS 한국어 1,347문장(59,411토큰)에서 나온 **철자 빈도 근사**로 1,022음절만
  순위가 있고 나머지 10,150음절은 빈도가 주장되지 않는다 → 그 티어는 바닥 1개뿐이다.
  내장 fallback prior는 자모별 대략 가중치의 곱이라 말뭉치 빈도가 아니다.
- 중성 ㅐ/ㅔ는 같은 에 포먼트를 공유하고 이중모음은 2모음 글라이드 근사, 종성은 7종 중화 대표음만
  모델링한다(27개 받침의 실제 음향 차이 없음). 발음 정밀도 데이터가 아니다.
- `spectral_tilt`는 1 kHz 고역 셸프 ±6 dB, VTLN은 포먼트 일괄 1/vtln 스케일의 단순 근사다.
- 화자지문 변조는 합성 파라미터 공간의 분산이며 실제 화자 인식 성능/화자 구분도 수치가 아니다.

## 관련

- 이슈 #1432 (WkHush 추적), PR #1620 (v1 합성기), PR #1613의 24 log 밴드 Hellinger 지표 공유.
- `wkhush` C++ 코어(`experiments/wk-shorthand-cpp/`)와 프로덕션 코드는 변경하지 않는다.
