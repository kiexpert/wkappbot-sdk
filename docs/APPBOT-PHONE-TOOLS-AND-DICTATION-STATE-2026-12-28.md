# AppBot phone built-in tools and dictation state — field notes from 2026-12-28 (KST)

Read-only field notes taken on the owner's Android phone through the AppBot MCP gateway
(`https://wkappbot-mcp.kiexpert.workers.dev/mcp`) on 2026-12-28 07:39–07:47 KST, and from the
public repository `kiexpert/wkappbot-sdk` at `main` commit `953c60d` (PR #1437).

Companion skills (3-tier sets):

- `appbot-phone-builtin-tools` (+ `-howto`, `-ref`)
- `appbot-dictation-engines-and-language-pass` (+ `-howto`, `-ref`)

Earlier connection rules (owner pairing code, session gates) are in
[`APPBOT-MCP-CONNECTION-LESSONS.md`](APPBOT-MCP-CONNECTION-LESSONS.md) and the
`appbot-mcp-pairing-and-session-gates` skill set; this document does not repeat them.

## 1. Installed build and tool inventory

| Item | Measured 2026-12-28 07:39–07:47 KST |
| --- | --- |
| MCP `initialize` serverInfo | `appbot-android` `7.14.657.1655` |
| `core_status` | `coreVersion` 7.14.657.1655, `coreOrigin` installed, `lastCheck.outcome` uptodate, shell `wksh`, python 3.14.11, node 24.24.0 |
| `apk_update_status` | installed 1655 = latest 1655, `mcpInstallEnabled: true`, `installPhase: IDLE`, last check 2026-12-28 07:19 KST |
| Earlier same day (02:43 KST) | 7.14.649.1629 — the phone was updated before this check |
| `tools/list` | **150 tools** (was 148 earlier the same day) |

Tool counts by name prefix (150 total):

| Prefix | Count | | Prefix | Count |
| --- | --- | --- | --- | --- |
| github | 77 | | ime | 4 |
| a11y | 21 | | kakao | 4 |
| browser | 8 | | session | 4 |
| saf | 6 | | apk | 3 |
| app | 5 | | core | 2 |
| ai | 5 | | perm | 2 |
| task | 2 | | singles | 7 |

The 7 single tools: `wkappbot_cli`, `global_action`, `open_portal`, `dictation_status`, `intent`,
`speak`, `code_wait`.

### 1.1 PR #1435 is live in this build

PR #1435 (`feat(android-appbot): browser_snapshot and browser_act, screenshot refusal`) merged
2026-12-27T20:05:18Z = 2026-12-28 05:05 KST. The installed build lists **8** `browser_*` tools:
`browser_open`, `browser_eval`, `browser_screenshot`, `browser_snapshot`, `browser_act`,
`browser_type`, `browser_click`, `browser_need_human` — the two new ones are `browser_snapshot`
and `browser_act`, matching the +2 tool count.

Observed on a public page (`https://example.com/`):

- `browser_open` → `{"ok":true,"result":{"url":"https://example.com/","finished":true,"status":200,"title":"Example Domain","hasTextarea":false}}`
- `browser_snapshot {}` → `lines` with one entry: `{"disabled":false,"label":"Learn more","ref":"e1","role":"link","value":""}`; title and url included. Headings and paragraphs are not listed — only visible links, buttons and fields.
- `browser_act {"op":"expect","kind":"text","value":"Learn more","timeoutMs":3000}` → `seen`, waitedMs 0.
- `browser_act {"op":"expect","kind":"url","value":"example.com","timeoutMs":3000}` → `seen`, waitedMs 1.
- `browser_act {"op":"expect","kind":"text","value":"Example Domain","timeoutMs":3000}` → `not_seen`, waitedMs 3018 (that string is the page title, not body text).
- `browser_act {"op":"bogus"}` → refusal `{"ok":false,"error":"unknown op: bogus; use click, type, press, scroll or expect"}`.
- `browser_act {"op":"click","ref":"e1"}` → `{"ok":true,"ref":"e1","x":206,"y":625}` and the page navigated to `https://www.iana.org/help/example-domains` (title `Example Domains`).
- **Delta timing:** `browser_snapshot {"delta":true}` called immediately after the click still returned `{"added":[],"changed":[],"removed":[],"delta":true,"title":"Example Domain","url":"https://example.com/"}` (pre-navigation). A following `browser_eval` showed the new URL, and the next full snapshot listed the new page's refs `e1`…`e10`+. Do not read a first post-click delta as proof that the click failed; wait with `expect` kind url or re-read.
- `browser_screenshot {}` → `{"ok":true,"result":"iVBORw0KGgo..."}` (base64 PNG). Screenshot refusal on a password, one-time code or card field is in PR #1435; not re-tested here because no sensitive page was opened.
- `browser_eval {"js":"..."}` returns the JSON-encoded value.

### 1.2 GitHub tools — 38 implemented, 39 placeholders

- Implemented (answered on 2026-12-28): `github_fetch_issue` (#1432), `github_fetch_pr` (#1434 open, #1435 merged), `github_get_repo`, `github_search_issues`, `github_fetch_file` (`README.md`), `github_list_pr_changed_filenames` (#1435), `github_list_recent_issues`, `github_fetch_commit`, `github_fetch_pr_patch`, `github_fetch_pr_file_patch`, `github_fetch_pr_comments`, `github_fetch_issue_comments`, `github_search_prs`, `github_search_commits`, workflow/check reads, and the write tools (`github_create_issue`, `github_create_pull_request`, `github_add_comment_to_issue`, …).
- Placeholders: `android-appbot/app/src/main/java/**/appbot/GitHubPendingTools.kt` lists **39** names that answer `{"ok":false,"error":"not_implemented","tool":"<name>"}`. Probed and confirmed: `github_list_installations`, `github_list_installed_accounts`, `github_get_profile`, `github_get_user_login`, `github_list_repositories`.
- Strict schemas: every `github_*` tool sets `additionalProperties: false`. `github_list_recent_issues {"repository_full_name":"kiexpert/wkappbot-sdk","topn":2}` answered `TOOLERROR invalid_arguments`; the schema declares `top_k`, and the same call without `topn` returned the issue list.
- Auth model (source): `GitHubReadRouter.kt` runs every read **anonymously first** (public GitHub API) and falls back to the paired owner enrollment only when the anonymous call is refused. `GitHubAccess.kt`: a write needs the release build, a paired MCP session, and the owner's GitHub sign-in for the exact repository on the second tab. Earlier evidence 2026-12-27: `github_create_issue` returned `{"error":"github_no_matching_current_enrollment"}` while reads worked. No GitHub write was attempted on 2026-12-28.

### 1.3 Owner Git (wkappbot_cli `git` verbs)

`wkappbot_cli ["git"]` lists (answered by the app, not the core):

```
git login | branch-create [BRANCH] | file-write FILE CONTENT | file-edit FILE OLD NEW | commit FILE MESSAGE | push [BRANCH]
git actions status|wait OWNER/REPO RUN_ID [--expect-sha SHA]
git pr search OWNER/REPO QUERY [--state open|closed|all] [--limit N]
```

- `wkappbot_cli ["git","login"]` → `{"ok":false,"state":"owner_approval_required","error":"<Korean message: sign in to GitHub on the second tab of the AppBot app>"}`. Owner opt-in has not happened; writes are blocked at that gate. (The 2026-12-27 note recorded `state: not_enrolled`; this build words the same gate as `owner_approval_required`.)
- `wkappbot_cli ["git","pr","search","kiexpert/wkappbot-sdk","browser_snapshot browser_act","--state","all","--limit","5"]` → works anonymously; returned PR #1435 (`total_count: 1`).

### 1.4 CDP seam (virtual ports, data pages only)

- `wkappbot_cli ["cdp","ports"]` →
  `{"ok":true,"network":false,"ports":[{"port":9221,"slot":1,"tabId":"sdk","dataPage":false}],"note":"virtual cdp:<port> handles for in-app WebView slots; no debugging socket is opened; verbs reach data:text/html pages only"}`
- `cdp eval` on slot 1 → `{"ok":false,"error":"the cdp seam serves data:text/html pages only (slot 1 is not one)"}` (slot 1 is the SDK tab).
- Round trip in a numbered tab:
  - `wkappbot_cli ["cdp","open","data:text/html,%3Ctitle%3Eprobe%3C/title%3E%3Ch1%20id%3Dt%3Ecdp%20probe%3C/h1%3E","--tab","2"]` → `{"tabId":"web-2","slot":2,"created":true,"finished":true,"title":"probe"}`
  - `wkappbot_cli ["cdp","eval","document.getElementById('t').textContent","--tab","2"]` → `{"ok":true,"slot":2,"result":"cdp probe"}`
  - `cdp ports` → added `{"port":9222,"slot":2,"tabId":"web-2","dataPage":true}`
  - `wkappbot_cli ["cdp","close","--tab","2"]` → `{"ok":true,"slot":2,"closed":true}`
- Raw spaces in the data URL are refused: a Korean message says the URL has a space or control character and to encode it like `%20`.
- Source: `CdpAdapter.kt` (`PORT_BASE = 9220`, `isDataPage` only `data:text/html`); `BrowserController.kt` (`target(..., dataOnly)` refuses any other page).

### 1.5 Dictation status (read-only)

`dictation_status {}` at 07:44 KST: `engine_available: true`, `phase: active`, `model_status: active_verified`,
`whisper_review_mode: active`, `archive_status: ready`, `latest_count: 9`, `review_count: 9`,
`ime_count: 0`, `native_variant: dotprod`, `capture_queue.pressure: keeping_up`, `dropped_frames: 0`.
Never opens the microphone.

## 2. Dictation recognizer structure (source, main `953c60d`)

### 2.1 Whisper final — `android-appbot/app/src/main/cpp/dictation/bridge.cpp`

- Pinned whisper.cpp **v1.9.6** (`android-appbot/DICTATION-LIVE-PROGRESS-QA.md`: commit
  `96ec4d9823e9d0211944172da35f9f29134af990`; `android-appbot/scripts/dictation-native/README.md`).
- `decode()`: `whisper_full_default_params(WHISPER_SAMPLING_GREEDY)`; `p.n_threads=2`;
  `p.language="ko"`; `p.translate=false`; `p.no_context=true`; `p.no_timestamps=true`;
  `p.greedy.best_of=1`; `p.abort_callback=DecodeBudget::abort`; bounded `p.audio_ctx`.
- The two-thread / one-sample settings come from PR **#1430** (`fix(android-appbot): slow sentence
  reads: two threads and one sample per re-read`, merged 2026-12-27T18:57:35Z, all checks green).
  The source comment records: beside the live engine a 1 s decode took 32 s with four threads and
  1.7 s with two (1.0 and 1.1 s on idle cores). No `max_tokens` is set.
- VAD context: `n_threads=1`, `use_gpu=false`.

### 2.2 SenseVoice window — `android-appbot/app/src/main/cpp/dictation-stream/window.cpp`

- JNI for `DictationWindowNative`: one whole clip through the **sherpa-onnx offline C API**.
- `create()`: `sense_voice.model=<model>`, `sense_voice.language="ko"` (fixed),
  `sense_voice.use_itn=1`, `tokens=<tokens>`, `num_threads=<threads>`, provider `cpu`,
  `decoding_method="greedy_search"`, 16 kHz / 80-dim features.
- `decode()`: clips over 480000 samples return null; result tokens whose text starts with `<|` are
  skipped; output lines are `startSeconds<TAB>token`; `speech = !r->lang || strcmp(r->lang, "<|nospeech|>") != 0`.
  **`r->lang` is read only for that check and `r->event` is never read** (no reference in the file).
- Kotlin side: `LiveWindowAsr.kt` re-decodes the utterance so far on its own worker executor, hands
  over only the newest answer, and rests after a decode for as long as it took (at most 1 s). A
  quietest-level gate keeps it from reading in pure noise. `DictationStreamEngine.kt` loads
  `wk_dictation_stream` only when the libraries and four pinned model files exist; otherwise the
  earlier Whisper preview stays.

### 2.3 Owner design rule (2026-12-26)

Recorded from the owner's instruction:

1. **Korean and English keep separate threads and separate fixed-language passes** — do not merge
   them into a single `auto` pass.
2. **No LLM on the real-time path.**

The repository state matches the fixed-pass half: both engine configs pin `ko`, and every
early-LID entry in `experiments/whisper-domain/RESEARCH_JOURNAL.md` ends with
**"No automatic switch."**

Measured context to cite (host experiments, not phone acceptance; all from the journal):

- HiKE mixed 8 real utterances, 237 normalized MER units: forced-ko greedy/beam 312/198 errors
  (131.65/83.54%) vs auto 94/96 (39.66/40.51%); the whole gain is one EN-dominant utterance
  (ordinal 545: 221/19 → 3/19); the four Korean-dominant utterances are identical.
- Native host path: English forced-ko caption disagreement 16/28, 28/28, 28/28 at 1.0/1.5/2.0x;
  host RTF 5.22/3.24/3.22; worst single JNI 37.711 s. Korean 1.0/1.5/2.0x CER 5/9/14 of 78 chars.
- Early LID classifier: median 0.876 s vs 6.493 s for 1500 frames (7.41x); 9 correct of 11
  pure-language conditions; all short/silence/noise conditions abstained.

A proposal to reuse `r->lang` (language hint) or `r->event` (BGM/laughter gate) is **analysis,
not shipped behaviour** — and must stay opt-in behind the default `ko` path with host measurement
first.

## 3. PR state snapshot — 2026-12-28 (gh pr view, `kiexpert/wkappbot-sdk`)

Open `dot/` PRs (4):

| PR | Head | Mergeable / state | Failing checks | Title |
| --- | --- | --- | --- | --- |
| #1413 | `dot/stream-current-route-diagnostics-20261227` | CONFLICTING / DIRTY | 2: `dictation_status while speech plays (x86_64, API 34)`, `Two voices, light and dark pictures of the live rows (x86_64, API 34)` | Expose bounded current-route stream recognition diagnostics |
| #1415 | `dot/rank15-advisory-module-base` | MERGEABLE / BLOCKED | 1: `Two voices, light and dark pictures of the live rows (x86_64, API 34)` | Separate aligned Rank15 advisory recognition module (disabled) |
| #1418 | `dot/per-track-final-foundation` | MERGEABLE / BLOCKED | 0 of 34 | Add bounded per-track final recognition foundation (legacy default) |
| #1420 | `dot/rank15-espeak-observation-archive` | MERGEABLE / BLOCKED | 2: `selftest_sidecar`, `script_selftest` | Add eSpeak-only synthetic Rank15 observation archive (overlaps merged #1426) |

Merged `claude/` PRs (UTC, all green):

| PR | Merged at | Title |
| --- | --- | --- |
| #1416 | 2026-12-27T09:40:56Z | fix(android): live words for quiet sound, no empty correcting rows |
| #1422 | 2026-12-27T13:13:13Z | Android dictation: keep the speaker number on a finished sentence |
| #1426 | 2026-12-27T16:01:24Z | Android: package the Rank15 observation archive (1420 with its checks fixed) |
| #1428 | 2026-12-27T17:36:35Z | Live rows: closing marks, one row per sentence, no lost words |
| #1430 | 2026-12-27T18:57:35Z | fix(android-appbot): slow sentence reads: two threads and one sample per re-read |
| #1435 | 2026-12-27T20:05:18Z | feat(android-appbot): browser_snapshot and browser_act, screenshot refusal |
| #1437 | 2026-12-27T20:56:07Z | fix(android-appbot): name the sender on the local road and tell expired from unknown (`main` = `953c60d`) |

Related open PR: #1434 (`skill/appbot-mcp-pairing-and-session-gates`) — OPEN, MERGEABLE, BLOCKED,
0 failing checks of 43; its content (owner pairing code, session gates) is not repeated here.

## 4. Recurrence checklist

- [ ] Check `core_status` + `apk_update_status` + `tools/list` before claiming a merged PR is live on the phone.
- [ ] Never retry a `not_implemented` GitHub tool; use an implemented one or `gh`.
- [ ] Never loop an enrollment refusal (`github_no_matching_current_enrollment`) or an owner-Git `owner_approval_required`; use the authenticated `gh` CLI and verify with `github_fetch_issue` / `github_fetch_pr`.
- [ ] Probe browser pages on public URLs only; never open sensitive screens; honor `browser_need_human` and screenshot refusal.
- [ ] After a `browser_act` click, wait for the URL (or re-snapshot) before trusting a delta.
- [ ] Percent-encode `data:text/html` URLs for `cdp open`; close the `cdp` tab when done.
- [ ] Dictation: never merge Korean and English into one auto pass; no LLM on the real-time path; default `ko` stays unless measured; cite journal numbers with their host/phone evidence label.
- [ ] Zero-leak rule: no tokens, pairing codes, or personal data in logs, docs, or commits.

## 5. Source evidence

| Fact | Source |
| --- | --- |
| browser tools and slots | `android-appbot/app/src/main/java/**/appbot/BrowserTools.kt`, `BrowserController.kt` |
| CDP virtual seam, data-only | `CdpAdapter.kt`, `BrowserOpenRoute.kt` |
| GitHub pending names | `GitHubPendingTools.kt` |
| GitHub read routing / enrollment | `GitHubReadRouter.kt`, `GitHubAccess.kt`, `GitHubWriteTools.kt`, `GitHubOwnerAuth.kt` |
| Owner Git verbs | `OwnerGitCliDispatch.kt`, `HostCliVerbs.kt` |
| Whisper parameters | `android-appbot/app/src/main/cpp/dictation/bridge.cpp` |
| SenseVoice window | `android-appbot/app/src/main/cpp/dictation-stream/window.cpp` |
| Worker model | `android-appbot/app/src/main/java/**/ui/LiveWindowAsr.kt`, `DictationStreamEngine.kt`, `DictationWindowEngine.kt` |
| Journal numbers | `experiments/whisper-domain/RESEARCH_PLAN.md`, `RESEARCH_JOURNAL.md` |
| whisper.cpp pin | `android-appbot/DICTATION-LIVE-PROGRESS-QA.md`, `android-appbot/scripts/dictation-native/README.md` |
