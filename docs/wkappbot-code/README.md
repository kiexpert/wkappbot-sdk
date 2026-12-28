# Wisdom Kernel AppBot Code (`wkappbot-code`)

> **An AI coding agent built on the Wisdom Kernel (= Wisdom Reflex Driver), wired to an a11y-linked harness and A11Y QA.**
>
> Skills are its memory. Reflex guards refuse a bad tool call *before* it runs, and every refusal names the skill that fixes it.
> The lesson from each refusal is written back into a skill, so the same mistake costs less the next time.
> And it tests the way a person does: **A11Y QA** clicks and reads the real app through its accessibility tree, so a passing test means the screen works, not that a mock passed.

```bash
npm i -g wkappbot-code && wkcode install   # npm links the commands, wkcode install sets up harness, skills, core and hooks
wkcode doctor                               # one PASS / WARN / FAIL / SKIP row per part
```

The one line works in bash, zsh, cmd and PowerShell 7. In Windows PowerShell 5.1, which has no `&&`, run `npm i -g wkappbot-code; if ($?) { wkcode install }`.

Run `wkcode install` right after npm, before you start Claude Code or any other agent: npm only links the commands. The package ships no npm install script, and its automatic first-run setup happens only when you start `wkappbot-code`, `wkhippo`, `wkroot` or `wkpush`, so a machine that only uses Claude Code never gets the harness without it. `wkcode install --no-npm` skips the slowest parts (the pinned OpenCode and the other AI coding CLIs).

