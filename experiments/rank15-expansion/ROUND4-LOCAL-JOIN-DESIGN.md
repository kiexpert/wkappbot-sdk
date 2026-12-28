# Rank15 4차 — 공용(Public) + 로컬 수집(Local) 조인 아키텍처 설계 및 검증 프로토타입

작성: 2026-12-28 KST · 범위: `kiexpert/wkappbot-sdk` `experiments/rank15-expansion/` (PR은 `exp/rank15-round3-20261228` 위 스택, 프로덕션 Kotlin 코드 무변경)
관련 산출물: `round4-local-join-schema.sql`(제안 DDL), `rank15_round4.py`의 `part-local`(파이썬 참조 구현·프로토타입), `round4-metrics.json`의 `round4-partLocal.json` 파트.

> **한 줄 요약**: 공용 자산(`WK15CAN2`/`WK15OBS1`/`WK15OBS2`/`public-word-review-v1.sqlite`)은 읽기 전용 SHA 고정 그대로 두고, 기기 내부 전용 `local_rank15_observation`(+`local_label_stats`) 오버레이를 새로 정의해 `(label_cp, mode, rate_bucket)` 키로 조인하는 구조를 완성했다. **모드(normal/whisper)는 모든 키·조회·스코어에서 완전 분리**하고, 점수는 `min` / **베이지안 수축** `(k0·s_pub + n·s_loc)/(k0+n)` / **로컬 우선 가중 softmin** `-τ log((k0 e^{-s_pub/τ} + Σ e^{-s_loc_i/τ})/(k0+n))`로 결합하며, 동음이의(쇠/쉐/쐬/쒜 등)는 **로컬 빈도·교정 이력 prior로 동점(tie)만** 깬다. 데이터 누수 0인 합성 시뮬레이션(로컬=1.5x·2x, 테스트=3x·4x 분리)에서 로컬 관측 0→1→2건에 따라 top-1 strict **62.17→62.72→72.02%**, equiv **68.78→69.85→80.02%** (베이즈 k=1은 strict 72.24 / equiv 80.08%), 동음이의 tie-break는 다중 클래스 질의 strict 0→38.74%(선호 철자 기준 77.78%)를 달성했다. 지연은 L0 7.80 → L1 15.48 → L2 22.12 ms/q(호스트 numpy/python, 96 라벨 고정 shortlist의 전체 정밀 DTW 기준; 캐스케이드로 축소 가능).

---

## 1. 기존 스키마 감사 (실제 코드·자산에서 확인)

### 1.1 공용(Public) 자산 — 모두 읽기 전용·SHA 고정, 수정 금지

