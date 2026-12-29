# wk_policy_backup/1 — `mounts.json` 정책 연동 + 중요 파일 2계층 백업·롤백

상태: **v1 프로토타입** · 2026-12-29 · `wk_vfs_mount/1` 후속 · 추적: #1432

`wk_policy_backup/1`은 `wk_vfs_mount/1`의 마운트 테이블을 **앱봇 소유 정책 파일(`files/policy/mounts.json`)** 에 연결하고,
중요 파일을 **계층 A(비비밀·Git 버전 관리)** 와 **계층 B(민감/로컬·AES-256-GCM 암호화 스냅샷)** 로 분리해 백업·롤백하는
참조 프로토타입이다. 외부 의존 **0** — Node 24 내장 `node:crypto`·`node:fs`·`node:path` 와 형제 모듈 `vfs_mount.mjs` 만 쓴다.
모든 판정은 **fail-closed**다.

---

## 1. 앱봇 정책 원본 (`files/policy/mounts.json`)

### 1.1 위치 계약

| 항목 | 값 |
| --- | --- |
| 앱 데이터 루트 기준 상대 경로 | `files/policy/mounts.json` (`POLICY_APP_REL`) |
| Android 구현 매핑(설계) | `context.filesDir/policy/mounts.json` (`$HOME` = `files/`) |
| `wk_vfs_mount/1` 논리 경로 | `/home/policy/mounts.json` (`POLICY_LOGICAL_PATH`) |
| 템플릿(비밀/로컬 경로 제거본) | `files/policy/mounts.template.json` (`POLICY_TEMPLATE_PATH`) |

`loadMountsPolicy()`는 `source.path`가 정확히 `files/policy/mounts.json`이 아니면 `ERR_PB_POLICY_PATH`로 거부한다.
`.tmp`·절대 경로·`..` 포함 경로·짧은 이름 모두 거부한다.

### 1.2 스키마 (`wk_mounts_policy/1`)

```json
{
  "schema": "wk_mounts_policy/1",
  "revision": 3,
  "mounts": [
    { "path": "/home", "root": "$HOME", "perms": "rwl", "caps": ["fs.home"] }
  ]
}
```

- 최상위 필드는 정확히 `schema`, `revision`, `mounts` 뿐이다(추가 필드 → `ERR_PB_POLICY_SCHEMA`).
- `revision`은 1 이상 정수.
- 각 원소는 `vfs_mount.mjs` 마운트 스펙 그대로이며 허용 필드는
  `path, root, perms, ro, inject_only, caps, ops, domains, opt_in, enabled, kind, label` 뿐이다(모르는 필드 → 거부).
- `mounts`는 `createMountTable`로 즉시 검증한다(중복 경로·`ro`+`w`·`inject_only`+다른 비트 등 → `ERR_PB_POLICY_SCHEMA`).
- 정규 직렬화(`canonicalJson`: 객체 키 정렬, 배열 순서 유지, 공백 없음)로 해시가 키 삽입 순서에 흔들리지 않는다.

### 1.3 sha256 무결성 · 검증 순서 · fail-closed

검증 순서는 **경로 계약 → writer(주어지면) → 텍스트 크기 → `expectedSha256` 형식 → sha256 일치 → JSON 파싱 → 스키마 → 테이블 생성**이다.

| 단계 | 실패 코드 | 비고 |
| --- | --- | --- |
| 경로 계약 | `ERR_PB_POLICY_PATH` | 정확히 `files/policy/mounts.json` |
| writer | `ERR_PB_POLICY_WRITER` | `core`/`owner` 외 거부 |
| sha256 | `ERR_PB_POLICY_HASH` | `expectedSha256` **필수**(누락·비-hex·길이≠64 → 거부), 상수 시간 비교, 불일치 → 거부 |
| JSON 파싱 | `ERR_PB_POLICY_PARSE` | 빈 텍스트·비문자열·1 MiB 초과 포함 |
| 스키마 | `ERR_PB_POLICY_SCHEMA` | 필드·revision·mounts·스펙 검증 |
| 테이블 생성 | `ERR_PB_POLICY_SCHEMA` | `vfs_mount` 규칙 위반 |

