# Rank15 3계층 DB 조인 + `error_notebook` 오답노트 레퍼런스 모듈

`official.sqlite` / `exp_<agent>.sqlite` / `local_owner.sqlite` 3파일을 **쓰기 합병 없이**
읽기 전용 `ATTACH ... ?mode=ro`로 조인하고, 멀티답·동률을 전부 보존하며, 온디바이스
오답노트(`error_notebook`)와 자동 최적화(`EXPLAIN QUERY PLAN` temp B-tree 0 게이트,
`PRAGMA optimize` / `ANALYZE`, WAL·스냅샷 fail-closed)까지 담은 **순수 Python 표준 라이브러리 + SQLite**
레퍼런스 구현입니다. 기존 프로덕션 라이브 경로(Android Kotlin, `main_pool.sqlite` 릴리스)는
전혀 수정하지 않습니다.

- 스펙 정본: 보충 스펙 v0.2 §3·§5·§6·§7·§8 (`handoffs/🔎-유사-음토큰-배열-검색-정확도순-소팅-점검/spec-supplement-draft.md`)
- 토큰/티어 계약: PR #1681 `experiments/wk-shorthand-cpp/wk_token_spec.hpp`
  (`kTokenBaseMask=0x7FFF`, `kTokenResonanceBit=0x8000`, `Tier` 가중 3/2/1/0,
  `wk_total_hits`, `wk_promoted_verified_hits`)
- 의존성: `sqlite3`, `hashlib`, `unicodedata`, `math` 등 표준 라이브러리만 사용 (**numpy 0**, 네트워크 import 0)

## 파일

| 파일 | 내용 |
|---|---|
| `tier3_join.py` | 3계층 스키마 DDL, 토큰/티어 헬퍼, `Tier3Reader`(ro ATTACH 조인·스냅샷·EXPLAIN 게이트), 승격 헬퍼, v1 풀 → official v2 빌더, 로컬 유지보수 |
| `error_notebook.py` | append-only 오답노트, 한글 초/중/종성·편집거리 `error_type` 분류, `local_hits` 적중 원장(재생 무시), `local_observations`, 우선순위 큐 |
| `test_tier3_join.py` | 단위 테스트 **46개** (인수 없이 실행 시 전체 실행·성공 시 exit 0) |
| `bench_tier3_join.py` | 114,575행 `main_pool.sqlite` 읽기 전용 사본 대상 호스트 p95 실측 (명시 인수 필요, 무인수는 usage 후 exit 0) |
| `bench_results_host_20261230.json` | 위 실측 결과 (호스트 Linux, warm cache, 기기 수치 아님) |

## 1. 3계층 스키마 & 격리

```
official.sqlite       읽기 전용 정본 (release 빌드 시에만 기록, 런타임 read-only+query_only)
exp_<agent>.sqlite    실험 샌드박스: CHECK(verified_hits = 0) + INSERT/UPDATE 트리거, 통째 폐기·교체
local_owner.sqlite    온디바이스 전용: WAL, busy_timeout=250, wal_autocheckpoint=1000, 외부 전송 0
```

공통 `tokens` 컬럼: 기존 v1 컬럼 핵심 + `pair_sha256`, `row_kind`(`confirmed-pair` |
`legacy-observation`), `rate_bucket`, `answer_nfc`, `resonance_mask`(bit 15 플래그 별도 노출),
`verified_hits`.