| 자산 | 포맷·키·컬럼 | 생명주기·경계 | 근거 파일 |
|---|---|---|---|
| `rank15-public-syllables-v2.bin` (**WK15CAN2**) | magic 8s `WK15CAN2`; `heading` u16 labels=619, u16 obs=4770; 행 `<HHBBBB` = canonical_id(0 또는 634..897), spelling(codepoint u16), mode u8(0/1), rate u8(0..4), code_count u8(1..128), source u8(1..3); 이어 code_count×u16 rank15 코드. 15비트 = 3비트 밴드 인덱스 5개(MSB 최상위 밴드). SHA256 `ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff`, 299,504B | 앱 자산, 한 번 파싱해 불변 리뷰 뱅크로만 사용. `MAX_LABELS=897`·라벨당 최대 10관측 하드 제한, 결과는 후보 전용(자동 수락 없음) | `android-appbot/app/src/main/java/.../ui/Rank15PublicCandidateBundle.kt`, `Rank15CandidateSearch.kt` |
| `rank15-observations-v1.bin` (**WK15OBS1**) | magic 8s `WK15OBS1`; u16 objects=894, u16 rows=962; 객체: u8 n + n×u16 코드; 행 `<IHHHBBBBdd` = ordinal u32(1..), codepoint u16, canonical_id u16, object_index u16, source u8(항상 0), role u8(REFERENCE/GALLERY/CALIBRATION/HELDOUT/DIAGNOSTIC/SEQUENCE), mode u8(0/1), status u8(OUTCOME), requested_rate f64, observed_rate f64, + 32B pcm_sha256. 399 라벨, role 분포 798/0/34/102/0/28, code object 894, exact review key 752 | 합성 전용 리뷰 아카이브. 캡처·인식·자동수락 없음. `reviewExact()`만 동일 코드 시퀀스의 정확한 라벨 후보(동음이의)를 반환. SHA256 `a9c7ceaa…803f`, 117,034B | `Rank15ObservationArchive.kt`, `Rank15ObservationAssets.kt`, `rank15-observations-v1.json` |
| `rank15-observations-exp-v2.bin` (**WK15OBS2**, 4차 실험 DB) | magic 8s `WK15OBS2`; u16 objects=25,070, u16 rows=26,370; 행 `<IHHHBBBBdd` = ordinal, codepoint, canonical_id(신규 0), object_index, mode u8, rate_index u8(0..4), outcome u8=0, reserved=0, requested_rate f64, observed_rate f64, + 32B pcm_sha256. 2,637 신규 라벨 × 2모드 × 5속도 × 10관측(합산 3,256 라벨/31,140관측) | 1~4차 실험 전용, 프로덕션 자산 아님. 원음·사람 데이터 0건 | `rank15_core.py` `parse_exp_bin`, `rank15-observations-exp-v2.json` |
| `public-word-review-v1.sqlite.gz` (해제 후 `public-word-review-v1.sqlite`) | SQLite `PRAGMA user_version=1`; gzip SHA `1d3f1e8b…6d37` → raw SHA `42538c98fe7e70a29bdaee5b7f403b8f3913ee81d551b07f341e97ba64322923`, 7,159,808B. 테이블: `metadata(key PK,value)` 16행; `slice(id PK,status,strict_known,strict_correct,accept_correct,unknown_false_accept,source_report_sha,scope,auto_accept=0)` 3행(coda21/liaison12/trend16); `label(id PK,text UNIQUE,language,slice_id,canonical_user_label=0)` 49행; `source(id PK,checkpoint_sha256,report_sha256,reference_json_sha256,reference_count)` 3행; `reference(id PK,label_id,source_id,variant_mode,voice,config,speed,pitch,rate,pcm_sha256,rank_version,rank_sha256,rise_version,rise_sha256,spectral_version,spectral_sha256,variant_role,confidence_state,human_confirmed=0,auto_accept=0)` 1,352행; `feature_object(version,sha256,bytes, PK(version,sha256))` 3,770행(버전별 `rank15-original-source-a970dc7e` 2..256B / `band-onset-pooled24x8-source-e78b33fd` 192B / `spectral-landmark-324-f64-v1` 2592B); `normalizer(id PK,feature_version,dimension=324,mean_le_f64,scale_le_f64,mean_sha256,scale_sha256,training_rows=690,scope)` 1행; `ambiguity_group(group_id,label_id,evidence_type='NORMATIVE_PHONETIC_DIAGNOSTIC_ONLY',auto_mapping=0)` 19행. 뷰 `approved_trend16_review` 96행, `experimental_word_review` 1,352행 | AAPT2가 `.gz`를 풀어 APK에 raw SQLite로 넣고, `PublicWordReviewAsset.openForExplicitReview()`가 압축/raw SHA·크기·`user_version=1`·`auto_accept=0`·`human_confirmed=0`·참조 수를 검증한 뒤 **임시 파일로 복사해 `OPEN_READONLY`**로만 연다. `ambiguity_group`은 자동 매핑 금지(`auto_mapping=0`), 기본 인식 경로 호출자 없음 | `PublicWordReviewAsset.kt`, `experiments/pronunciation-word-review/README.md`, `export_bundle.py` |