- **해시는 필수다** — 해시 없는 정책은 로드하지 않는다(`fail-closed`).
- 실패 시 **부분 적용은 없다**: `loadMountsPolicyWithFallback()`은 실패 사유 코드를 남기고
  **최소 권한 게스트 테이블**(`minimalGuestTable`, `/vault` inject-only 하나만, 나머지 전부 default-deny)을 돌려준다.
  호출자는 이 폴백을 쓰거나 로드를 거부할 수 있다. 어느 경우에도 원본보다 넓어지지 않는다.

### 1.4 쓰기 권한 — 게스트는 항상 `ro` 또는 비노출

- 정책 파일은 **주인님/코어만** 수정한다: `authorizePolicyWrite('core' | 'owner')`만 허용, 그 외는 `ERR_PB_POLICY_WRITER`.
- 게스트 테이블은 `issueGuestTable()`의 **정책 경로 쓰기 가드**(`assertPolicyPathReadOnly`)를 통과해야 한다.
  - 논리 경로 `/home/policy/mounts.json`을 덮는 마운트가 유효 쓰기(`w` 비트 ∧ ¬`ro` ∧ `ops`가 `write`를 배제하지 않음)를 주면
    → `ERR_PB_POLICY_GUEST_WRITE`.
  - 호스트 `root`가 `home` 옵션으로 주어진 `policy/` 디렉터리를 덮으면서 쓰기 가능해도 → 같은 코드로 거부.
  - 게스트가 `/home`에 `rwl`을 요구하거나 `/home/policy` 하위 마운트에 `rw`를 요구하면 거부된다(원본 `/home`이 `rwl`이어도).
  - `rl`만 받은 게스트는 `read` 허용, `write`는 `ERR_VFS_PERM`으로 거부. 마운트가 없으면 `ERR_VFS_NOT_MOUNTED`(비노출).

### 1.5 기존 `vfs_mount.mjs` 단조 감쇠(monotonic attenuation) 연결

`issueGuestTable(policy, guestSpecs)`는 게스트 요청 스펙을 **그대로 원본 테이블에 `attenuate()`** 한 뒤,
1.4의 정책 경로 가드를 추가로 적용한다. 따라서 원본보다 넓은 것도 전부 거부된다(`ERR_PB_POLICY_ATTENUATE`, `guest_escalation:<사유>`):

| 게스트 요청 | `attenuate` 거부 사유 |
| --- | --- |
| 원본에 없는 새 마운트 | `mount_not_covered` |
| 권한 비트 `r/w/x/l/i` 확대 | `perm_expansion` |
| 유효 연산 확대(`ops`·`ro`·`inject_only` 반영) | `op_expansion` |
| cap 확대·생략(무제한) | `cap_expansion` |
| `inject_only` 완화(`/vault`) | `inject_only_relaxed` |
| `root`를 부모 밖으로 | `root_expansion` |
| `opt_in`/domains 확대 | `optin_expansion` · `domain_expansion` |

요청→판정 흐름:

```
files/policy/mounts.json ──loadMountsPolicy──▶ sha256·schema 검증 ──▶ 원본 table (core/owner)
        │ 실패
        ▼
 minimalGuestTable (/vault inject-only only, default-deny)
        │ 성공
        ▼
 issueGuestTable(policy, guestSpecs)
   = attenuate(원본 table, guestSpecs)  ──거부──▶ ERR_PB_POLICY_ATTENUATE
   = assertPolicyPathReadOnly(child)     ──거부──▶ ERR_PB_POLICY_GUEST_WRITE
        ▼
 게스트 table (read/write/list/exec/inject/stat 결정 + vfs 감사)
```

---

## 2. 단일 진실 원본 매핑 표

정책 파일은 **마운트 경로·권한 비트·cap의 단일 진실 원본**이고, 기존 게이트는 **자기 범위의 단일 진실 원본을 그대로 유지**한다.
`mounts.json`은 어느 게이트도 대체하지 않으며, 판정은 **AND**(모두 허용해야 허용)다.