- **official**: `confirmed_exact_search(lang,mode,frames_sha256,verified_hits DESC,pair_sha256) WHERE row_kind='confirmed-pair'`
  (#1678 설계 이식), `official_exact_answers(lang,mode,frames_sha256,frames_blob,label_cp,id)`,
  `official_token_norm(lang,mode,rate_bucket,frames_sha256)`. `DELETE` 및 신원 컬럼 `UPDATE` 금지 트리거.
- **exp_<agent>**: `exp_exact_answers`, `exp_confirmed_exact_search(WHERE row_kind='confirmed-pair')`.
  파일명은 `^exp_[a-z0-9_]+\.sqlite$` 화이트리스트 + 선택적 화이트리스트 디렉터리(`exp_root`).
  누락·손상·스키마 불일치(또는 CHECK(0) 없는 파일)는 `exp_unavailable`로 격리하고 official/local은 계속 서비스.
  official 누락·해시 불일치(`official_sha256` 핀)·quick_check 실패는 전체 실패.
- **local_owner (v3, `PRAGMA user_version=3`)**:
  - `local_hits(evidence_key UNIQUE, lang, mode, frames_sha256, answer, evidence_kind IN ('owner_correction','verified_receipt'), created_at)`
    append-only. 같은 `evidence_key` 재생은 0 증가, 새 독립 증거만 +1. ASR 예측/오답노트는 호출 불가(타입·CHECK 거부).
  - `local_observations(source IN ('phone_local_capture','on_device_asr'), asr_answer, ... verified_hits CHECK(=0))`
  - `error_notebook` append-only(트리거로 UPDATE/DELETE 차단): `frames_sha256`, `codes`, `predicted_label`,
    `corrected_label`(NULL=미해결), `error_type`, `predicted_source`, `label_source`, `mode`, `rate_bucket`,
    `lang`, `evidence_key UNIQUE`, `created_at`, `resolved`, `jamo_diff`.
    뷰 `error_pattern_stats` / `error_pattern_priority`(반복 오답 count·last_seen_at·severity).
  - `local_rank15_observation`(기존 v2 호환) + `local_rank15_maintenance`(optimize/analyze 기록)
  - 인덱스: `idx_local_join_cover`(라벨별 top-20 커버링 부분 인덱스 → 기존 `USE TEMP B-TREE FOR ORDER BY` 제거),
    `idx_local_token_lookup`, `idx_local_capture_recent`, `idx_error_pattern`, `idx_error_recent`,
    `idx_error_lang_mode`, `idx_local_observations_sha`, `idx_local_observations_scan`, `idx_local_hits_agg`.

## 2. 읽기 전용 조인 · 정렬 계약

- 단일 `:memory:` 연결에 세 DB를 `file:<path>?mode=ro` URI로 `ATTACH`, `PRAGMA query_only=1`.
- `read_snapshot()`: attached DB별 `schema_version`/`data_version` 캡처 → `BEGIN` … `ROLLBACK` →
  재확인. 달라지면 결과 폐기 후 **1회 재시도**, 다시 달라지면 `SnapshotChangedError` (fail-closed).
- exact 조회는 official에서 `row_kind` 필터 없이 **모든 행**(confirmed-pair + legacy-observation)을 읽고,
  exp 각 샌드박스, local_corrected(`error_notebook` corrected + `local_hits` 원장), local_asr
  (`local_observations` ASR 답)을 합칩니다. `frames_blob` 바이트 재확인(해시만 일치·바이트 불일치는 0행).
- **`frames_sha256` = 하위 15비트(& 0x7FFF) u16le 바이트의 sha256**. bit 15(울림차)는
  `resonance_flags()`/`resonance_mask`로 별도 노출 → 기존 풀 해시와 100% 호환(114,575행 전수 `hash_mismatch=0`).
- 답마다 `(tier, answer)` 행을 유지(다른 답은 절대 합병/덮어쓰기 없음).
- **`total_hits = wk_total_hits(official.verified_hits, local_owner.verified_hits)`**
  (= `COALESCE(official,0)+COALESCE(local,0)` 형태, exp_* 는 인자 자체가 아님·항상 0).
- 정렬: `accuracy_key ASC → tier_weight DESC → total_hits DESC → tie_key ASC`
  - `tier_weight`: OfficialVerified=3, LocalCorrected=2, LocalAsr=1, ExpSandbox=0 (#1681).
    정렬 전용이며 후보를 제거하지 않음.
  - `accuracy_key`: exact 0.0, approx `quantize_accuracy(distance_norm, 1e-9)`;
    `distance_norm = distance / 48` (legacy sampled24 + ±4 band `dtw24`, `Rank15CandidateSearch.kt` 파리티).
  - `tie_key = (tier_tag, label_cp, pair_sha256, row_id)`, `label_cp` 없으면 `0x110000`.
- `rank_candidates()`: top-K는 **서로 다른 답 K개** 기준(label-diverse), K번째 답과 같은
  `accuracy_key`인 경계 동률은 전부 포함. 같은 답의 다른 tier 행도 보존. `top_tied`·`tie_group_id`·`additional_count` 반환.
- 반환 필드: `answer, tier, tier_weight, evidence_class(verified_pair|legacy_observation|on_device_candidate|error_notebook_corrected),
  accuracy_key, distance, distance_norm, verified_hits, total_hits, tie_key, tie_group_id, top_tied, source_db, pair_sha256, label_cp, row_id, row_count, frames_sha256`.
- `search_exact(lang, mode, frames_blob, top_k=5)`, `search_approx(lang, mode, frames_blob, top_k=5)`.
  잘못된 시퀀스(빈 배열, 128 초과, 중복 밴드 코드)는 `status='invalid_sequence'`, 0행.

## 3. 릴리스 승격 헬퍼 (`exp_*` → `official`)

- `promote_to_official(exp_path, official_path)` / `promote_rows(official_path, rows, source_tier)`:
  - `wk_promoted_verified_hits`: ExpSandbox / LocalAsr 는 기존 적중값이 무엇이든 **0 불변**,
    OfficialVerified / LocalCorrected 만 기존값 유지. 0이면 `legacy-observation`, >0이면 `confirmed-pair`.
  - `pair_sha256` 기준 중복 제거(기존 official 행 우선, legacy 행 update/delete 없음), 다른 답은 각각 승격(멀티답 보존).
  - 승격 후 `VACUUM` + `ANALYZE` + EXPLAIN 게이트(전 쿼리 temp B-tree 0) + `PRAGMA integrity_check=ok`,
    승격 전후 official 파일 SHA 기록.
- `build_official_from_pool(pool_v1, official_out)`: 기존 rank15-pool-v1 `main_pool.sqlite`를 official v2로
  오프라인 변환(원 `sha256` 관찰 키 보존, 하위 15비트 해시 재계산·대조, 전 행 legacy·verified_hits 0, 인덱스 후 ANALYZE).

## 4. 자동 최적화 & EXPLAIN 회귀 게이트

- 핫 쿼리 15~16종(exact 각 arm, #1678 confirmed partial, rate-bucket norm, label top-20,
  token lookup, capture recent, local_hits GROUP BY, error pattern group/뷰/최근, observations scan, exp arm)을
  설계 인덱스에 `INDEXED BY`로 고정 → SQLite 버전·테이블 크기와 무관하게 동일한 실행계획.
- `Tier3Reader.explain_gate()`: 각 쿼리 `EXPLAIN QUERY PLAN`에 **`USE TEMP B-TREE` 0건** + 의도 인덱스 사용을
  assert. 실패 시 `ExplainGateError`. (대조군: 인덱스 없는 `ORDER BY`는 실제로 `USE TEMP B-TREE`를 내는 것을 테스트에서 확인)
- `maintenance_local(conn, now=...)`: `sqlite_stat1` 없음 / 행수 변화 ≥20% 또는 ≥10,000 /
  7일 경과 중 하나면 `ANALYZE`, 항상 `PRAGMA analysis_limit=400; PRAGMA optimize`, `local_rank15_maintenance` 기록.
- `maintenance_exp(conn)`: `analysis_limit=400` + `PRAGMA optimize`.
- local writer: WAL, `synchronous=NORMAL`, `busy_timeout=250`, `wal_autocheckpoint=1000`.

## 5. 오답노트 규약 (`error_notebook.py`)

- `append_error(...)`: predicted≠corrected → 새 행 insert(같은 `evidence_key` 동일 내용 재생 0, 다른 내용은
  `EvidenceConflictError`). 미해결(predicted만) 행도 저장하되 통계 뷰(`error_pattern_stats`/`error_pattern_priority`)는
  `corrected_label IS NOT NULL`만 집계.
- `classify_error_type`: 한글 단일 음절 초/중/종성 분해 — 종성차 `coda`, 중성차 `vowel`,
  초성 된소리/예사소리 쌍 `tense_lax`, 그 외 초성차 `initial`; 다문자/영문은 편집거리 `insertion`/`deletion`/`other`.
  예: 쓸→슬 `tense_lax`, 섬→썸 `tense_lax`, 푀→풰 `vowel`, 가→간 `coda`.
- `rank_error_targets`: `priority = log(1+count) × recency(반감기 7일) × severity(error_type) × (1 - D_norm)`.
- E4: `error_notebook`·ASR 관측은 `verified_hits`를 절대 올리지 않음(0 고정). `record_local_hit`은
  `owner_correction`/`verified_receipt`만 허용, `evidence_key` 유일.

## 6. 실행 & 검증

```bash
# 단위 테스트 (인수 없이 전체 실행)
python3 experiments/rank15-tier3-join/test_tier3_join.py          # 46 tests OK
python3 -O experiments/rank15-tier3-join/test_tier3_join.py       # 46 tests OK (-O)

# 무인수 스크립트 안전 (CI Script Self-Test): 모두 usage 출력 후 exit 0
python3 experiments/rank15-tier3-join/tier3_join.py
python3 experiments/rank15-tier3-join/error_notebook.py
python3 experiments/rank15-tier3-join/bench_tier3_join.py

# 호스트 p95 실측 (읽기 전용 풀 사본)
python3 experiments/rank15-tier3-join/bench_tier3_join.py \
  --pool <main_pool.sqlite> --out bench_results.json --queries 200 --local-rows 20000 --exp-rows 5000
```

### 테스트 커버리지 요약 (46/46 PASS, 일반·-O)

- `쇰/쉠/쐼/쒬` 멀티답 비은폐: legacy 4답 → 4행 반환, 쇰 1hit 확정 → 4행(쇰 먼저), 쇰2·쉠1 → `[쇰,쉠,쐼,쒬]` 전부 반환 (#1678 은폐 버그 0건)
- `total_hits`: official 2 + local 1 = 3, exp 답은 0 추가(exp_* 합산 제외)
- `exp_*` `CHECK(verified_hits=0)` + 트리거, 화이트리스트/디렉터리, 손상·누락·스키마 불일치 격리
- `error_notebook`: 반복 2회 → 행 2·count 2, 같은 `evidence_key` 재생 0, 예측 변경 시 새 행, append-only 트리거,
  자동 `verified_hits` 증가 0, ASR 예측의 hit 기록 거부
- 정렬 계약: accuracy_key 우선(0.1/0hit < 0.2/5hit), tier_weight 3/2/1/0, total_hits DESC, tie_key 결정론,
  top-K 경계 동률 포함, label-diverse K, quantize 1e-12 동률
- EXPLAIN 게이트: hot query 16종 temp B-tree 0·의도 인덱스 사용, 대조군 temp B-tree 검출, ANALYZE 통계 후에도 통과
- label top-20: 커버링 부분 인덱스 결과 == 기존 정렬 기대값 20행 일치, v2 스키마에서는 temp B-tree 발생 재현(개선 확인)
- 스냅샷: 쓰기 중 `data_version` 변경 감지 → 1회 재시도, 반복 변경 시 fail-closed, WAL 커밋 가시성
- 승격: exp 4답 중 공식 중복 1건 제거·신규 3건, 전부 `verified_hits=0`, 재승격 0건, VACUUM/ANALYZE/integrity/EXPLAIN 통과,
  LocalCorrected(7) 유지 / LocalAsr(99)→0 / ExpSandbox(42)→0
- `build_official_from_pool`: 원 sha256 보존, 하위 15비트 해시 일치, legacy 다답 4행 조회
- 무인수 스크립트 3종 exit 0, 네트워크 import 0

### 호스트 실측 (`bench_results_host_20261230.json`)

`main_pool.sqlite` 114,575행의 **읽기 전용 사본**으로 official v2를 빌드(5.1s, `hash_mismatch=0`,
`integrity_check=ok`)하고 local_owner(관측 6,667·오답노트 13,333·라벨행 5,000) + exp(5,000행)을 합성해 측정.
호스트 Linux/Python 3.12/SQLite 3.46.1, warm cache, **실기기 수치 아님**.

| 항목 | p50 | p95 | 비고 |
|---|---|---|---|
| cold open + 3-DB ATTACH (+quick_check) | — | 53.95 ms | 100MB official 포함, 1회 |
| exact 3계층 조인 (200질의, 평균 4.46행) | 0.156 ms | 0.217 ms | budget 기기 1.5ms 목표(미실측) |
| label top-20 커버링 인덱스 (200질의) | 0.009 ms | 0.014 ms | v2는 temp B-tree |
| local_hits 토큰 집계 (100질의) | 0.003 ms | 0.003 ms | |
| error pattern 집계 뷰 (13,333행, 50회) | 10.22 ms | 11.05 ms | 백그라운드 타겟팅용 집계, 요청 경로 아님 |
| EXPLAIN 게이트 16쿼리 | temp B-tree **0건** | | |

## 7. 정직한 한계

- **기존 프로덕션 라이브 경로 실연결 없음**: Android Kotlin(`Rank15LocalCandidateSchema`/`Rank15LocalDb`/
  `Rank15LocalCandidateWriter`, `OfflineDictationPipeline`)에는 아직 배선하지 않았습니다. 이 PR은 독립 실행 가능한
  참조 모듈+테스트이며, 실기기 마이그레이션(v2→v3 writer)·ASR 답 전달 배선·UI 노출은 후속 PR입니다.
- v2 로컬 DB의 `local_rank15_observation`은 스키마 호환용으로만 포함(기존 Android 지문 검증 로직 무변경).
- 실기기 지연·메모리·cold ATTACH 예산은 **미측정**(호스트 수치만 있음). `error_pattern_stats` 집계는
  노트북 행 수에 선형(13k행에서 p95 11ms)이므로 백그라운드 유지보수/타겟팅 큐 용도로만 사용 권장.
- 정밀 근사 검색은 legacy `sampled24 + dtw24`(±4 밴드)만 구현(#1681/#1678 리콜 게이트·정책엔진 `Rank15PolicySearch`
  cascade 연동·변속 버킷 인덱스는 범위 밖). approx 후보는 `lang/mode` 전체 행을 대상으로 하므로 대규모 풀에서는
  별도 후보 인덱스가 필요합니다.
- `explain_gate`는 hot 쿼리를 `INDEXED BY`로 고정해 플랜을 결정론적으로 검증합니다. 스키마/인덱스 변경 시
  이 고정이 fail-closed 신호가 됩니다.
- 오답노트 라벨은 로컬 DB에만 있으며 외부 전송 함수는 존재하지 않습니다(네트워크 import 자체가 없음).