- 공용 자산의 개인정보 경계: `raw_audio_rows=0`, `human_confirmed=0`, `holdout_rows=0`, `canonical_user_data_rows=0`, `canonical_user_label=0`, `auto_accept=0` — 전부 "공개 합성 리뷰 후보"이며 사용자 데이터가 아니다. `pcm_sha256`도 합성 PCM 다이제스트만 남기고 원음은 저장하지 않는다.

### 1.2 로컬(Local) 저장·교정 — 현재 실제 구현

| 저장소 | 스키마·키 | 생명주기 | 개인정보 경계 |
|---|---|---|---|
| `dictation-transcript-v1.db` (`PrivateDictationArchive.java`, `DictationArchiveSql.java`) | 앱 `getNoBackupFilesDir()` 내부, WAL. 테이블 하나: `transcript_final(session_key TEXT NOT NULL, sentence_seq INTEGER NOT NULL CHECK>=0, spoken_at INTEGER NOT NULL CHECK>=0, original_text TEXT NOT NULL CHECK(1..4000), eligible INTEGER CHECK IN (0,1), edit_text TEXT NULL CHECK(1..4000), revision INTEGER NOT NULL DEFAULT 0 CHECK>=0, PRIMARY KEY(session_key, sentence_seq))`. 인덱스 `transcript_final_order(spoken_at DESC, session_key, sentence_seq DESC)`, 부분 인덱스 `transcript_final_ime_order(...) WHERE eligible=1 OR edit_text IS NOT NULL` | `appendFinal(session,seq,time,original,eligible)` = `INSERT ... WHERE NOT EXISTS`(불변 append); `saveEdit(... revision)` = `UPDATE edit_text=?, revision=revision+1 ... WHERE revision=?`(낙관적 동시성); `approveReviewed(...)` = 검토 승인(`eligible=1, revision+1`); `deleteSession(session)`; `copyForLocalGit` = WAL 확인 후 `VACUUM INTO` 스테이징 스냅샷(읽기 전용으로 다시 열어 로컬 git 저장); `statusCounts`는 최근 9건 기준의 **유계 집계만** 반환(텍스트·ID·시각 없음); `REVIEW_AGGREGATE`/`REVIEW_ALTERNATIVES`는 세션당 1표·충돌을 분모에 포함해 검토 후보 top-3만 계산 | 원음·오디오 BLOB·메시지 필드 없음(final text만). 앱 내부 `noBackupFilesDir`, 앱 밖 전송 코드 없음. 삭제는 세션 단위. 로컬 git 스냅샷도 앱-private `.dictation-stage-*` 스테이징을 거친다 |
| `WhisperReviewStore.kt` | RAM 전용 `View` 행(키 `DeferredRecognitionQueue.Key` = session/sequence/spokenAt), 9행 상한, 디스크·아카이브 쓰기 API 없음 | 캡처 종료·권한 해제·명시 clear 시 소멸. `retryText`도 임시 검토용 | 원문 사본·PCM·디스크 저장 없음 |
| **없음** | 기기 내부에 "음절별 rank15 음향 관측 + 모드 + 속도"를 쌓는 저장소는 아직 없다. transcript는 문장 텍스트/교정만 보관한다 | — | → 본 라운드에서 **로컬 오버레이 스키마**를 제안(프로토타입만, 앱 미배선) |

**감사 결론**: 공용 갤러리(WK15CAN2/WK15OBS1/OBS2/public-word-review)와 로컬 transcript는 이미 서로 다른 경계(읽기 전용 자산 vs 앱-private WAL DB)에 있고, 조인에 필요한 공통 키는 **음절 codepoint(`label_cp` / `spelling` / `codepoint`)**, **mode(normal=0 / whisper=1)**, **rate bucket(1/1.5/2/3/4)**, **rank15 코드 시퀀스**다. 로컬 쪽에는 아직 음향 관측 테이블이 없으므로, 사용자 교정·확정 이력에서 파생한 관측만 담는 새 로컬 전용 테이블을 둔다(원문 미저장).