| 주체 | 단일 진실 원본 | 판정 대상 | `mounts.json` 정책과의 관계 |
| --- | --- | --- | --- |
| `mounts.json` 정책 | `files/policy/mounts.json` (+ 필수 sha256) | 마운트별 `perms`·`ro`·`inject_only`·`caps`·`ops`·`domains`·`opt_in` | 원본. 게스트 테이블은 이 표의 단조 감쇠(부분집합)만 가능 |
| `CoreCommandGate` (Android `CoreCommandGate.kt`) | 게이트 자체의 명령 판정 규칙(명령 텍스트·앱 비공개 데이터 이름·gh 위험 등급) | 셸/`exec`·`gh` 명령 한 줄 | **무변경.** 명령이 실행되기 전에 먼저 거부하면 끝(AND). `mounts.json`은 게스트가 닿을 수 있는 경로/능력의 상한만 좁힌다 |
| `vault` (Pickle 금고·`vault.inject` 핸들) | 금고의 저장 시크릿과 불투명 inject 핸들 | 시크릿 값 전달 | `mounts.json`의 `/vault` 마운트는 **항상** `perms:"i"`, `ops:["inject"]`, `inject_only:true`, `caps:["vault.inject"]`만 허용(감쇠로도 완화 불가)해야 한다. 정책 파일과 감사 로그에는 시크릿/평문 **0 B** |
| `McpActionGate` (Android `McpActionGate.kt`) | 세션별 ON-LOAD LOCK·INTENT LOCK(스킬 필수 열람·검색 상태) | MCP 도구 호출 자체의 허용 여부 | **무변경.** 세션 게이트가 허용해도 `mounts.json` 마운트 테이블이 거부하면 거부(AND). 게스트 요청 정책으로는 세션 게이트를 우회하거나 완화할 수 없다 |
| `wk_vfs_mount/1` 감사 | 테이블 단위 8필드 `wk_vfs_mount.audit/1` | 모든 `resolve`/`check`/`inject` 결정 | 그대로 사용. `policy_backup` 감사(`wk_policy_backup.audit/1`)는 정책 로드·게스트 발급·백업·복원 결정만 남긴다 |

- `CoreCommandGate`·`McpActionGate`·`vault`의 코드는 이 PR에서 **수정 0**이다. 이 표는 연결 규약(누가 무엇의 원본인지)만 문서화한다.
- Android Kotlin 코어는 아직 `mounts.json`을 읽지 않는다(§7 한계).

---

## 3. 중요 파일 2계층 백업·롤백

### 3.1 분류기 `classifyForBackup` (fail-closed)

입력은 상대 경로 문자열 또는 `{ path, content }`. 판정은 `A` / `B` / `block` 셋 중 하나다.
**긍정적으로 A 또는 B로 인정되지 않으면 전부 `block`** 이다.

| 계층 | 대상 | 판정 규칙(요약) |
| --- | --- | --- |
| **A** (비비밀·Git) | 스펙·스킬 문서, 정책 템플릿 | 확장자 `.md`/`.markdown`/`.txt` 또는 템플릿 이름(`*.template.json`, `policy-templates/*.json`). 내용에 비밀·개인 경로 패턴이 **0건**일 때만 A |
| **B** (민감/로컬·암호화) | 로컬 DB·설정·캐시 상태 | `.db`, `.sqlite`, `.sqlite3`, `.db-wal`, `.db-shm`, `.cache`, `.log`, `.state`; 디렉터리 세그먼트 `cache`, `databases`, `shared_prefs`, `state`, `local`; 파일명 `mounts.json`, `settings.json`, `prefs.json`, `state.json`, `local.json`, `*.local.json` |
| **block** (어디에도 금지) | 비밀키·원음·환경파일·개인정보·미분류 | 아래 금지 목록 전부 |

**A로 절대 흘러가지 않는 것(전부 `block`)**:

- 비밀 파일: `.env`/`.env.*`, `.key`, `.pem`, `.p12`, `.pfx`, `.jks`, `.keystore`, `.kdbx`, `.secret`, `id_rsa*`/`id_dsa*`/`id_ecdsa*`/`id_ed25519*`, `.git/`, `.ssh/`.
- 원음(통화녹음 등): `.m4a`, `.wav`, `.opus`, `.pcm`, `.amr`, `.mp3`, `.ogg`, `.flac`, `.aac`, `.3gp`.
- 바이너리: `.bin`, `.wasm`, NUL 바이트 포함 문서.
- 내용 패턴(매칭 값은 반환·기록하지 않고 사유 태그만): PEM `PRIVATE KEY` 블록, 클라우드 액세스 키(`AKIA`/`ASIA`…), `ghp_`…

  토큰, `sk-`/`pk-`/`rk-` 토큰, 자격증명 대입(`password=`, `api_key:`, `secret=` …), `Bearer …`,
  개인 경로(`/Users/<name>/`, `/home/<name>/`, `C:\\Users\\…\\`, `/data/user/0/…`, `/storage/emulated/0/`),
  주민등록번호 모양(6자리-7자리).
