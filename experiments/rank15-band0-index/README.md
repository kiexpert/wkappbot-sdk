# Rank15 Band 0 제외 파생 인덱스 (`frames_no_band0`) + 옵트인 `B2_drop7_rank` 검색

성대음 대역(Band 0 = 70–1021 Hz)을 제거하고 남은 밴드 1..7의 상대 순서를 왼쪽으로 당겨
재정렬한 **`B2_drop7_rank`** 파생 토큰을 Rank15 원본 DB(`main_pool.sqlite`)에 손대지 않고
추가하는 **독립 레퍼런스 모듈**입니다. 기존 8밴드 기본 경로는 그대로 두고, 근사 검색의
`drop_band0=True` 옵트인 경로만 `B2_drop7_rank` 프레임 비용을 씁니다.

- 토큰/티어 계약 정본: PR #1681 `experiments/wk-shorthand-cpp/wk_token_spec.hpp`
  (`kTokenBaseMask=0x7FFF`, `kTokenResonanceBit=0x8000`, `B2_drop7_rank` 32,768-entry LUT,
  FNV-1a 64 `0x2957cbcb7786d105`)
- 선행 A/B 실험(2026-12-30, Band 0 제외): `full_8band` 대비 `B2_drop7_rank`가
  `whisper→voiced` 교차검색 recall@1 **3.09% → 21.28% (×6.9)**, `speed=2` **×11.7**,
  `distance=0` 충돌 증가 **0** — 이 PR은 그 실험 코드를 **실제 동작 코드 + 단위 테스트 + 실측**으로 옮긴 것
- 의존성: Python 표준 라이브러리만 (`sqlite3`, `hashlib`, `struct`, `unittest`). **numpy 0**, 네트워크 import 0
- 기존 프로덕션 라이브 경로(Android Kotlin, `main_pool.sqlite` 릴리스)는 무변경

## 파일

| 파일 | 내용 |
|---|---|
| `band0_index.py` | `B2_drop7_rank` LUT·거리·`frames_no_band0` 인코딩, SQLite 빌더/검증/EXPLAIN 게이트, `Rank15Band0Search`(full8 기본 + `drop_band0=True` 옵트인) |
| `build_band0_index.py` | `main_pool.sqlite` **사본**에 `frames_no_band0` 컬럼 + 부분 인덱스 생성·검증 CLI (무인수 실행 exit 0) |
| `bench_band0_index.py` | 114,575행 풀 사본 대상 저장 비용·p95 조회·리콜/충돌 실측 스크립트 (명시 인수 필요, 무인수 exit 0) |
| `bench_results_host_20261230.json` | 위 실측 결과 (호스트 Linux, 기기 수치 아님) |
| `test_band0_index.py` | 단위 테스트 **31개** (무인수 실행 시 전체 실행·성공 exit 0, `python -O` 지원) |
| `fixtures/synth_band0_fixture.json` | wkhush synth 114음절 × 5발성/화자 조건 토큰 (프로젝트 자체 합성물, 95 KB) |

## 1. 계약

### 1.1 `B2_drop7_rank` LUT (32,768-entry)
- Rank15 프레임 워드(16비트): 하위 15비트 = 5슬롯×3비트 밴드 순위(강한 순), bit 15 = `non_t0_resonance`.
- `drop_band0_base(c)`: 슬롯에서 밴드 0을 전부 제거하고 남은 밴드를 **상대 순서 그대로 왼쪽 당김**·뒤는 0 패딩.
  예: `[0,1,2,3,4]` (`0x029C`) → `[1,2,3,4,0]` (`0x14E0`).
- LUT u16le 바이트 FNV-1a 64 = **`0x2957cbcb7786d105`** (`band0_index.DROP7_LUT_FNV1A64`, 모듈 로드 시 assert 가능).
  `wk_token_spec.hpp` / `band0_ab.py`와 32,768 전수 비트 일치 (테스트).
- `drop_band0(word)`: bit 15 보존 (`0x8000|c → 0x8000|LUT[c]`, `0xFFFF → 0xFFFF`). 멱등 `f(f(c))==f(c)`.
- **프레임 비용** = 밴드 1..7 각각의 (재정렬된) 슬롯 위치가 다른 개수 (없음 = 위치 5).
  LUT 출력 워드에서 바로 계산 (`DROP7_RANKPACK[c]` = `drop_band0_base(c)`의 7밴드 위치 nibble).
  `B1`(슬롯 마스킹) · `C`(0.25× 가중) · `B2s`(집합 presence)와 다른 정의임을 테스트에서 명시적으로 대조.