---

## 2. 제안 스키마 (기기 내부 전용)

DDL 전문: `experiments/rank15-expansion/round4-local-join-schema.sql`.

### 2.1 `local_rank15_observation` (로컬 음향 관측)

| 컬럼 | 의미·제약 | 비고 |
|---|---|---|
| `obs_id INTEGER PK AUTOINCREMENT` | 로컬 행 ID | |
| `label_cp INTEGER CHECK 44032..55203` | 한글 음절 코드포인트 = 라벨 조인 키 | 공용 `spelling`/`codepoint`와 동일 값 |
| `mode INTEGER CHECK IN (0,1)` | 0=normal, 1=whisper | **모드 교차 금지** (모든 키·조회에 포함) |
| `rate_bucket TEXT CHECK IN ('1','1.5','2','3','4')` | 관측 속도 버킷 | 공용 `RATES`와 동일 vocabulary |
| `codes_hash BLOB(32)` | 정규 u16le 코드 시퀀스 SHA-256 | 중복 관측 병합 키 |
| `codes BLOB CHECK 2..256 even` | rank15 u16le 코드 시퀀스(≤128코드) | 원음 PCM 없음; 코드만 |
| `source TEXT DEFAULT 'local' CHECK='local'` | 출처 구분(공용은 뷰에서 'public') | |
| `confidence REAL CHECK 0..1 DEFAULT 1` | 관측 신뢰도(교정 확인=1.0, 추정=낮게) | 가중치 n_eff에 사용 |
| `obs_count INTEGER CHECK>=1 DEFAULT 1` | 동일 (label,mode,rate,codes_hash) 반복 관측 수 | |
| `session_key TEXT NULL` | 로컬 transcript의 `session_key`와 연결(불투명) | 세션 삭제 시 연쇄 삭제용 |
| `confirmed INTEGER CHECK IN (0,1)` | 소유자 교정·확정 여부 | tie-break prior 근거 |
| `created_at`, `updated_at INTEGER` | epoch ms | 오래된 관측 감쇠·정렬 |

- 유니크 키 `(label_cp, mode, rate_bucket, codes_hash)`; 조회 인덱스 `(mode, label_cp, rate_bucket)`.
- **금지 컬럼**(프로토타입에서 스키마 검사): `text`, `pcm`, `audio`, `raw` 류 컬럼 0개.

### 2.2 `local_label_stats` (로컬 빈도·교정 prior)

`(label_cp, mode) PK`, `confirmed_count`, `seen_count`, `last_confirmed_at`, `updated_at` — 동음이의 tie-break 전용. 원문·세션 내용 없음. `transcript_final`의 `original_text`/`edit_text`가 음절 단위로 사용자 확정될 때만(교정 저장·승인) 카운트를 올리고, 세션 삭제·초기화 시 재계산/삭제.

### 2.3 공용 + 로컬 조인 뷰

```sql
CREATE VIEW v_rank15_gallery_join AS
  SELECT source, label_cp, mode, rate_bucket, codes_hash, codes,
         1.0 AS confidence, 1 AS obs_count, 0 AS updated_at
    FROM public_rank15_gallery
  UNION ALL
  SELECT source, label_cp, mode, rate_bucket, codes_hash, codes,
         confidence, obs_count, updated_at
    FROM local_rank15_observation WHERE obs_count >= 1;
```

- 조인 키: `label_cp`(음절), `mode`(normal/whisper 분리), `rate_bucket`, `source`(public|local), `confidence`/`obs_count`, `updated_at`.
- 공용 조회는 항상 `WHERE mode = :mode`로 필터하고, 조인 뷰도 `mode`를 포함해 같은 `label_cp`라도 모드가 다르면 절대 매칭하지 않는다(프로토타입 교차모드 매칭 0 확인).
- 공용 원본은 복사·수정하지 않고 읽기 전용으로 붙이며(별도 연결/ATTACH 또는 앱 내 파싱), 로컬 DB 삭제만으로 공용 단독 동작으로 복귀한다.