- 템플릿에 로컬 절대 `"root": "/…"`가 남아 있으면 `local_root_in_template`으로 차단.
- **실제 `mounts.json`(라이브)은 B(로컬 상태)로만 분류** — A(템플릿)로 나가지 않는다.
- 절대 경로·`..`·역슬래시·제어문자 경로, 모르는 확장자 → `block`(unclassified_fail_closed).

### 3.2 계층 A — 비비밀 · Git 버전 관리 (`exportTierA`)

- `exportTierA(entries)`는 모든 항목을 `classifyForBackup`으로 검사해 **하나라도 A가 아니면 내보내기 전체를 거부**한다(`ERR_PB_EXPORT_REFUSED`, `tier_a_refused:<사유>`).
- 성공 시 반환: `{ schema:"wk_backup_tier_a/1", tier:"A", files:[{path, content, bytes, sha256}], manifest, manifest_sha256, bytes }`.
  파일은 경로 오름차순, 각 파일 sha256과 매니페스트 sha256을 계산한다.
- `toMountsTemplate(policyDoc)`은 원본 `mounts.json`에서 `root`(로컬 경로)를 제거한 템플릿을 만들어
  `files/policy/mounts.template.json`으로 반환하고, 결과가 A가 아니면 `ERR_PB_EXPORT_REFUSED`로 거부한다.
- 이 모듈은 실제 Git 명령을 실행하지 않는다 — Git에 커밋할 **허용분만 담은 묶음**을 만든다.

### 3.3 계층 B — 민감/로컬 · AES-256-GCM 암호화 스냅샷

**봉투(`wk_backup_envelope/1`) — 정확히 8필드, 키·평문 필드 없음**

```json
{
  "schema": "wk_backup_envelope/1",
  "generation": 1,
  "created_at": "2026-12-29T10:00:00.000Z",
  "alg": "AES-256-GCM",
  "key_handle": "kh_test_0001",
  "iv": "<base64 12B>",
  "tag": "<base64 16B>",
  "ciphertext": "<base64>"
}
```

- **키 원문 0 B**: 키는 호출자가 넘기는 32바이트 버퍼(앱에서는 vault 핸들이 사용 시점에 해석)이며 봉투·감사·반환 메타에는
  **`key_handle` ID만** 남는다. 형식이 틀리면 `ERR_PB_KEY_HANDLE`, 키 길이가 32가 아니면 `ERR_PB_KEY_INVALID`.
- **AAD**: `canonicalJson({schema, generation, created_at, alg, key_handle})`를 GCM AAD로 묶는다.
  그래서 `tag`·`ciphertext`·`iv`뿐 아니라 `generation`·`created_at`·`key_handle` 변조도 `ERR_PB_ENVELOPE_AUTH`로 실패한다.
- **IV**: 봉투마다 `randomBytes(12)` 새로 뽑는다(같은 입력을 두 번 봉인해도 암호문이 다름).
- **암호문 내부 페이로드(`wk_backup_payload/1`)**: `schema, generation, created_at, content_sha256, manifest[{path,bytes,sha256}], entries[{path, bytes_b64}]`.
  평문 다이제스트는 봉투 바깥이 아니라 **암호문 안**에 있어 평문 해시 노출이 0 B다.
- **검증**: 복호 후 `GCM tag` 실패 → `ERR_PB_ENVELOPE_AUTH`; 페이로드 구조 오류 → `ERR_PB_ENVELOPE_CORRUPT`;
  엔트리에서 다시 계산한 매니페스트 sha256이 `content_sha256`과 다르면 → `ERR_PB_SNAPSHOT_HASH`.