### 1.2 `frames_no_band0` 파생 컬럼
- `u16le`, 원본 `frames_blob`과 **같은 바이트 수**(프레임당 2B). 각 워드를 `drop_band0(word)`로 변환 (bit 15 보존).
- **`frames_blob` / `frames_sha256` 절대 불변**: 빌더는 새 컬럼만 추가하고 `frames_blob`·`frames_sha256`을 쓰지 않음.
  마이그레이션 전후 `frames_blob_digest`(id·프레임·해시 전체) 동일, `frames_sha256 = sha256(lower15(frames_blob))` 전 행 일치(불일치 0).
- 부분 인덱스 (기본):
  ```sql
  CREATE INDEX IF NOT EXISTS idx_tokens_no_band0_ko_whisper
    ON tokens(frames_no_band0) WHERE lang='ko' AND mode='whisper';
  ```
  옵트인: `idx_tokens_no_band0_ko_normal ... WHERE lang='ko' AND mode='normal'`.
- `verify_derived()`: `PRAGMA quick_check`, NULL/길이 불일치, 114,575행 전수 LUT 재계산 불일치,
  `frames_sha256` 불일치, 인덱스 목록을 반환.
- `explain_gate()`: 파생 부분 인덱스 2쿼리(정확 일치·정렬 범위)에 `USE TEMP B-TREE` **0건** +
  인덱스 사용 assert, 대조군(`ORDER BY frames_sha256`)에서는 temp B-tree가 실제로 잡히는지 확인.

### 1.3 검색 (`Rank15Band0Search`)
`Rank15CandidateSearch` 계약 그대로: coarse 8점 Hamming shortlist(라벨 k번째 컷오프, 40 초과 시 `SHORTLIST_OVERFLOW`)
→ 24점 ±4 대각2/삽입삭제1 DTW → `distance <= cutoff5` 후보 반환, 라벨 다관측은 min.

```python
import band0_index as b0
search = b0.Rank15Band0Search([(label, unpacked_codes), ...])   # 관측 (label, codes) 나열
r_full = search.query(codes)                         # 기본: 원래 8밴드 Hamming (무변경)
r_b2   = search.query(codes, drop_band0=True)        # 옵트인: B2_drop7_rank
# r_b2 = {"status": "CANDIDATE_ONLY", "candidates": [{"label","distance"}...],
#         "top_tied": True, "top1_labels": [...], "drop_band0": True}
```
- **동률 다답 전부 보존**: 후보는 `distance <= cutoff5`까지 모두 반환. 최상위 동률이면
  `top1_labels`에 동률 전부가 담김(단일답 절단 없음). top-K 경계 동률도 전부 유지.
- `status`: `CANDIDATE_ONLY` | `INVALID_SEQUENCE`(빈 배열·128 초과·중복 밴드·bit15 워드) | `EMPTY_BANK` | `SHORTLIST_OVERFLOW`.

## 2. SQLite 빌더 · 검증 실행

릴리스 원본(`main_pool.sqlite`)이 아닌 **쓰기 가능한 사본**에만 실행하세요.

```bash
python3 experiments/rank15-band0-index/build_band0_index.py \
  --db /tmp/main_pool_copy.sqlite --indexes whisper --analyze --json-out report.json
# 읽기 전용 검증만:
python3 experiments/rank15-band0-index/build_band0_index.py --db /tmp/main_pool_copy.sqlite --verify-only
# 단위 테스트 (무인수, exit 0):
python3 experiments/rank15-band0-index/test_band0_index.py
# 호스트 실측 (명시 인수):
python3 experiments/rank15-band0-index/bench_band0_index.py \
  --pool /tmp/main_pool.sqlite --out experiments/rank15-band0-index/bench_results_host_20261230.json \
  --queries 300 --recall-queries 0
```
빌더는 멱등(재실행 시 컬럼 추가 0·채움 0·인덱스 `IF NOT EXISTS`), `frames_blob_unchanged=true`,
`quick_check=ok`, `explain_gate.ok=true`일 때만 exit 0.

## 3. 테스트 커버리지 (31/31 PASS, 일반·`-O`, 약 3 s)