---

## 3. 점수 결합 규칙

라벨 `l`, 모드 `m`, 질의 `q`에 대해:

1. **공용 점수** `s_pub(l)`: 공용 템플릿들(속도 1, 필요 시 다속도)에 대한 DTW 점수의 `min` 또는 `softmin_τ`.
2. **로컬 점수** `s_loc(l)`: `local_rank15_observation`의 같은 `(l, m)` 로컬 관측 템플릿 점수 `s_1..s_n`의 `min`(또는 softmin). 로컬 관측 0건이면 미정의.
3. 결합(로컬 관측 수 `n = Σ obs_count·confidence`, 0이면 공용 100%):
   - **min(로컬 우선 하드)**: `s_join = min(s_pub, s_loc)` (n≥1), n=0이면 `s_pub`.
   - **베이지안 수축**: `s_join = (k0·s_pub + n·s_loc)/(k0 + n)`. `k0`는 공용 사전 의사관측 수(사전분포). n=0 → `s_pub`, n↑ → 로컬 비중 `n/(k0+n)`↑. 프로토타입 `k0∈{1,2,4}`.
   - **로컬 우선 가중 softmin**:
     `s_join = -τ·log( (k0·exp(-s_pub/τ) + Σ_i exp(-s_loc_i/τ)) / (k0 + n) )`
     (로컬 관측마다 가중 1, 공용 사전 가중 k0; n=0이면 `s_pub`. τ는 점수 스케일 의존; 프로토타입 τ∈{4,8,16,32,64,128}).
4. **동음이의 tie-break(동점에만 적용)**: 점수 순 오름차순, **동점 버킷(허용오차 1e-6)** 안에서만 로컬 prior 내림차순 → 최근 교정 시각 내림차순 → 라벨 코드포인트 오름차순으로 정렬.
   - prior: `log((confirmed_count + α)/(seen_total + α·V))` (Dirichlet 평활) 또는 단순 `confirmed_count`; 프로토타입은 다중 라벨 동등부류(쇠/쉐/쐬/쒜 등)마다 선호 철자 1개에 prior=1, 나머지 0인 **사용자 교정 이력 시뮬레이션**으로 검증.
   - 비동점 구간의 점수 순서는 절대 바꾸지 않는다(동음이의 외 오답 유도 방지).
5. **모드 분리 원칙**: 동일 `label_cp`라도 `normal`(0)과 `whisper`(1)의 템플릿·점수·prior는 서로 섞지 않는다. 모드 판별은 상위 단계에서 이미 분리되어 들어온다(이 라운드에서 모드 오분류는 다루지 않음).

---

## 4. 생명주기·마이그레이션·롤백·프라이버시 규칙