- `sealSnapshot()`은 분류기에서 **B가 아닌 항목(계층 A 문서·`block` 비밀키/원음/미분류)을 거부**한다(`ERR_PB_TIER_REFUSED`).
  계층 분리는 양방향이다(A 문서도 B로 안 들어가고, B·block은 A로 못 나간다).

**세대 보관 (`createSnapshotStore`)**

| 메서드 | 동작 |
| --- | --- |
| `save(entries)` | 다음 generation으로 봉인·보관, `maxGenerations` 초과 시 가장 오래된 세대 회전(`rotate` 감사) |
| `restore(generation)` | 봉투 인증·sha256 검증 후 엔트리 바이트 사본 반환(없으면 `ERR_PB_SNAPSHOT_MISSING`) |
| `restoreToDir(generation, dir)` | **원자적 복원**: 전부 검증·복호 → 임시 디렉터리에 전 파일 작성 → 기존 디렉터리를 rollback 이름으로 이동 → 임시 디렉터리를 대상으로 rename → 성공 시 rollback 삭제. 어느 단계든 실패하면 rollback 이름을 원위치로 되돌리고 대상을 손상 없이 유지(`ERR_PB_RESTORE_FAILED`) |
| `importEnvelope(envelope)` | 봉투를 **인증까지 통과해야만** 들인다(훼손 스냅샷 자동 거부 `ERR_PB_ENVELOPE_AUTH`), 세대 중복 거부 |
| `generations()` / `envelope(gen)` | 메타 `{generation, created_at, key_handle, bytes}` / 8필드 봉투 사본(키·평문 없음) |

- `maxGenerations` 기본값 **5**, 1..64 정수만 허용. 회전된 세대는 `restore` 시 `ERR_PB_SNAPSHOT_MISSING`.
- 복원 결과 바이트는 봉인 때 엔트리와 **바이트 동일**(테스트 10.2–10.7).

### 3.4 절대 원칙

1. 민감 파일·원본 키·통화녹음은 **계층 A(Git)로 절대 나가지 않는다** — 분류기가 fail-closed로 막고, 하나라도 섞이면 export 전체 거부.
2. 원본 키는 **어느 계층에도 값으로 저장되지 않는다** — 계층 B에도 키 핸들 ID만, 32바이트 키는 사용 시점 메모리뿐.
3. 라이브 `mounts.json`은 템플릿이 아니다 — B로만 가고, A 템플릿은 `root`를 제거한 별도 산출물이다.
4. 모르는 형식은 전부 `block`.

---

## 4. 감사 (`wk_policy_backup.audit/1`)

모든 정책·백업 결정은 **정확히 8필드**로 남는다. 값·평문·키를 담을 필드가 아예 없다.

```json
{"seq":1,"op":"policy_load","decision":"allow","tier":null,"generation":null,"key_handle":null,"bytes":1234,"err":null}
{"seq":2,"op":"seal","decision":"allow","tier":"B","generation":1,"key_handle":"kh_test_0001","bytes":512,"err":null}
{"seq":3,"op":"restore","decision":"deny","tier":"B","generation":1,"key_handle":"kh_test_0001","bytes":0,"err":"ERR_PB_SNAPSHOT_MISSING"}
```

| 필드 | 타입 | 규칙 |
| --- | --- | --- |
| `seq` | int ≥1 | 트레일 단위 1..N 연속 |
| `op` | string | `policy_load`·`policy_fallback`·`guest_policy`·`export`·`seal`·`rotate`·`restore`·`restore_atomic`·`import` |
| `decision` | `allow`/`deny` | 결정 |
| `tier` | `"A"`/`"B"`/null | 백업 계층 |
| `generation` | int/null | 세대 번호 |
| `key_handle` | string/null | 키 핸들 ID만(키 원문 0 B) |
| `bytes` | int/null | 처리 바이트 **길이**만(내용 없음) |
| `err` | string/null | 허용이면 null, 거부면 `ERR_PB_*` |

- 엔트리는 동결(frozen), `trail.entries()` 사본, `trail.jsonl()` JSONL. 선택 훅이 엔트리마다 동결 사본 1개를 받는다.
- 비밀값·평문·평문 마커·키 hex/base64가 감사에 **0 B**임을 테스트가 문자열 검색으로 증명한다(11.13–11.16).

---

## 5. 오류 코드