- LUT: 크기 32,768 · FNV-1a 64 golden `0x2957cbcb7786d105` · golden 입력쌍(#1681 계약) ·
  독립 정의(`band0_ab.py` 방식)와 32,768 전수 일치 · 멱등 전수 · bit 15 보존 전수 · 유효 코드 8P5=6,720
- 거리: golden 쌍 12개(대칭 포함, `0x029C↔0x14E5=1`, `0x71A3↔0x5E8C=7` 등) ·
  유효 코드에서 `ref_rank` 정의와 일치 · 왜곡 검증
- **B1/C/B2s 아님**: `0x41DA↔0x4BDA` 등에서 `B1(mask0)=0`, `C(0.25×,×4)=2`, **B2=4**; presence 집합은 같은데 B2=4인 쌍
- `frames_no_band0`: u16le 길이 동일 · LUT 적용값 일치 · bit 15 보존 · 원본 blob 불변 ·
  `frames_sha256 = sha256(lower15)` (bit15 워드 있어도 동일)
- SQLite: 컬럼 추가 멱등 · **`frames_blob`/`frames_sha256` 바이트 불변**(전후 digest 동일) ·
  부분 인덱스 WHERE 술어 ko+whisper 한정 · `verify_derived` 전 행 재계산 불일치 0 ·
  **EXPLAIN 게이트 temp B-tree 0**(정확·범위) + 대조군 temp B-tree 검출 · 힌트 없는 정확 조회도 부분 인덱스 선택 ·
  손상된 파생값 검출 · 스크립트 3종 무인수 exit 0 · CLI 빌드/검증 모드
- 검색: full8 결과 = 독립 레퍼런스 포트와 후보 목록 동일 · `drop_band0=True` = 독립 레퍼런스와 동일 ·
  옵트인 기본값 False(기존 경로 무변경) · **top-1 동률 다답 보존** · **top-K 경계 동률 보존** ·
  `SHORTLIST_OVERFLOW` · `INVALID_SEQUENCE`/`EMPTY_BANK` · 다관측 min ·
  **합성 114음절: whisper→voiced 교차 recall@1 14.91%→28.32% (top5 39.5%→57.5%)**, voiced→voiced 53.51%→54.39% 무회귀 ·
  **gallery 자기거리 `distance=0` 충돌 그룹 5그룹/11라벨/7쌍 동일 (새 충돌 0)** · 파생 토큰 고유성 114→114

## 4. 호스트 실측 (`bench_results_host_20261230.json`)

`main_pool.sqlite` 114,575행을 **읽기 전용 backup API로 임시 사본**에 복사해 측정
(호스트 Linux / Python 3.12.16 / SQLite 3.46.1, **실기기 수치 아님**).

### 4.1 저장 비용 (VACUUM 기준)
| 항목 | 실측 | 비고 |
|---|---:|---|
| 기준선(사본 VACUUM 후) | 100,421,632 B (95.77 MiB) | 선행 실험 기준선과 바이트 동일 |
| `frames_no_band0` 컬럼(전체 114,575행, 4,584,789프레임) | **+10,207,232 B (9.734 MiB)** | 채우기 4.4 s, 페이로드 9,169,578 B와 동일 바이트 수 |
| `idx_tokens_no_band0_ko_whisper` 부분 인덱스 (54,499행·2,185,471프레임) | **+4,984,832 B (4.754 MiB)** | 생성 1.4 s |
| **합계** | **+15,192,064 B (14.488 MiB)** | 선행 실험 +14.49 MiB와 일치, 기준선 대비 +15.1% → 115.61 MB |

### 4.2 검증
- `PRAGMA quick_check` = **ok**, `rows_derived_null=0`, `length_mismatch=0`
- 114,575행 전수 재계산 `derived_recompute_mismatch=0`, `frames_sha256_mismatch=0`
- 마이그레이션 전후 `frames_blob` digest 동일 (`ae722e8d…95c201`, `frames_blob_unchanged=true`)
- EXPLAIN 게이트: 정확 일치(자연 플래너 선택) `SEARCH … USING INDEX idx_tokens_no_band0_ko_whisper (frames_no_band0=?)`
  temp B-tree **0**; 정렬 범위(커버링) temp B-tree **0**; 대조군(`ORDER BY frames_sha256`) temp B-tree 1

### 4.3 조회 지연 (300질의, 호스트)
| 쿼리 | p50 | p95 | 비고 |
|---|---:|---:|---|
| 파생 토큰 정확 일치 (기본 2 MiB 페이지 캐시) | 1.19 ms | 2.51 ms | 300/300 히트, 랜덤 페이지 캐시 미스 포함 |
| 파생 토큰 정확 일치 (64 MiB 페이지 캐시, 워밍 후) | **0.007 ms** | **0.008 ms** | 동일 쿼리·캐시 확대 시 |
| 파생 토큰 정렬 범위 64행 (커버링, `INDEXED BY`) | 0.045 ms | 1.34 ms | |
| `frames_blob` 동등 비교 (파생 인덱스 없음, 54,499행 스캔) | 19.03 ms | 20.40 ms | 기존 경로 대조군 |

### 4.4 풀 전체 리콜 (질의 3,256개 전수 — 선행 실험과 동일 수치)
| 조건 | 변형 | recall@1 | recall@5 | top1 동률 | min_d==0 | overflow |
|---|---|---:|---:|---:|---:|---:|
| whisper→voiced (s1) | full8 | 3.09% | 11.72% | 17.33% | 0.00% | 3.59% |
| whisper→voiced (s1) | **B2_drop7_rank** | **21.28% (×6.89)** | **49.55%** | 26.48% | 0.00% | 12.10% |
| voiced→voiced gen2 wpm200 | full8 | 51.52% | 83.49% | 22.27% | 0.09% | 0.28% |
| voiced→voiced gen2 wpm200 | **B2_drop7_rank** | **63.62% (×1.23)** | **94.53%** | 23.84% | 0.09% | 2.33% |

- 동률을 다답으로 인정하면(`top1_tied_correct`) whisper→voiced가 3.57%→25.26%로 더 오릅니다 — 다답 후보 유지 필수.
- 갤러리 voiced 토큰 시그니처 고유성: A 2,934 → B2 2,934, **서로 다른 A 토큰이 같은 파생 토큰으로 붕괴(collapsed) 0**.

## 5. 정직한 한계

- **기존 프로덕션 라이브 경로 실연결 없음**: Android Kotlin(`Rank15CandidateSearch`, 로컬 DB writer)과
  `main_pool.sqlite` 릴리스 자산에는 배선하지 않았습니다. 이 PR은 독립 실행 가능한 참조 구현+테스트+실측입니다.
- **실제 사람 `voiced↔whisper` 미측정**: 모든 리콜 수치는 eSpeak-ng 합성(풀)과 wkhush 물리 합성(픽스처)입니다.
  실제 화자 페어 데이터에서 이득이 유지되는지는 후속 검증이 필요합니다.
- 풀 리콜은 선행 실험과 같은 **1관측/라벨 3,256라벨** 갤러리(기존 `Rank15CandidateSearch`의 897라벨·라벨당 최대 10관측
  구조와 다름)에서 측정했고, `SHORTLIST_OVERFLOW` 질의는 분모에서 제외(선행 실험과 동일 방식).
- 기본 2 MiB SQLite 페이지 캐시에서 파생 토큰 정확 조회 p50이 1.2 ms로 보이는 것은 랜덤 페이지 미스 때문이며,
  캐시를 키우면 0.007 ms 수준입니다. 기기(폰) 지연·메모리 예산은 미측정(호스트 수치만).
- 정렬 범위 조회는 힌트 없이는 플래너가 기존 `idx_tokens_mode` + temp B-tree를 고르므로, 게이트/벤치에서는
  `INDEXED BY idx_tokens_no_band0_ko_whisper`로 실행계획을 고정해 검증합니다(정확 일치 조회는 힌트 없이도 부분 인덱스 선택).
- 부분 인덱스는 기본 `ko`+`whisper` 하나만 생성(+4.75 MiB). `ko` `normal` 갤러리의 파생 인덱스는 `--indexes both` 옵트인이며
  추가 저장 비용 실측에 포함되지 않았습니다. `en-us` 및 노이즈 행은 파생 컬럼만 있고 인덱스 없음.
- `B2`는 "Band 0 제거 후 상대 순서 유지"라는 정의 하나의 채택이며, 다른 가중/마스킹 변형(B1·C·B2s)은 기각 근거를 테스트로만 남겼습니다.
