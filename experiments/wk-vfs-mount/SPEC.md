# wk_vfs_mount/1 — 논리 경로 = 권한 경계 (Plan 9 스타일 가상 마운트 테이블)

상태: **v1 프로토타입** · 2026-12-29 · 추적: #1432 · 정렬: #1551(`wk_host/1`) · #1576(`wk-kernel-bus`) · #1571(`trace.span/1`)

`wk_vfs_mount/1`은 **경로 한 줄을 능력(Capability)과 권한 비트(r/w/x/l/i) 한 벌에 매핑하는 테이블 한 장**이다.
Linux `mount(2)`도 아니고 raw 이더넷도 아니다. 게스트가 `read`/`write`/`list`/`exec`/`inject`/`stat`을 부르면
호스트는 **가장 긴 접두사 마운트**를 찾아 비트·cap·도메인·심링크 경계를 검사한 뒤 **허용/거부 결정 하나를 감사 엔트리 하나**로 남긴다.

이 표 하나로 `Node --permission`(fs 허용목록) · `wk_host/1` cap · `vault.inject` · `wk-kernel-bus` 5버스 · `repo` 읽기 전용 캐시를
같은 규칙으로 통제한다. 기존 앱 동작 변경은 0이며, 이 디렉터리는 **사양 + Node 24 레퍼런스 + 계약/퍼징 테스트**만 담는다.

---

## 1. 권한 비트와 연산

권한 문자열은 **정규 순서 `r` `w` `x` `l` `i`**의 부분집합이다. 비트마스크 값은 고정이다.

| 비트 | 값 | 이름 | 뜻 | 대응 연산 |
| --- | --- | --- | --- | --- |
| `r` | 1 | read | 파일 내용 읽기 · 디렉터리 항목의 메타데이터 | `read` |
| `w` | 2 | write | 파일 쓰기·생성·수정 | `write` |
| `x` | 4 | execute | 실행 파일 실행 · 능력 호출(`http.fetch`, `ws`, 버스 op) | `exec` |
| `l` | 8 | list | 디렉터리 나열 | `list` |
| `i` | 16 | inject | **핸들로만** 비밀값 주입 | `inject` |

연산은 정확히 6개다: **`read`, `write`, `list`, `exec`, `inject`, `stat`**.

- 각 연산은 자기 비트 하나를 요구한다(`read`→`r`, `write`→`w`, `list`→`l`, `exec`→`x`, `inject`→`i`).
- **`stat`은 메타데이터 조회**로, 마운트에 `r`·`l`·`x` 중 **하나 이상**이 있어야 허용한다.
- `write`를 요구할 때 마운트가 `ro`(`ro: true`)면 비트 부재보다 먼저 **`ERR_VFS_READONLY`**로 거부한다.
- 마운트에 `ops` 허용목록이 있으면 연산 자체가 목록 밖일 때 **`ERR_VFS_PERM` (`op_not_mounted`)** 으로 거부한다.
- `inject_only` 마운트(`/vault`)는 **op 검사 전에** `inject` 외 모든 연산을 **`ERR_VFS_VAULT`** 로 즉시 거부한다(§6).

`PERM_CHARS = ['r','w','x','l','i']`, `PERM_BITS = {r:1,w:2,x:4,l:8,i:16}`.
`permBits('rx') === 5`, `bitsToPerms(31) === 'rwxli'`.

---

## 2. 기본 마운트 레이아웃

`createMountTable()`의 기본값(11개 마운트). `entries`는 **경로 길이 내림차순**으로 정렬된다.

