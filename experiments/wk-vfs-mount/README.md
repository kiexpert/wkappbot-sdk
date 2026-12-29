# wk_vfs_mount/1 — 경로 = 권한 경계 (Plan 9 스타일 가상 마운트)

논리 경로 하나를 **Capability + 권한 비트(`r`/`w`/`x`/`l`/`i`)** 에 매핑하는 테이블 한 장으로
`Node --permission` · `wk_host/1` cap · `vault.inject` · `wk-kernel-bus`(#1576) 5버스 · `repo` 읽기 전용 캐시를 통합 제어한다.
Linux `mount(2)`도 raw 이더넷/L2도 아니다. 사양 전문은 [`SPEC.md`](./SPEC.md).

- 기존 앱 동작 변경 **0** — `experiments/wk-vfs-mount/` 순수 추가 + 계약/퍼징 테스트.
- 외부 의존 **0**, **Node 24** 호환 ESM, `.wasm`·바이너리·원음·비밀값 커밋 **0**.
- 기본 마운트 11개: `/home`(rwl) · `/bin`(rx, ro, 4단계) · `/vault`(i, inject 전용) · `/bus`(+ audio/input/pty/timer/trace) · `/repo`(rl, ro) · `/net`(x, 옵트인 allowlist).

## 파일

| 파일 | 내용 |
|---|---|
| `SPEC.md` | v1 사양 — 권한 비트, 기본 마운트 표, 경로 정규화 불변식, 최장 접두사·심링크 경계, `/vault` 주입 핸들 0 B, `/net` allowlist와 raw L2 제외 사유, 단조 감쇠, 감사 스키마, Node `--permission`·`wk_host/1` 매핑, C#/Kotlin 로드맵, 한계 |
| `vfs_mount.mjs` | 레퍼런스 구현(외부 의존 0, `node:fs`·`node:path`·`node:crypto`만): `createMountTable`, `resolve`, `check`, `attenuate`, `defaultMountTable`, `resolveBin`, `nodePermissionFlags`, 감사 훅 |
| `test_vfs_mount.mjs` | Node 24 계약 테스트 + 적대적 퍼징 **349 체크** (경로 탈출·`/home2` 경계·`/vault` 차단·`ro` 쓰기·감쇠 위반·제로폭/개행/서로게이트·심링크 탈출·결정론·0 B 비밀값 감사) |
| `POLICY_BACKUP_SPEC.md` | 후속 스펙 — `files/policy/mounts.json` 정책 원본·sha256·fail-closed·게스트 ro 가드·단조 감쇠 연결, `CoreCommandGate`/`vault`/`McpActionGate` 단일 진실 원본 매핑, 계층 A(Git 허용분)·계층 B(AES-256-GCM 세대 스냅샷) 백업·롤백 |
| `policy_backup.mjs` | 정책·백업 레퍼런스(외부 의존 0): `loadMountsPolicy`, `issueGuestTable`, `classifyForBackup`, `exportTierA`, `toMountsTemplate`, `sealSnapshot`, `openSnapshot`, `createSnapshotStore`, 감사 트레일 |
| `test_policy_backup.mjs` | Node 24 계약 테스트 **321 체크** (정책 변조·권한 상승·게스트 쓰기 거부·분류기 차단·AES-256-GCM 변조/롤백/회전·감사 0 B) |
| `README.md` | 이 문서 |

## 빠른 실행

```sh
node experiments/wk-vfs-mount/test_vfs_mount.mjs
# {"suite":"wk_vfs_mount","node":"v24.24.0","v8":"13.6.233.17-node.66",
#  "schema":"wk_vfs_mount/1","audit_schema":"wk_vfs_mount.audit/1","pass":349,"fail":0,"failures":[]}

node experiments/wk-vfs-mount/test_policy_backup.mjs   # 정책 연동·2계층 백업 321/321 PASS

bash scripts/public-safety-scan.sh experiments/wk-vfs-mount   # PUBLIC-SAFETY HITS 0
```

```js
import { defaultMountTable, check, attenuate } from './vfs_mount.mjs';

const t = defaultMountTable({ home: '/data/app-home', repoRoot: '/data/repo-cache' });
check(t, 'read', '/home/docs/a.txt', { cap: 'fs.home' });   // allow (r)
check(t, 'write', '/repo/a.js', { cap: 'repo.read' });      // deny ERR_VFS_READONLY
check(t, 'read', '/vault/api_token', { cap: 'vault.inject' }); // deny ERR_VFS_VAULT
check(t, 'read', '/home2/x', { cap: 'fs.home' });           // deny ERR_VFS_NOT_MOUNTED (boundary)

const child = attenuate(t, [{ path: '/home/work', perms: 'rl', caps: ['fs.home'] }]);
```

## 계약 테스트 범위 (요약)

| 절 | 내용 |
|---|---|
| 0–1 | 스키마·상수·기본 레이아웃 11마운트 |
| 2–4 | 경로 정규화/거부(.., NUL, 제어, 제로폭/bidi, 서로게이트, `%2e`, 역슬래시, 길이) · 최장 접두사 경계 · default-deny |
| 5 | 연산/비트 매트릭스(`/home` rwl, `/bin` rx+ro, `/repo` rl+ro, 5버스) |
| 6 | `/vault` read/list/write/stat/exec 즉시 거부 · inject 핸들 · 감사 0 B 비밀값 |
| 7 | `/net` 옵트인·`http.fetch`/`ws`만·도메인 allowlist·raw L2 부재 |
| 8 | 단조 감쇠(비트·cap·ops·root·opt-in·domains·inject_only·연쇄) |
| 9–10 | 감사 8필드·1결정 1엔트리·seq 연속·결정론 |
| 11–12 | Node `--permission` 투영 · `/bin` 4단계 우선순위 |
| 13–15 | 심링크 탈출(실제 임시 dir) · 퍼징 2,500회 · 구성 오류 |

## 한계

- **레퍼런스 프로토타입**이다. Kotlin(Android) 앱 런타임과 C# 호스트는 아직 이 테이블을 호출하지 않는다(SPEC 12절 로드맵만).
- `/vault`·`/bus`·`/net`은 가상 마운트다 — 실제 비밀 저장소·버스·네트워크 호출은 없고, `inject`는 호출자가 준 `deliver` 콜백으로만 전달한다.
- `/net`은 allowlist 도메인 프록시의 권한 모델만 정의한다. DNS 재바인딩·리다이렉트 홉은 `wk_host/1` `http.fetch` 계층 책임이다.
- `realpath` 경계는 검사 시점 기준이며 TOCTOU 원자적 열기(`openat2`/`O_NOFOLLOW`)는 없다.
- 감사 로그는 프로세스 메모리에만 있고 회전·영속화가 없다.

추적: #1432 · 정렬: #1551 (`wk_host/1`), #1576 (`wk-kernel-bus`), #1571 (`trace.span/1`)
