# tools/wkjs -- the JavaScript harness (strangler port of the PowerShell guards)

Owner order 2026-11-06: port the PowerShell harness to JavaScript guard by guard, behind this layer, so a customer
runs ONE install script and the harness works with no pwsh. CommonJS, zero npm dependencies, node >= 18.
A PowerShell interpreter in JS is allowed only for the minimal subset a specific port proves it needs; the default is
translation.

| file | role | owner |
|---|---|---|
| `contract.js` | `wkLap`, `readHookInput`, `runGuards`, the risk floor (`riskClass` reused from `wkappbot-code/lib/wk-hook.js`) | ROOT A |
| `hub.js <event>` | reads stdin, runs `registry.json` for the event (`--authoritative`, `--js-only`, `--shadow`) | ROOT A |
| `registry.json` | guards per event with mode `shadow`, `js` or `off` | rows: any guard author |
| `build-corpus.js` | parity corpus `corpus/<tag>.jsonl` from `history/**/*.jsonl` | ROOT A |
| `parity.js` | runs each guard over its corpus, `RESULT <guard> N/N` | ROOT A |
| `selftest.js` | the core proven by what it refuses, `RESULT N/N` | ROOT A |
| `guards/<event>/<name>.js` | one guard module | guard author |
| `oracle/<name>.ps1` | the ps1 side of one guard for `parity.js --against-ps1` | guard author |

## A guard module

```js
'use strict';
const { wkLap } = require('../../contract');
module.exports = {
  name: 'heart-v2-knowledge', event: 'pre', tag: 'heart-v2', order: 10,
  check(ctx) {
    wkLap('heart-v2-knowledge: check');            // FIRST executable line of EVERY named function (owner 2026-09-14)
    if (refuses(ctx.command)) return { verdict: "deny", text: "[heart-v2] block by 'knowledge': ..." };
    return { verdict: "allow" };                    // write BOTH branches with the literal "allow"/"deny" strings
  },
  onDeny(ctx, denial) {},                           // optional: runs after any counted refusal (fail-open)
};
```

`ctx` = `{event, input, cwd, sid, agentId, isSubagent, repoRoot, toolsRoot, toolName, toolInput, command, filePath,
ledger(sid), wkLap}`; parity runs add `{parity: true, caseState, caseId}`. `ledger(sid)` reads and writes
`<repo>/.tmp/wkjs-ledger/<sid>/` (never shared OS temp). Verdicts: `allow`, `deny` (refuse, exit 2, text on stderr),
`context` (allowed; text shown to the model as additionalContext), `grant` (allow and skip every later guard -- the
emergency-edit door). A throw, a timeout (900 ms) or garbage ALLOWS. The SDK CI negative proof swaps every
`"allow"`/`"deny"` literal in the first registered guard file and expects parity to turn RED, so both branches must
use those literals.

## Registry row

```json
{"name": "heart-v2-knowledge", "path": "guards/pre/heart-v2-knowledge.js", "mode": "shadow", "tag": "heart-v2",
 "ps1Tag": "heart-v2", "order": 10, "oracle": "oracle/heart-v2.ps1", "corpus": "corpus/heart-v2.jsonl",
 "ps1Source": ["tools/wkharness-heart-v2.ps1"]}
```

Flip `mode` to `js` only after `parity.js --against-ps1` is 100% on windows-latest and macos-latest (SDK CI job
`wkjs-parity`, ROOT C). Do not delete a `.ps1` until then.

## Oracle protocol

`<host> -NoProfile -NonInteractive -ExecutionPolicy Bypass -File oracle/<name>.ps1 -CorpusFile <jsonl> -RepoRoot <repo>`
reads one case per line (`id`, `tool_name`, `tool_input`, `input` = the exact hook payload the JS side sees, optional
`state`) and prints one line per case: `VERDICT <case-id> <allow|deny>`. It must load the REAL ps1 guard code from
`tools/` (dot-source, never a copy), set up the same state the JS side reads, and print nothing that contains a payload.

## Dispatcher (`.claude/hooks/wkharness-run.sh`)

* no PowerShell (or a `.wk-user-install`): the lite floor `tools/wkharness-lite.sh` first, then `hub.js <event> --authoritative`.
* PowerShell present: `hub.js <event> --js-only` (only guards flipped to `js`), then the ps1 hub (the verdict), then
  `hub.js <event> --shadow --ps1-rc RC --ps1-stderr FILE` detached, appending to `.tmp/wkjs-shadow.jsonl`.