| 마운트 | 호스트 root | perms | ro | ops | caps | opt-in | 비고 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `/home` | 앱 `$HOME` (옵션 `home`) | `rwl` | – | – | `fs.home` | – | 브리프의 `rw` + 디렉터리 나열용 `l` |
| `/bin` | 3단 오버레이(§3) | `rx` | 예 | – | `exec.bin` | – | 쓰기 거부 · 4단계 우선순위 |
| `/vault` | 가상 | `i` | – | `inject` | `vault.inject` | – | `inject_only` — 읽기/쓰기/나열/stat 전부 거부 |
| `/bus` | 가상 | `l` | – | `list`, `stat` | `bus.list` | – | 버스 5개 나열만 |
| `/bus/audio` | 가상 | `rw` | – | – | `bus.audio` | – | `audio.mix` (#1576) |
| `/bus/input` | 가상 | `rw` | – | – | `bus.input` | – | `input.bus` (#1576) |
| `/bus/pty` | 가상 | `rw` | – | – | `bus.pty` | – | `pty.session` (#1576) |
| `/bus/timer` | 가상 | `r` | – | – | `bus.timer` | – | `timer.watch` (#1576) |
| `/bus/trace` | 가상 | `r` | – | – | `bus.trace` | – | `trace.span/1` (#1571) |
| `/repo` | 옵션 `repoRoot` | `rl` | 예 | – | `repo.read` | – | GitHub/형제 레포 읽기 전용 캐시 |
| `/net` | 가상 | `x` | – | `exec` | `http.fetch`, `ws` | **예** | allowlist 도메인 프록시, 기본 비활성 |

- **default-deny**: 위 표에 없는 경로·하위 접두사는 모두 `ERR_VFS_NOT_MOUNTED` (`default_deny`)다.
- 옵트인 `/net`은 `createMountTable(specs, { enabled: ['/net'], netDomains: [...] })`로 켠다.
  켜지 않으면 경로 해석 단계에서 `ERR_VFS_OPTIN`이다.
- `/home`의 `l`은 브리프 표기 `rw`에 디렉터리 나열을 더한 것이다(§1의 `list` 연산). `l` 없이는 `readdir`을 막을 수 없다.
- `/home`·`/repo`는 `home`/`repoRoot` 옵션을 줄 때만 호스트 경로에 바인딩되고, 그때부터 `realpath` 경계 검사가 걸린다.

## 3. `/bin` — 4단계 우선순위 (쓰기 거부)

`/bin`은 호스트 파일시스템을 그대로 비추지 않는다. 실행 파일 이름 하나를 받아 **고정 우선순위**로 찾는다.

1. `runtimes/bin` (앱 루트 기준, 기본 `/app/runtimes/bin`)
2. `$HOME/bin`
3. `$HOME/.local/bin`
4. **미스 = fail-closed 거부** (`ERR_VFS_NOT_FOUND`, `bin_miss_fail_closed`) — 호스트 `PATH`·`/usr/bin`·`/bin`은 절대 조회하지 않는다.

브리프의 "4단계 우선순위"는 나열된 세 디렉터리와 **4번째 미스 거부**로 해석했다(호스트 시스템 바이너리 폴백 없음).
`resolveBin(name, { home, appRoot, tiers, exists })`가 첫 히트를 `{ok:true, tier, tier_index, path}`로 돌려준다.
이름은 단일 세그먼트(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)만 허용하고 `/`, `..`, 공백, 셸 문자를 거부한다.
마운트 권한은 `rx` + `ro:true`라 `write`는 `ERR_VFS_READONLY`, `list`는 `ERR_VFS_PERM`이다.

## 4. 경로 정규화 불변식 (전부 fail-closed)

정규화는 **추측·수선 없이 거부**한다. `normalizePath(raw)`가 유일한 진입점이다.

1. 입력은 문자열, 비어 있지 않고, `/`로 시작하는 절대 경로여야 한다.
2. `Buffer.byteLength ≤ 4096` (문자 수·바이트 길이 모두 검사).
3. UTF-16 웰폼 검사: **외로운 서로게이트**(high 뒤 low 없음, low 단독) → `ERR_VFS_CHAR` `lone_surrogate`.
   정상 서로게이트 쌍(이모지 등)은 허용한다.
4. **NUL**(`U+0000`) → `ERR_VFS_CHAR` `nul`.
5. **제어문자** `U+0000–U+001F`, `U+007F`(개행 `\n`/`\r`, 탭 `\t` 포함) → `ERR_VFS_CHAR` `control_char`.
6. **제로폭·양방향 문자** → `ERR_VFS_CHAR` `zero_width_or_bidi`:
   `U+0085, U+00AD, U+180E, U+200B–U+200F, U+2028–U+202E, U+2060, U+2066–U+2069, U+FEFF`.
7. **역슬래시 `\`** → `ERR_VFS_TRAVERSAL` `backslash` (플랫폼 구분자 혼동 차단).
8. **퍼센트 인코딩 순회** `%2e` `%2f` `%5c` `%00`(대소문자 무시) → `ERR_VFS_TRAVERSAL` `percent_encoded_traversal`.
   일반 퍼센트 인코딩(`%20` 등)은 통과시키되 디코딩하지 않는다.
9. 세그먼트 분해: 빈 세그먼트(`//`)와 `.`는 제거, **`..`는 어디서든 거부** → `ERR_VFS_TRAVERSAL` `dotdot`.
   (`/home/a/../b`처럼 탈출하지 않는 `..`도 수선하지 않고 거부한다.)
10. 정규형은 `/` + 세그먼트 조인. 후행 슬래시 제거(`/home/` → `/home`), 루트는 `/`.

추가로 마운트 root가 바인딩된 경로는 **심링크 탈출**을 `realpath`로 검사한다(§5).

## 5. 최장 접두사 매칭 + 심링크 경계

### 5.1 경계 안전 매칭

`matchesPrefix(mountPath, p)`는 `p === mountPath` 또는 `p.startsWith(mountPath + '/')`만 참이다.
따라서 **`/home2`는 `/home`에 절대 매칭되지 않는다**(`/homeball`, `/busx`, `/repo2`, `/vaultx`, `/net2` 동일).
`entries`는 길이 내림차순이므로 `/bus/audio/x`는 `/bus`가 아니라 `/bus/audio`에 매칭되고,
`/bus/audiox`는 `/bus`에 매칭된다(구분자 경계 안전).

### 5.2 심링크 탈출 (`realpath` 경계)

- `realpath`는 기본 **켜짐**이다(`{realpath: false}`로 명시적으로 끌 수 있고, 함수 주입도 가능).
- 마운트 root는 존재하는 디렉터리여야 한다. 없으면 `ERR_VFS_SYMLINK` `root_missing`(fail-closed).
- 논리 경로의 마운트 상대 경로를 root에 붙인 후보를 `fs.realpathSync`로 해석한다.
  - 존재하지 않는 경로(쓰기 대상)는 **깊은 기존 조상까지 해석**하고 나머지 세그먼트를 붙인다.
  - **끊어진 심링크(dangling symlink)** 도 `lstat`으로 발견해 `readlink` 대상을 직접 따라가 해석한다(ENOENT로 숨겨지지 않음).
  - 심링크 루프(ELOOP/40단 초과)는 `ERR_VFS_SYMLINK` `symlink_loop`.
- 해석 결과가 root 실경로와 같거나 `root + path.sep` 하위가 아니면 **`ERR_VFS_SYMLINK` `outside_root`**.
- 해석 결과가 root 안이어도 그 실제 경로를 **다른(중첩) 마운트**가 덮으면 `ERR_VFS_SYMLINK` `crosses_mount`다.
- root 자체가 `/`이면 모든 절대 경로가 "포함"이므로 root `/` 마운트는 호스트 전체를 노출한다(기본 표에 없음).
- 정상 속성: 루트 내부 파일·내부 디렉터리 심링크·새 파일 쓰기 대상은 허용.

## 6. `/vault` — inject 전용, 비밀값 0 B 불변

`/vault`는 `inject_only: true`, perms `i`, ops `['inject']`, caps `['vault.inject']`.

1. **즉시 거부**: `read` / `list` / `write` / `stat` / `exec`는 cap 유무와 무관하게 **`ERR_VFS_VAULT` (`vault_inject_only`)**.
   경로 해석은 가능하지만 어떤 내용·존재·크기도 돌려주지 않는다.
2. **inject 핸들만 허용**:
   - `table.issueInjectHandle({ alias?, sink? })` → `{ id: 'inj_<24 hex>', mount: '/vault', alias, sink }` (crypto 난수, 동결).
   - `alias`는 `/vault/<alias>`의 단일 세그먼트(`^[a-z0-9][a-z0-9._-]{0,63}$`). 중첩 경로·대문자·빈 alias는 `vault_alias_invalid`.
   - `check('inject', '/vault/<alias>', { cap:'vault.inject', handle })`:
     - 핸들 없음/미등록 → `vault_inject_only`과 구분되는 `inject_handle_required` (`ERR_VFS_VAULT`).
     - 핸들의 alias가 고정돼 있고 요청 alias와 다르면 `inject_handle_alias_mismatch`.
     - cap 불일치 → `cap_not_allowed`.
3. **비밀값 0 B**:
   - `table.inject(handleId, alias, value, deliver)`는 감사 1줄 기록 후 `deliver(value)`만 호출한다.
   - 반환 결정·오류·감사 엔트리 어디에도 `value`가 없다. `deliver`가 던진 예외 메시지도 삼키고 `ERR_VFS_DELIVER` `deliver_failed`로만 보고한다
     (예외 메시지에 섞인 비밀값 유출 차단).
   - 감사 필드는 정확히 8개(`seq, decision, op, mount, path, perm, cap, err`)로 **값을 담을 필드가 아예 없다**.
   - 비밀값 지문(해시)조차 남기지 않는다 — 저엔트로피 비밀값의 사전 대입을 막기 위해서다.

## 7. `/net` — allowlist 도메인 프록시 (옵트인, raw 이더넷/L2 없음)

- **기본 비활성**(`opt_in: true`). `enabled: ['/net']`를 명시해야 해석된다. 아니면 `ERR_VFS_OPTIN`.
- **`http.fetch` / `ws` cap만** 허용하고 **`exec` 연산만** 허용한다(`read` 등은 `ERR_VFS_PERM`).
- `ctx.domain`은 필수다. 마운트 `domains` allowlist와 맞지 않으면 `ERR_VFS_DOMAIN` (`domain_not_allowlisted`).
- 도메인 정규화:
  - 소문자 ASCII 호스트만. 포트(`:443`), URL 스킴(`https://`), 경로, 공백, IP 리터럴(IPv4) 거부 → 불일치.
  - 정확 일치 또는 **단일 라벨 와일드카드** `*.example.org`(오직 `x.example.org` 하나의 라벨만 매칭).
    `a.b.example.org`(다중 라벨), `example.org`(apex), `evil-example.org`(접미사 혼동)은 거부.
- allowlist가 빈 배열이면 **전부 거부**한다.
- **raw 이더넷/L2를 제공하지 않는 이유**: 이 계층은 논리 경로 → 능력 매핑일 뿐이며, 게스트에 패킷 소켓·Ethernet 프레임·ARP/IP 스푸핑 표면을
  열면 커널 경계가 무의미해진다. 네트워크는 호스트가 대신 수행하는 allowlist HTTP/WebSocket 프록시(`wk_host/1`의 `http.fetch` 규칙과 동일)로만 노출한다.
  `OPS`에 `raw`/`packet`/`l2` 같은 연산은 존재하지 않는다.

## 8. 단조 감쇠(attenuate) — 자식은 부모보다 넓힐 수 없다

`attenuate(parentTable, childSpecs)`는 새 자식 테이블을 만들며, 어떤 확장 시도도 **`VfsError(ERR_VFS_ATTENUATE, reason)`** 로 거부한다.

| 규칙 | 거부 사유 |
| --- | --- |
| 자식 마운트는 부모 마운트의 경계 안(같은 경로 또는 하위 경로)이어야 함 | `mount_not_covered` |
| 권한 비트: `child.perms ⊆ parent.perms` | `perm_expansion` |
| 유효 허용 연산 집합: `effectiveOps(child) ⊆ effectiveOps(parent)` (비트·`ops`·`ro`·`inject_only` 반영) | `op_expansion` |
| cap: 부모가 allowlist면 자식은 그 부분집합만(무제한 `null` 불가) | `cap_expansion` |
| `inject_only` 부모 → 자식도 `inject_only` | `inject_only_relaxed` |
| host root: 생략 시 부모 root 상속, 명시 시 부모 root와 같거나 하위. 부모가 가상(root 없음)이면 root 바인딩 불가 | `root_expansion` |
| opt-in: 부모가 opt-in이면 자식도 opt-in 유지. 부모가 비활성이면 자식도 비활성 | `optin_expansion` |
| domains: 부모 allowlist가 있으면 생략 시 상속, 명시 시 부분집합만(와일드카드는 동일 패턴만 허용) | `domain_expansion` / `domain_on_non_net_mount` |
| `ro`는 부모가 ro면 자식도 ro로 상속(완화 불가) | (비트 부분집합이 선행 차단) |
| 결정 시점: 같은 호스트 파일(가상 마운트는 같은 경로)을 부모도 허용해야 함 — 자식이 더 좁은 중첩 마운트를 빼거나 root가 링크로 벗어나도 넓어지지 않는다 | `ERR_VFS_ATTENUATE` `parent_denies` |

- root를 생략한 하위 경로 마운트는 부모 root에 **같은 상대 경로를 붙인** 디렉터리를 쓴다(부모 root 자체가 아니다).

- 자식 테이블은 부모의 **audit 훅·`realpath` 설정·`home`** 을 상속한다. 부모 테이블 자체는 변하지 않는다.
- 연쇄 감쇠(손자)도 같은 규칙이 매 단계 적용된다.
- 자식 `seq`는 자식 테이블에서 1부터 시작한다(감사 스트림은 테이블 단위).

## 9. 감사 엔트리 (`wk_vfs_mount.audit/1`)

모든 결정(`resolve`·`check`·`inject`)은 **정확히 한 줄** 기록된다.

```json
{"seq":1,"decision":"allow","op":"read","mount":"/home","path":"/home/docs/a.txt","perm":"r","cap":"fs.home","err":null}
{"seq":2,"decision":"deny","op":"write","mount":"/bin","path":"/bin/tool","perm":"w","cap":"exec.bin","err":"ERR_VFS_READONLY"}
```

| 필드 | 타입 | 규칙 |
| --- | --- | --- |
| `seq` | int ≥1 | 테이블 단위 1..N 연속 |
| `decision` | `"allow"`/`"deny"` | `ok`와 일치 |
| `op` | string/null | 요청 연산. 알 수 없는 op는 안전 토큰 형식일 때만 유지, 아니면 `null` |
| `mount` | string/null | 매칭된 마운트 경로. default-deny면 `null` |
| `path` | string/null | 정규화 경로. 경로 검증 실패면 `null` |
| `perm` | string/null | 요구 비트(`r/w/x/l/i`) 또는 `stat` |
| `cap` | string/null | 요청 cap(안전 형식일 때만). 비정상 문자열은 `null` |
| `err` | string/null | 허용이면 `null`, 거부면 `ERR_VFS_*` 코드 |

- **값·비밀값 필드 없음**(0 B). `ctx.domain`·`ctx.handle`·`value`는 감사에 들어가지 않는다.
- 엔트리는 동결(frozen)이며 `table.auditLog()` 복사본을 변형해도 테이블 로그는 불변.
- `opts.audit` 훅은 모든 엔트리마다 동결된 사본 1개를 받는다. `table.auditJsonl()`은 줄바꿈 JSONL.
- `resolve()`는 `op:"resolve"` 결정도 감사 1줄로 기록하고, `check()` 내부 해석은 추가 기록 없이 결정 1줄만 남긴다(이중 기록 금지).

## 10. 오류 코드

| 코드 | 의미 |
| --- | --- |
| `ERR_VFS_ARG` | 잘못된 인자(비문자열 경로·bad perm·deliver 누락 등) |
| `ERR_VFS_TABLE` | 마운트 spec/테이블 구성 오류(중복 경로·`ro`+`w`·`inject_only`+다른 비트 등) |
| `ERR_VFS_PATH` | 빈 경로·상대 경로 |
| `ERR_VFS_TRAVERSAL` | `..`, 역슬래시, 퍼센트 인코딩 순회 |
| `ERR_VFS_CHAR` | NUL·제어문자·제로폭/양방향·외로운 서로게이트 |
| `ERR_VFS_TOO_LONG` | 경로 길이 상한(4096) 초과 |
| `ERR_VFS_NOT_MOUNTED` | default-deny(테이블에 없음) |
| `ERR_VFS_OPTIN` | 옵트인 마운트 비활성 |
| `ERR_VFS_SYMLINK` | 심링크 탈출·루프·root 미존재/비디렉터리 |
| `ERR_VFS_VAULT` | vault inject 전용 위반(읽기/쓰기/나열/stat/핸들/alias) |
| `ERR_VFS_READONLY` | `ro` 마운트 쓰기 |
| `ERR_VFS_PERM` | 비트 부족·op 허용목록 밖·stat 불가 |
| `ERR_VFS_CAP` | cap 불일치·cap 누락 |
| `ERR_VFS_DOMAIN` | allowlist 밖 도메인·비정상 도메인 |
| `ERR_VFS_OP` | 모르는 연산 |
| `ERR_VFS_ATTENUATE` | 단조 감쇠 위반 |
| `ERR_VFS_DELIVER` | inject sink 전달 실패(메시지 은닉) |
| `ERR_VFS_NOT_FOUND` | `/bin` 미스(fail-closed) |

## 11. API 요약

```js
import {
  createMountTable, defaultMountTable, defaultMountSpecs,
  resolve, check, attenuate, resolveBin, nodePermissionFlags,
  normalizePath, domainAllowed, permBits, bitsToPerms, VfsError,
} from './vfs_mount.mjs';

const t = defaultMountTable({ home: '/data/app-home', repoRoot: '/data/repo-cache' });
const d = check(t, 'read', '/home/docs/a.txt', { cap: 'fs.home' });
// { ok:true, decision:'allow', op:'read', path:'/home/docs/a.txt', mount:'/home',
//   perm:'r', cap:'fs.home', host_path:'<real>', err:null }

const child = attenuate(t, [
  { path: '/home/work', perms: 'rl', caps: ['fs.home'] },
  { path: '/net', perms: 'x', ops: ['exec'], opt_in: true, caps: ['http.fetch'], domains: ['api.github.com'] },
]);

const h = child.issueInjectHandle({ alias: 'api_token', sink: 'http.header' });
child.inject(h.id, 'api_token', secretValue, (v) => deliverToHeader(v)); // 감사 0 B
```

- `createMountTable(specs?, opts?)` — 기본값은 `defaultMountSpecs(opts)`.
  `opts: { home, repoRoot, netDomains, enabled: ['/net'], audit: fn, realpath: true|false|fn }`.
- `table.resolve(raw)`, `table.check(op, raw, ctx)`, `table.entry(path)`, `table.isEnabled(path)`,
  `table.issueInjectHandle({alias, sink})`, `table.inject(handleId, alias, value, deliver)`,
  `table.auditLog()`, `table.auditJsonl()`, `table.auditCount()`.
- `ctx: { cap?, domain?, handle? }`. cap은 마운트에 `caps`가 있으면 **필수**다.
- `resolveBin(name, { home, appRoot, tiers, exists })` — `/bin` 4단계.
- `nodePermissionFlags(table)` — `{ read, write, allow_child_process, flags }`.

### 11.1 Node `--permission` 통합 매핑

한 테이블을 그대로 Node 24 권한 플래그로 투영한다.

| 마운트 조건 | Node 플래그 |
| --- | --- |
| `root` 있고 `r` 또는 `l` 비트(활성) | `--allow-fs-read=<root>` |
| `root` 있고 `w` 비트이며 `ro` 아님(활성) | `--allow-fs-write=<root>` |
| `x` 비트 아님(활성) 하나라도 | `--allow-child-process` |
| 가상 마운트(`/vault`, `/bus/*`, `/net`) | 파일시스템 플래그 없음 |

- 결과: 기본 테이블 + `home`/`repoRoot`면 `read: [home, repo]`, `write: [home]`만. `/bin`·`/repo`는 쓰기 플래그 0.
- 감쇠된 자식 테이블은 그대로 더 좁은 플래그가 된다(예: `w` 제거 → write 플래그 0).
- 정렬: `--permission`, 정렬된 read 플래그, 정렬된 write 플래그, `--allow-child-process` 순으로 결정론적이다.

### 11.2 `wk_host/1` 능력 매핑

| 마운트 | `wk_host/1` cap | 비고 |
| --- | --- | --- |
| `/home` | `fs.home` | 호스트 `fs.kv`(#1551)와 별개 경로면 |
| `/bin` | `exec.bin` | `exec.run` 핸들러와 연결 |
| `/vault` | `vault.inject` | #1551의 `vault.inject`와 같은 이름 |
| `/bus/audio` | `bus.audio` | `audio.mix` |
| `/bus/input` | `bus.input` | `input.bus` — vault 마스킹 입력 |
| `/bus/pty` | `bus.pty` | `pty.session` |
| `/bus/timer` | `bus.timer` | `timer.watch` |
| `/bus/trace` | `bus.trace` | `trace.span/1` |
| `/repo` | `repo.read` | 읽기 전용 |
| `/net` | `http.fetch`, `ws` | #1551 `http.fetch` 도메인 allowlist와 동일 규칙 |

## 12. C# / Kotlin 통합 로드맵 (설계만, 구현 없음)

이 PR은 **Node 24 레퍼런스 프로토타입**이다. 앱 런타임(Kotlin)과 C# 호스트는 아직 이 테이블을 호출하지 않는다.

- **Phase 1 (이 PR)**: Node 24 순수 레퍼런스 + 계약/퍼징 테스트. 외부 의존 0, `.wasm` 0.
- **Phase 2 — C# 호스트 코어**: `WkMountTable.cs`
  - `ReadOnlySpan<char>` UTF-16 스캔으로 §4 문자 검사(서로게이트·NUL·제로폭)를 할당 0으로 미러.
  - 마운트 테이블은 `FrozenDictionary<string, WkMountSpec>` + 경로 길이 내림차순 배열.
  - `Path.GetFullPath`/`FileInfo.ResolveLinkTarget`로 §5 `realpath` 경계 검사, 감사는 `Utf8JsonWriter` 고정 8필드.
  - `WkShorthandNative.cs`(#1487) P/Invoke 패턴으로 C++20 코어(필요 시)에 문자열 뷰 전달.
- **Phase 3 — Android Kotlin 호스트**: `VfsMountHost.kt` (기본 OFF)
  - 앱 시작 시 `defaultMountSpecs`에 `context.filesDir`(=`$HOME`), `repoRoot`, `netDomains`를 주입해 불변 테이블 생성.
  - `check()` 결과의 `decision`을 기존 권한 게이트(`wk_host/1` 디스패처·`wk_kernel_bus` 게이트·`ExecTool`)에 연결.
  - `/vault`는 Android Keystore 별칭을 `issueInjectHandle`로 감싸고 `deliver`에서만 복호화(감사 0 B 유지).
  - Node `--permission` 투영은 Android에서는 앱 샌드박스 권한과 `wk_host/1` cap 투영으로 대체.
- **Phase 4 — Rust/Go 호스트(선택)**: 같은 표를 JSON으로 내보내 다른 호스트 언어가 동일 결정을 재현.

## 13. 계약 테스트 범위 (`test_vfs_mount.mjs`, 349 체크)

| 절 | 내용 |
| --- | --- |
| 0 | 스키마·상수·`PERM_BITS`·`OPS`·`AUDIT_FIELDS`·`BUS_MOUNTS` 5 정렬·exports·`permBits` |
| 1 | 기본 레이아웃 11마운트·비트/caps/ro/opt-in·동결·정렬 |
| 2 | 경로 정규화(중복/`./`/후행) 및 거부(상대·빈·NUL·제어·제로폭/bidi·서로게이트·역슬래시·`..`·퍼센트 순회·길이) |
| 3 | 최장 접두사·경계 안전(`/home2`·`/busx`·`/repo2`·`/vaultx`·`/net2` 미매칭) |
| 4 | default-deny 5경로 + 감사 |
| 5 | 연산/비트 매트릭스(`/home`, `/bin`, `/repo`, `/bus`, 5버스, cap 누락·오타, unknown op) |
| 6 | `/vault` 전 연산 즉시 거부·핸들 발급/바인딩/오류·**비밀값 0 B**(감사·결과·예외 메시지) |
| 7 | `/net` 옵트인·cap·도메인 allowlist·와일드카드·suffix/port/URL/IP 거부·raw L2 op 부재 |
| 8 | 단조 감쇠(비트·cap·ops·root·opt-in·domains·inject_only·ro·연쇄·부모 불변·훅 상속) |
| 9 | 감사 8필드 순서·seq 연속·1결정 1엔트리·동결·훅·JSONL·허용/거부 err 규칙 |
| 10 | 결정론(새 테이블 두 개의 결정·JSONL 바이트 동일) |
| 11 | `nodePermissionFlags` 투영·감쇠 반영 |
| 12 | `/bin` 4단계 우선순위·미스 fail-closed·이름 검증 |
| 13 | 실제 임시 디렉터리 심링크 경계(내부 허용·외부/끊김/루프/누락 root 거부) |
| 14 | 적대적 퍼징 2,500회(결정론·무예외·금지 문자 전부 거부·경계·감사 수) + 퍼센트 순회 200회 |
| 15 | 테이블 구성 오류(중복·잘못된 비트/ops/caps/domains/audit·비테이블 인자) |

## 14. 한계 (정직)

- **레퍼런스 프로토타입**: Node 24 ESM에서만 검증했다. Kotlin 앱 런타임·C# 호스트·실제 `wk_host/1`/`wk-kernel-bus` 디스패처는 아직 이 테이블을 호출하지 않는다(§12 설계만).
- `/bin`은 호스트 파일 조회 없이 주입된 `exists` 콜백으로만 우선순위를 판정한다. 실제 앱에서는 호스트가 `runtimes/bin`·`$HOME/bin`·`$HOME/.local/bin` 존재 검사를 공급해야 하며, 세 티어 각각의 심링크 경계는 이 프로토가 강제하지 않는다.
- `/vault`·`/bus`·`/net`은 가상 마운트(`host_path: null`)로, 실제 비밀 저장소 읽기·버스 호출·네트워크 요청은 하지 않는다. `inject`는 호출자가 준 `deliver` 콜백으로만 전달한다.
- `/net` 도메인 allowlist는 DNS 재바인딩·리다이렉트 홉을 다루지 않는다(`wk_host/1` `http.fetch` 계층의 책임). 와일드카드는 단일 라벨만 매칭한다.
- `realpath` 경계는 TOCTOU(검사 후 교체)에 대한 원자적 열기(`openat2`/`O_NOFOLLOW`)를 제공하지 않는다. 검사 시점의 심링크 해석만 보증한다.
- `home`/`repoRoot` 옵션 없이 만든 기본 테이블은 호스트 경로 바인딩이 없어 심링크 검사를 하지 않는다(가상 참조).
- 감사 로그는 프로세스 메모리에만 있고 회전·파일 잠금·영속화가 없다.
- **검사와 사용 사이의 경합은 닫지 못한다**: `check()`가 허용한 뒤 경로의 디렉터리를 링크로 바꾸면 호스트가 `host_path`를 열 때 root 밖에 닿을 수 있다. 실제 배선은 열린 디렉터리 핸들 기준의 `openat2`(`RESOLVE_BENEATH`/`NO_SYMLINKS`)가 필요하다.
- **대소문자·NFC/NFD 쌍둥이**: 대소문자를 구분하지 않거나 유니코드를 정규화하는 파일시스템(macOS, Windows, Android 공유 저장소)에서는 `/home/Secret`·분해형 이름이 더 좁은 중첩 마운트를 비켜 같은 파일에 닿는다. 이런 파일시스템에서는 중첩 마운트를 경계로 쓰지 않는다.
- 두 마운트의 root가 호스트에서 서로 겹치면(경로 접두사 관계가 아닌데 같은 파일을 가리키면) 더 넓은 쪽 권한이 적용된다.
- `nodePermissionFlags`는 디렉터리 단위라 중첩 마운트의 더 좁은 권한을 표현하지 못한다.
- 감사의 `path`·`cap`은 호출자가 넘긴 문자열이다. 비밀값을 경로·alias·cap 자리에 넘기면 그대로 남는다.
- `inject`의 `deliver`는 동기 함수여야 한다. Promise를 돌려주면 `delivered:false`이며, 이미 시작된 전달은 되돌리지 못한다.
- C#/Kotlin 통합(§12)은 로드맵이며 코드·컴파일 검증이 없다(.NET SDK/Android 빌드 범위 밖).