- **스키마 버전**: `PRAGMA user_version = 1` (초기 DDL). 모든 변경은 `user_version`을 1씩 올리는 **추가(additive) 마이그레이션**만, 단일 트랜잭션. 예: v1→v2에서 컬럼 추가/인덱스 생성; 기존 행 보존.
- **마이그레이션 전 백업**: `VACUUM INTO` 또는 안전한 파일 복사로 스냅샷 생성(앱-private, 임시). 실패 시 원본 유지·재시도 없음; 성공 시에만 `user_version` 갱신.
- **롤백**: (a) 마이그레이션 실패 시 스냅샷 복원, (b) 로컬 오버레이 초기화는 `local_rank15_observation`·`local_label_stats` DELETE만으로 공용 단독 동작 복귀(공용 자산 무변경). 프로토타입에서 `BEGIN…INSERT…ROLLBACK` 시 행 수 보존, DELETE 후 조인 행 수 = 공용 행 수 확인.
- **보존·상한**: `(label_cp, mode)`당 로컬 관측 상한(예: 20건, rate bucket별 상한 포함), `updated_at` 기준 감쇠·LRU 정리; `obs_count`/`confidence`로 반복 관측 압축; 상한 도달 시 신규 관측은 낮은 confidence부터 대체.
- **삭제**: `transcript_final.deleteSession(session_key)` 시 같은 `session_key`의 `local_rank15_observation` 행 삭제·`local_label_stats` 재계산. 사용자가 "로컬 학습 초기화"를 누르면 로컬 두 테이블만 비운다. `session_key`가 NULL인 익명 집계 관측은 초기화·상한 정리로만 삭제.
- **프라이버시 경계**:
  - 로컬 오버레이는 **기기 내부 전용**(app-private `noBackupFilesDir`, WAL). 커밋·업로드·클라우드 동기화·로그 전송 0. `DictationLocalGit` 스냅샷에도 넣지 않는다(대상 파일을 `dictation-transcript-v1.db`로 한정 유지).
  - 원음 PCM·원문 텍스트·화자 ID 저장 없음: 라벨 코드포인트, 모드, 속도 버킷, rank15 코드 시퀀스(짧은 최대 256B), 해시, 카운트·시각만. 코드 시퀀스 자체도 개인 준-지문이므로 기기 밖 반출 금지.
  - 상태 조회는 유계 집계(건수·버전)만; 자동 수락 없음(candidate-only). 공용 자산 SHA/크기 불변(원본 `ab14ad06…a1ff`, `42538c98…2923`), 앱 코드·프로덕션 자산 무변경.
- **프로토타입 검증(`part-local` 내 `_sqlite_schema_prototype`)**: 인메모리 SQLite에 제안 DDL·뷰 생성 → 공용 80행(40라벨×2모드) + 로컬 10행 삽입 → 조인 90행, `mode=1` 로컬 0행, 모드 교차 매칭 0, 금지 컬럼 0, 트랜잭션 롤백 후 행 수 보존, 로컬 DELETE 후 조인 = 공용 80행, `user_version=1` — **전부 통과(`ok=true`)**.

---

## 5. Kotlin 인터페이스 명세 (JDK 없어 컴파일 검증 불가 → 계약서만; 프로덕션 코드 무변경)

```kotlin
// 기기 내부 전용. 모든 호출은 I/O 워커(메인 스레드 금지), 공용 자산은 읽기 전용.
data class LocalObservationKey(val labelCp: Int, val mode: Int, val rateBucket: String)
data class LocalObservation(
    val key: LocalObservationKey, val codes: IntArray, val confidence: Double,
    val obsCount: Int, val confirmed: Boolean, val updatedAt: Long, val sessionKey: String? = null)
data class LocalLabelPrior(
    val labelCp: Int, val mode: Int, val confirmedCount: Int, val seenCount: Int,
    val lastConfirmedAt: Long?)
data class JoinConfig(
    val k0: Double = 1.0,            // Bayesian prior pseudo-count (0 local -> public 100%)
    val tau: Double = 16.0,          // weighted-softmin temperature (score-scale dependent)
    val maxObsPerLabel: Int = 20, val tieEpsilon: Double = 1e-6,
    val priorAlpha: Double = 1.0)

interface LocalRank15Store : AutoCloseable {
    fun observe(mode: Int, rateBucket: String, labelCp: Int, codes: IntArray,
                confidence: Double, sessionKey: String?, confirmed: Boolean, nowMs: Long)
    fun deleteSession(sessionKey: String)
    fun resetLocalLearning()
    fun observations(mode: Int, labelCp: Int): List<LocalObservation>   // mode 필수
    fun prior(mode: Int, labelCp: Int): LocalLabelPrior?
}

// 순수 점수 결합기(기존 Rank15CandidateSearch 후보 점수 위에 오버레이).
fun interface OverlayScorer {
    /** 후보 라벨별 공용 점수와 로컬 템플릿 점수를 받아 결합 점수 + tie-break 정렬을 반환.
     *  mode가 다른 템플릿이 섞이면 INVALID_MODE; 후보 외 라벨은 반환하지 않음. */
    fun score(mode: Int, candidates: IntArray, publicScores: DoubleArray,
              localScores: List<List<Double>>, prior: (Int) -> LocalLabelPrior?,
              config: JoinConfig): OverlayResult
}
data class OverlayResult(val scores: DoubleArray, val order: IntArray, val status: OverlayStatus)
enum class OverlayStatus { CANDIDATE_ONLY, INVALID_MODE, EMPTY }

// 스키마·마이그레이션 계약
object LocalRank15Schema {
    const val DB_NAME = "dictation-rank15-local-v1.db"   // noBackupFilesDir
    const val VERSION = 1
    fun migrate(db: SupportSQLiteDatabase)  // user_version < VERSION -> transaction + backup(VACUUM INTO)
}
```