| 코드 | 의미 |
| --- | --- |
| `ERR_PB_ARG` | 잘못된 인자 |
| `ERR_PB_POLICY_PARSE` | 정책 텍스트 아님·JSON 파싱 실패·크기 초과 |
| `ERR_PB_POLICY_HASH` | `expectedSha256` 누락/형식 오류/불일치 |
| `ERR_PB_POLICY_SCHEMA` | 스키마·필드·마운트 스펙·테이블 생성 오류 |
| `ERR_PB_POLICY_PATH` | 위치 계약(`files/policy/mounts.json`) 위반 |
| `ERR_PB_POLICY_WRITER` | 게스트 등 비허용 writer |
| `ERR_PB_POLICY_ATTENUATE` | 게스트 요청이 원본보다 넓거나 새 마운트 |
| `ERR_PB_POLICY_GUEST_WRITE` | 게스트 테이블이 정책 경로에 쓰기 가능 |
| `ERR_PB_EXPORT_REFUSED` | 계층 A export/템플릿 거부(분류 실패) |
| `ERR_PB_TIER_REFUSED` | 계층 B 봉인에 A/block 항목 포함 |
| `ERR_PB_ENVELOPE_SCHEMA` | 봉투 스키마·alg 오류 |
| `ERR_PB_ENVELOPE_CORRUPT` | 봉투 필드/길이/base64/페이로드 구조 오류 |
| `ERR_PB_ENVELOPE_AUTH` | GCM 태그·AAD 인증 실패(변조·오키) |
| `ERR_PB_KEY_HANDLE` | 키 핸들 ID 형식/불일치 |
| `ERR_PB_KEY_INVALID` | 키가 32바이트가 아님 |
| `ERR_PB_SNAPSHOT_HASH` | 복호 페이로드 content_sha256 불일치 |
| `ERR_PB_SNAPSHOT_MISSING` | 없는/회전된 세대 |
| `ERR_PB_RESTORE_FAILED` | 원자적 복원 실패(롤백 완료) |

---

## 6. API 요약

```js
import {
  createPolicyDocument, serializePolicyDocument, loadMountsPolicy, loadMountsPolicyWithFallback,
  minimalGuestTable, issueGuestTable, authorizePolicyWrite, assertPolicyPathReadOnly,
  classifyForBackup, exportTierA, toMountsTemplate,
  createAuditTrail, sealSnapshot, openSnapshot, createSnapshotStore,
} from './policy_backup.mjs';

const doc  = createPolicyDocument(defaultMountSpecs({ home }), { revision: 3 });
const text = serializePolicyDocument(doc);
const sha  = sha256Hex(text);

const policy = loadMountsPolicy({ text, expectedSha256: sha, writer: 'core' }, { home });
const guest  = issueGuestTable(policy, [{ path: '/home', perms: 'rl', caps: ['fs.home'] }], { home });
guest.table.check('write', '/home/policy/mounts.json', { cap: 'fs.home' }); // deny ERR_VFS_PERM

const bundle = exportTierA([{ path: 'specs/SPEC.md', content: '# spec\n' }]); // A만 통과
const tmpl   = toMountsTemplate(policy);                                     // root 제거 템플릿

const store = createSnapshotStore({ key: key32, keyHandle: 'kh_test_0001', maxGenerations: 5, trail });
store.save([{ path: 'data/app.db', content: dbBytes }]);                     // gen 1
store.restoreToDir(1, '/path/to/local/state');                               // 원자적 복원
```

---

## 7. 계약 테스트 범위 (`test_policy_backup.mjs`, **321 체크**)

