# npm → Codex hook regression QA
Run on Linux/macOS with Python 3, Node/npm, and a Codex CLI that supports the app-server `hooks/list` RPC. No model credentials are needed.

```sh
npm pack wkappbot-code@1.0.24 --ignore-scripts
python3 scripts/qa/npm-codex-hooks.py wkappbot-code-1.0.24.tgz --version 1.0.24
```

Use the exact tarball under test: a published version or the prepublish artifact. The test uses an isolated home/config/npm prefix, repairs incorrect and missing AppBot hooks, checks user hook/config preservation and bytewise idempotence, asks the real Codex CLI what it discovered, runs the exact installed lite hook scripts with benign synthetic inputs, and checks a 32 MiB response against a 3-second budget. It never invokes third-party or user hooks. A fresh install may show the hooks as **untrusted**; this is discovery, not proof that Codex will run them during a turn.

For a separate live smoke test, use a disposable, authenticated Codex profile on the target OS and review the three AppBot hooks with Codex's normal trust UI. Pick the cheapest enabled model from that profile and send one prompt (`Reply only OK. Do not use tools.`) with low reasoning effort and `--ephemeral --sandbox read-only`. Do not retry automatically or bypass hook trust. A reply confirms model connectivity only; verify observed hook events independently in Codex.

The official OS QA has a Linux x64 advisory step after the normal npm install. It checks the actual runner's installed hooks, then runs a real Codex CLI turn against a loopback-only scripted provider with a per-run read-back marker. No keys or real model tokens are used. Check the step's `discovery`, `selftest`, and `turn` statuses individually. The scripted turn is not evidence of trusted callbacks; to verify those, use a dedicated `--prepare-hooks` fixture, review its hooks normally in Codex, then run `--fixture`. No trust is changed by CI.