[![npm](https://img.shields.io/npm/v/wkappbot-code?label=npm%20wkappbot-code)](https://www.npmjs.com/package/wkappbot-code)
Published from this repository's [`npm-publish-wkappbot-code`](../../.github/workflows/npm-publish-wkappbot-code.yml) workflow, with npm provenance.

---

## 한국어 요약

**Wisdom Kernel AppBot Code(`wkappbot-code`)는 AI 코딩 에이전트(OpenCode)에 "위즈덤 커널(= 지혜반사체)"을 입힌 개발자용 배포판입니다.**

- **위즈덤 커널:** 스킬이 기억 역할을 합니다. 잘못된 도구 호출은 실행되기 *전에* 반사 가드가 거부하고, 거부할 때마다 해결 방법이 담긴 스킬 이름을 알려 줍니다. 거부에서 얻은 교훈은 다시 스킬에 새겨집니다.
- **a11y 연동 하네스:** Windows UIA, Chrome CDP, macOS AX 같은 접근성 트리로 실제 데스크톱·웹 앱을 다룹니다. 컨트롤을 **이름으로** 찾고, 화면 좌표를 쓰지 않으며, 창이 화면 밖에 있어도 동작하고, 사용자의 창 크기를 바꾸지 않습니다.
- **A11Y QA:** 사람이 하듯 실제 앱을 접근성 트리로 클릭하고 읽는 QA입니다. 그래서 테스트 통과가 곧 실제 화면이 동작한다는 뜻입니다.
- **설치:** `npm i -g wkappbot-code && wkcode install` 한 줄로 두 단계를 함께 실행하세요(Windows PowerShell 5.1에서는 `npm i -g wkappbot-code; if ($?) { wkcode install }`). npm은 명령만 연결하고, 하네스·스킬·코어·훅은 `wkcode install`이 깝니다. 자동 첫 실행 설정은 `wkappbot-code`, `wkhippo`, `wkroot`, `wkpush`를 실행할 때만 돌기 때문에, Claude Code만 쓰는 PC는 이 단계를 빼면 하네스가 없습니다. Claude Code 등 다른 에이전트를 켜기 전에 끝내 두고, `wkcode doctor`로 부품별 결과를 확인하세요. 오래 걸리면 `wkcode install --no-npm`으로 OpenCode와 다른 AI CLI 설치를 뺄 수 있습니다.
- **플랫폼:** a11y·CDP 구동은 현재 Windows에서 전부 지원합니다. Linux·macOS에서는 에이전트, 하네스, 스킬(`skill`/`file`/`suggest`)이 동작하고, a11y 구동은 준비 중입니다(아래 표 참고).

---

## (a) Why

**Models drift.** The same agent that followed a rule an hour ago skips it today, and it reports success either way. A rule written in a prompt is a *claim* the model makes about itself. A guard that only trusts the claim passes the very run it should stop.

So the guards here gate on the **falsifier**, not on the claim:

- A commit is accepted when the check it names has actually run in this session, not when the model says it ran one.
- A "done" report is accepted when the file, test or run id it names exists, not when the sentence says *done*.
- A binary or skill bundle is accepted when its bytes match the published `SHA256SUMS`, not when the download "succeeded".

A refusal is not a dead end. It names the skill that holds the fix, so the agent reads it and continues.

## (b) The Wisdom Kernel

```
            ┌──────────────────────── lesson engraved back (like / heal) ─────────────────────┐
            ▼                                                                                  │
  skills (memory) ──read──▶  agent plans a tool call ──▶  REFLEX GUARD (pre)  ──allow──▶ tool runs ──▶ result
                                                              │ refuse (exit 2)                         │
                                                              ▼                                         ▼
                                                  "blocked: read skill <id>"                 STOP GATE checks the
                                                              │                              report against evidence
                                                              └──────── agent reads the skill, retries ─┘
```

| Part | What it does |
|---|---|
| **Skills** | Versioned, searchable know-how (`wkappbot skill search <topic>`, `wkappbot skill read <id>`). The public set ships with the install. |
| **Intent lock** | A command that touches guarded ground is refused until the agent has looked up the matching skill first. |
| **Reflex guard** | The OpenCode plugin `plugin/wisdom-kernel.js` maps `tool.execute.before` onto the harness `pre` hook. Exit 2 refuses the call, with the hook's reason as the message. |
| **Stop gate** | At the end of a turn, the report is checked against what actually happened, and an unproven claim is sent back. |
| **Like / heal loop** | A reflex that carried real work gets a *like* and rises; a stale one sinks and is healed into a reference tier. Lessons are written back as short steps of the form "do X when Y". |

## (c) A11Y QA — the harness drives real apps by name

**A11Y QA** means testing the app the way a person uses it: through the same accessibility tree a screen reader sees. The a11y-linked harness:

- finds controls by **name and role** (Windows UIA/MSAA, Chrome CDP + DOM a11y, macOS AX), never by screen coordinates;
- works on windows that are **off-screen or behind** others: it is *focusless* and never steals the keyboard;
- **never resizes or moves the user's windows** to make a test pass;
- falls back UIA → Win32 messages → OCR/vision only when an app exposes no tree (owner-drawn MFC, games).

A passing A11Y QA run is a working screen, not a mocked one.

**Try it** (Windows, with the [SDK installed](../INSTALL.md)):

```bash
wkappbot a11y read "*Notepad*"                 # read every named control of a Notepad window
wkappbot a11y find "*Notepad*"                 # resolve it; prints a copy-paste '# TARGET "hwnd:0x..."' line
wkappbot a11y read "Chrome#example.com"        # a browser tab: CDP first, UIA fallback
```

**How the harness proves itself.** Each guard is proven by what it **refuses**, not by what it allows:

- A guard refuses by exit code, not by politeness: when the harness `pre` hook exits 2, the plugin throws and OpenCode never runs the tool call, and the hook's reason is shown to the agent. `wkappbot-code doctor` shows whether the plugin is wired and which harness it calls (no harness found = the plugin lets every call through, and doctor says so).
- Downloads are refused on a **sha256 mismatch**: the core binary is accepted only when it matches its `SHA256SUMS` line, and a skill bundle with the wrong hash installs nothing (`sha256 MISMATCH ... no skill was copied`).
- The **public-safety scan** fails this repository's build on any private word, personal email or owner path, and the npm package is masked and re-scanned before every publish: `bash scripts/public-safety-scan.sh skills` → `PUBLIC-SAFETY HITS 0`.
- The macOS build and its portable tests run on `macos-latest` CI ([`macos-test.yml`](../../.github/workflows/macos-test.yml)).

## (d) Install

```bash
npm i -g wkappbot-code && wkcode install   # Node 18+; also installs the command alias wk-appbot-code
```

`wkcode install` (the same as `wkappbot-code install`) is safe to re-run; let it finish before you start any agent. The first `wkappbot-code` run also finishes the setup once, but Claude Code alone never triggers it. Health check: `wkcode doctor` (one PASS / WARN / FAIL / SKIP row per part).

`install` takes `--no-npm`, `--no-bin`, `--no-harness`, `--no-skills`, `--web-harness`, `--config-dir DIR`. An existing `~/.config/opencode/opencode.json` is backed up (`opencode.json.bak-<stamp>`) and only the plugin entry is merged in; every other key you set stays. A config that is not plain JSON is left untouched, and `wkappbot-code.json` is written beside it for you to merge by hand.

**Update and config (shipped):** `wkappbot-code update` re-runs a sha-checked self-update, and `wkappbot-code config [--yes] [--project] [--set key=value]` detects, edits or generates the minimum OpenCode settings. `doctor` shows `WARN opencode-config missing model` until a model is set, for example with `wkappbot-code config --set model=<provider>/<model>`.

**Pick a model:** `opencode run -m provider/model "prompt"` for one headless turn, or `/models` inside the TUI. Keys stay in your environment; nothing is stored in git.

### Release notes

- **0.3.57 (2026-11-24):** the uninstall finishes cleanly on Windows, macOS and Linux even while the first-use setup is still running. It finds the detached setup worker by its command line when no record exists and waits for it, runs its Windows process query in a filled Windows environment (an empty query now says why), and removes the `wkroot` and `wkpush` copies a Git Bash install leaves. The SDK Windows and macOS end-to-end legs read `PASS u1-uninstall -- rc 0, state identical to before install`, 16/16.
- **0.3.56 (2026-11-23):** a first-use finish that was waiting on the setup lock cannot reinstall after an uninstall (the uninstall leaves a mark), and the setup worker no longer keeps the parent's copy of `postinstall.log` open.
- **Fixed since 0.3.0:** the reflex plugin loads in OpenCode (the plugin file exports only the plugin), `write` and `edit` of an ordinary project file pass, and the prompt arm (intent lock) and the session-start arm are wired to OpenCode events next to **pre**, **post** and **stop-archive**. A user install gets its verdict from the sh lite harness (about 10 ms per call); the full PowerShell harness (about 2–5 s per arm) runs only on a dev seat with `pwsh`.
## (e) What gets installed

| Part | What | Verified by |
|---|---|---|
| **opencode** | upstream OpenCode, pinned (`opencode-ai@1.19.5`), via `npm -g` | npm |
| **plugin** | `plugin/wisdom-kernel.js` plus its `opencode.json` plugin entry | install log |
| **core binary** | the `wkappbot` core for your platform, from this repository's latest release asset `wkappbot-<platform>`, placed at `~/.local/share/wkappbot/wkappbot` and linked as `wkappbot` | its line in the release `SHA256SUMS`; mismatch → refused |
| **harness** | the scrubbed web harness to `~/.wk-harness` (only when no local harness checkout is found) | sha256 of the bundle |
| **skills** | the latest public skills, into the core's `wkappbot.hq/skills` (read-only copy); your own edits go to `~/.wkappbot/private-skills`, a local git repo with no remote | sha256 of the bundle |

**Also changed on your machine** (know these before you install on a shared box):

- your **global git** `core.hooksPath` is pointed at the harness hooks dir (a push-owner gate);
- `~/.claude/settings.json` gets the harness lite hooks (PreToolUse, SessionStart, Stop, UserPromptSubmit), so Claude Code on this machine is guarded too;
- about 20 `wk*` helper shims land in your npm global `bin` and `~/.local/bin`.

**Which guards run.** A user install always gets its verdict from the sh lite harness: the risk floor, the intent lock and the study lock, about 10 ms per call, no PowerShell needed. When no verdict comes back at all (no harness found, a crash, a hook killed at its time budget) a call is allowed, except the risky classes, which are refused (fail-closed): `git commit --no-verify`, `git push --force`, any change of `core.hooksPath`, `rm -r` of your home, `/` or the project, and any write under `.git`. The **full PowerShell harness** (the complete guard set) runs only on a dev seat, where `pwsh` (PowerShell 7) is on PATH; install it first (for example `dotnet tool install --global PowerShell --version 7.4.6`, or your OS package) and re-run `wkappbot-code install`.

## (f) Platform matrix

| | Windows 10/11 x64 | macOS (arm64, x64) | Linux x64 |
|---|---|---|---|
| `npm i -g wkappbot-code`, agent + reflex plugin | ✅ | ✅ (full guards need `pwsh`) | ✅ (full guards need `pwsh`) |
| core binary via `wkappbot-code install` | use the [SDK installer](../INSTALL.md) | ✅ `osx-arm64` / `osx-x64` | ✅ `linux-x64` |
| harness + public skills | ✅ | ✅ | ✅ |
| `wkappbot skill` / `file` / `suggest` | ✅ | ✅ | ✅ |
| `wkappbot a11y` (read/find/click/type/...) — A11Y QA | ✅ full (UIA/Win32/OCR) | 🚧 planned (macOS AX backend under CI test, not yet a CLI verb) | 🚧 planned |
| `wkappbot cdp` / browser a11y | ✅ | 🚧 planned | 🚧 planned |

✅ live today · 🚧 planned. The matrix is updated with each release; a row is marked ✅ only once its CI job passes.

## (g) Uninstall

```bash
wkappbot-code uninstall
npm rm -g wkappbot-code
```

`uninstall` gives back what `install` changed: the global `core.hooksPath` you had before, your own entries in `~/.claude/settings.json` (only the harness hook arms and allow rules leave), the shims it added to the bin dirs, `~/.wk-harness`, `~/.wk-harness-hooks` and the `wisdom-kernel` plugin entry in `opencode.json`. It is safe to run while the first-use setup is still going (0.3.57): it takes the setup lock, waits for the detached setup worker, and removes the `wkroot` and `wkpush` copies a Git Bash install leaves; if a file is still held, the report names the holder process. It keeps opencode-ai and the wkappbot core with its skills; remove those by hand if you want them gone:

```bash
npm rm -g opencode-ai
rm -rf ~/.local/share/wkappbot ~/.wkappbot/private-skills
```

---

**Floor.** Signing, submitting and paying stay human-only, whatever the agent is asked to do.

*Maintainer note:* the registry publish runs only with the `NPM_TOKEN` Actions secret; without it the workflow logs `NPM_TOKEN not set -- registry publish skipped` and stays green.