| 절 | 내용 |
| --- | --- |
| 0 | 스키마·상수·8필드 봉투/감사·canonical JSON·sha256 알려진 벡터 |
| 1 | 정책 문서 생성·키 순서 무관 정규 직렬화·스키마 거부 |
| 2 | 정책 로드 경로 계약·writer(core/owner만)·sha256 필수/불일치/변조·파싱·스키마 오류 |
| 3 | 게스트 단조 감쇠(비트·cap·ops·root·domains·opt-in·inject_only·새 마운트) 거부 |
| 4 | 게스트 `mounts.json` 읽기 허용(ro)·쓰기 거부·비노출(default-deny)·`rwl`/하위 쓰기 거부 |
| 5 | 해시 실패 시 최소 권한 폴백(`/vault` inject-only, 나머지 default-deny) |
| 6 | 분류기 A/B/block: 금지 확장자·비밀키·원음·개인 경로·토큰·자격증명·바이너리·템플릿 로컬 root·임의 확장자 fail-closed |
| 7 | 계층 A export: 성공·매니페스트 sha·금지 항목 시 전체 거부·템플릿 로컬 경로 제거 |
| 8 | AES-256-GCM 봉투: 8필드·키/평문 0 B·랜덤 IV·암호문/태그/IV/AAD 변조 실패·구조 오류·키 검증·payload sha 불일치 |
| 9 | 세대 스토어: gen 1,2,3·`maxGenerations` 회전·restore 바이트 동일·import 훼손 자동 거부·메타에 키 0 B |
| 10 | 원자적 복원: 세대 롤백 바이트 동일·실패 시 대상 불변·감사 |
| 11 | 감사 8필드·seq 연속·동결·훅·**비밀/평문/키 0 B** |
| 12 | 결정론·암호문/태그 비트 플립 32+16회 전부 인증 실패·임의 확장자 100회 A 0건·임의 새 마운트 50회 거부 |

실행:

```sh
node experiments/wk-vfs-mount/test_policy_backup.mjs
# {"suite":"wk_policy_backup","node":"v24.24.0","v8":"13.6.233.17-node.66",
#  "schema":"wk_policy_backup/1","audit_schema":"wk_policy_backup.audit/1","pass":321,"fail":0,"failures":[]}
```

---

## 8. 한계 (정직)

- **복원은 권한을 비교하지 않는다**: 이전 세대의 `mounts.json`은 지금 것보다 넓을 수 있다. 복원한 정책은 새 sha256 승인과 revision 확인을 거치기 전에는 쓰지 않는다(이 레퍼런스는 그 확인을 강제하지 않는다).
- **중단 내성**: 예외로 끊긴 교체는 이전 디렉터리를 되돌리지만, 두 rename 사이에 프로세스가 죽으면 대상이 없고 `.rollback-*`(이전)·`.restore-*`(평문 새 내용)이 남는다. 시작 시 복구는 없다.
- `restoreToDir`는 대상 자체가 심링크·파일이면 거부하지만 **허용 root 개념이 없다**: 상위 폴더의 링크는 따라가며, 대상 경로는 호출자가 정해야 한다. 스냅샷에 없는 파일은 대상에서 사라진다.
- 정책 JSON의 중복 키와 문자열로 쓴 boolean은 거부한다.
- **레퍼런스 프로토타입**: Node 24 ESM에서만 검증했다. **Android `Keystore`·실제 Kotlin 코어 미배선** —
  앱 런타임은 아직 `mounts.json`을 읽지 않고, 키는 호출자가 넘기는 32바이트 버퍼다(실제 Keystore 별칭 해석·하드웨어 키 제공 없음).
  `CoreCommandGate`·`McpActionGate`·`vault` 코드 변경도 0이다(§2 매핑은 규약 문서).
- 키는 1개 고정이며 키 교체·재암호화·키 파생 없음. `key_handle`은 ID 표기일 뿐 인증 수단이 아니다.
- 세대 스토어는 **프로세스 메모리**다(디스크 영속 저장·파일 잠금 없음). `restoreToDir`만 임시 디렉터리 rename로 원자성을 만든다.
  같은 파일시스템 안에서의 rename 원자성을 전제하며 `fsync`·크래시 내구성은 다루지 않는다.
- 분류기는 **패턴·확장자·경로 기반 휴리스틱**이다(알려지지 않은 비밀 형식은 못 잡을 수 있으므로 모르는 것은 전부 block하는 쪽으로 설계).
  내용 스캔은 텍스트 계층 A에만 적용하고, B(암호화 대상)의 내용은 검사하지 않고 암호화만 한다.
- 계층 A export는 허용 파일 묶음·매니페스트만 만들고 실제 Git 커밋/푸시는 하지 않는다.
- `mounts.json` 위치는 `$HOME`=`files/` 매핑 가정이다. 앱의 `$HOME`이 다르게 설정되면 경로 계약을 다시 맞춰야 한다.