- 계약 요점: ① 공용 `Rank15PublicCandidateBundle`/`PublicWordReviewAsset`은 읽기 전용·SHA 검증 유지, ② 로컬 store는 `mode`를 필수 키로 받아 교차 모드 조회 불가, ③ 결과는 항상 `CANDIDATE_ONLY`(자동 수락·문자열 확정 없음), ④ 점수 결합과 tie-break는 순수 함수로 테스트 가능, ⑤ 로컬 DB는 앱-private 단일 WAL DB·단일 writer, ⑥ `resetLocalLearning()`은 로컬 테이블만 삭제.
- 참조 구현(파이썬): `rank15_round4.py` — `_init_local_state`(공용 rate1 갤러리·로컬 rate1.5/2 템플릿·테스트 rate3/4 분리), `_eval_local_chunk`(min/베이즈/가중 softmin/tie-break), `_sqlite_schema_prototype`(DDL·조인·롤백 검증). DDL: `round4-local-join-schema.sql`.

---

## 6. 프로토타입 검증 결과 (데이터 누수 0)

**설계**: 한 라운드 실험 DB(WK15OBS2 합성)에서 모드별로
- 공용 갤러리 = rate 1 (1x) 템플릿 1개/라벨(3,256 라벨/모드),
- **로컬 수집 모사 L1** = rate 1.5 관측을 로컬 템플릿 1개로 승격(모든 라벨),
- **로컬 수집 모사 L2** = rate 1.5 + rate 2 관측(2,901 라벨은 2개, 355개 공용 CV 라벨은 1개),
- **테스트 질의 = rate 3 + rate 4만** (모드당 6,157, 합계 12,314; 공용/로컬 속도와 완전 분리 → **누수 0**).
- shortlist는 공용 rate1 기준 hamm32 top-96으로 L0/L1/L2 동일 고정(recall normal 91.229%, whisper 87.331%). 정밀 점수는 4차 최고안(`cmvn48_huber_hyb_setrank0.5_b8`, 48점 CMVN Huber+0.5·setrank, band 8) 사용.
- 스트레스: 합성 TTS라 "로컬 사용자 관측"은 rate 1.5/2 관측의 **시뮬레이션**이며 사람 음성이 아니다.

| 조건/규칙 | strict top-1/top-5 | equiv top-1/top-5 | tie-break top-1/top-5 | ms/q(호스트) |
|---|---:|---:|---:|---:|
| **L0 공용 단독** | 62.165 / 85.756 | 68.783 / 86.747 | 65.413 / 86.000 | **7.796** |
| L1 `min` (1.5x 로컬 1건) | 62.717 / 86.430 | 69.847 / 87.145 | 66.209 / 86.568 | **15.476** |
| L1 `bayes_k2` | 63.911 / 86.341 | 70.887 / 87.153 | 67.330 / 86.536 | 15.476 |
| L2 `min` (+2x 로컬 2건) | 72.024 / 88.395 | 80.015 / 88.671 | 75.889 / 88.460 | **22.119** |
| L2 `bayes_k1` (최고 strict) | **72.240 / 88.350** | **80.080 / 88.630** | 76.010 / 88.390 | 22.119 |
| L2 `bayes_k2` | 71.122 / 88.144 | 78.796 / 88.428 | 74.809 / 88.184 | 22.119 |
| L2 `wsoft_k1_tau8` | 72.190 / 88.370 | 80.210 / 88.650 | 76.030 / 88.440 | 22.119 |
| L2 `wsoft_k2_tau16` | 72.100 / 88.310 | 80.060 / 88.570 | 75.920 / 88.370 | 22.119 |

- **로컬 0→1→2건 효과**: L1(1.5x)은 공용 rate1과 코드가 거의 같은 속도대라 이득이 작고(+0.55 strict / +1.06 equiv, `bayes_k2`는 +1.75/+2.10), 2x 로컬 템플릿이 더해진 L2에서 **+9.86 strict / +11.23 equiv**(`min`), `bayes_k1`에서 **+10.08/+11.30**으로 급증. `min`·베이즈 k1·가중 softmin k1 τ8~16이 사실상 동률(차 ≤0.1pp)이고, k0가 커질수록 로컬 반영이 늦어져 L2 이득이 줄어든다(k4 < k2 < k1). n=0에서는 모든 규칙이 공용 100%로 동일.
- **동음이의 tie-break**: 테스트 질의 중 다중 라벨 동등부류(쇠/쉐/쇬/쒜 등) 질의 1,288건(10.5%). L0에서 strict top-1 **0.00%**(구조적 동률) → equiv 63.28%, 로컬 prior tie-break로 strict 31.06%(이 중 "로컬 교정이 가리키는 선호 철자" 질의 630건만 보면 **63.49%**). L2+`bayes_k1`에서는 다중 클래스 strict 2.41% / equiv 78.18% / tie-break **38.74%**(선호 철자 기준 **77.78%**). 즉 tie-break는 음향이 아니라 로컬 빈도·교정 이력이 해결하는 몫을 정확히 분리한다(선호 철자가 아닌 질의는 여전히 실패 — 사용자 선호 분포에 의존).
- **지연**: 호스트 4-worker numpy/python 기준 L0 7.80 → L1 15.48 → L2 22.12 ms/q(템플릿 수 1→2→~3배에 비례). 96 라벨 shortlist 전체에 정밀 DTW를 돌린 수치이며, 4차 캐스케이드(stage1 `res24_cmvn_b4` top-M + stage2)를 적용하면 정밀 템플릿 수를 M/96으로 줄여 L2도 ~5–7ms/q 수준으로 낮출 수 있다(로컬-조인 전용 캐스케이드 실측은 다음 과제; G1에서 M16 캐스케이드 3.52ms/정확도 손실 0.04pp 확인).
- **모드별**(`L2_bayes_k1`): normal strict/equiv/tiebreak 62.56/77.31/69.74, whisper 81.48/82.72/82.04 — whisper가 여전히 강하고 normal의 동음이의·자음 혼동이 병목.
- **한계**: ① 합성 TTS rate 관측을 로컬로 승격한 시뮬레이션(사람 음성·실제 사용자 빈도 0건), ② 테스트가 rate3/4뿐이라 1.5x·2x 질의 일반화는 별도 검증 필요, ③ 공용 shortlist 고정이라 로컬 템플릿을 coarse 단계에 넣는 효과는 측정하지 않음, ④ 지연은 호스트 수치(Android 실기 아님), ⑤ Kotlin 구현·Android 컴파일은 JDK 미부재로 미검증(인터페이스 계약과 파이썬 참조 구현만).
