# wkpkg — atomic `.wasm` package manager for `exec <name>`

`wkpkg` manages the files the AppBot `exec <name>` dispatcher runs: `$HOME/bin/<name>.wasm` (then `$HOME/.local/bin`).
Pure Node 24, zero external dependencies, no `.wasm` committed here.
Every write verifies `--sha256` first, writes a temp file in the same folder, fsyncs and renames atomically; the previous verified version is archived under `.bak/` and recorded in `registry.json`.
Under the phone's Node Permission Model, where `fsyncSync` is disabled, only `ERR_ACCESS_DENIED` is skipped with a warning — other errors from syncing the file still fail the command. The folder sync after the rename is best effort for every error.

## Usage (3 lines)

```
node wkpkg.mjs install <name> <file.wasm> --sha256 <hex> [--root <dir>]   # verify -> temp -> atomic rename; previous version archived in .bak/
node wkpkg.mjs update <name> <file.wasm> --sha256 <hex> | rollback <name>  # update keeps the prev stack; rollback restores its top in <1 s
node wkpkg.mjs list [--json] | verify [<name>]                            # list: name, sha256[:12], size, prev; verify: disk vs registry (exit != 0 on tamper)
```

Default `--root` is `$HOME/bin`. Names must match `^[a-z][a-z0-9_-]{0,47}$`.

## r1806 `exec wkhush` ABI 2 → 3 without reinstalling the app

On r1806, `$HOME/bin/wkhush.wasm` is already ABI 2 and `exec wkhush` runs it. The dispatcher resolves `exec <name>` to
`$HOME/bin/<name>.wasm` on every call, so swapping that one file atomically needs **zero app reinstall**:

```sh
# on the phone, with the ABI 3 build in hand
SHA=$(sha256sum wkhush-abi3.wasm | awk '{print $1}')
node wkpkg.mjs install wkhush wkhush-abi3.wasm --sha256 "$SHA"
#   installed wkhush <sha12> (<size> bytes)
#   archived previous <abi2-sha12> -> .bak/wkhush.<abi2-sha12>.wasm
exec wkhush version                                      # ABI 3 runs from the same $HOME/bin/wkhush.wasm
node wkpkg.mjs verify                                    # exit 0 = disk matches registry.json
node wkpkg.mjs rollback wkhush                           # anything off? ABI 2 is back atomically in <1 s
```

The first `install` adopts an existing untracked `$HOME/bin/wkhush.wasm` (what a manual copy leaves behind) and records
it as `prev`, so `rollback` returns to ABI 2. After that use `update` (preserves the `prev` stack) for further swaps.

## Contract

- **Hash first**: `--sha256` (64 hex) is checked against the source before anything in the root is created or touched.
  A mismatch exits 1 and leaves an existing install byte-for-byte intact (no temp, no `.bak`, no registry write).
- **Atomic**: bytes go to `.wkpkg-tmp-*` in the destination folder → `fsync` → `rename` over `<name>.wasm`; `registry.json`
  is written the same way. `.wkpkg.lock` (created `O_EXCL`) serialises concurrent commands.
  Under the Node Permission Model (the phone's `exec node --permission`) `fsyncSync` throws
  `ERR_ACCESS_DENIED`; only that code is downgraded to skip + warning (`fsync_skipped` on stderr and
  in `--json` `warnings`), while every other I/O error still throws.
- **Size**: 1 byte .. 16 MiB — the same bound as `ExecTool.MAX_WASM_BYTES`, so an installed file is always runnable by
  `exec <name>`. Empty or larger files are refused.
- **Symlinks refused** (exit 1): source file, `<root>/<name>.wasm`, `registry.json`, `.bak/`, lock file. Nothing is
  followed or overwritten through a link.
- **Name guard**: `^[a-z][a-z0-9_-]{0,47}$` (exit 2). `../`, `a/b`, absolute paths, uppercase, leading digit/dash, dots
  and spaces are rejected before any path is built.
- **Archive**: previous bytes live at `.bak/<name>.<sha12>.wasm`; `prev` is a newest-first stack in `registry.json`.
  - `install`: fresh installs and adoption; if a module (tracked or untracked) is already at `<root>/<name>.wasm`, it is
    archived and `prev` resets to `[archived]`.
  - `update`: requires an installed module; pushes the archived version onto `prev` (dedup by sha256).
  - `rollback`: verifies the top backup's sha256/size against the registry, atomically swaps it in, pops `prev` and
    removes the consumed backup. Tampered/missing backup → exit 1, nothing changed.
  - Reinstalling the same sha256 is idempotent (`unchanged`), keeps `prev`. A tampered current file at update/install
    time is never archived (only verified bytes enter `prev`).
- **Verify**: `verify [<name>]` checks the installed file and every `.bak` entry against `registry.json`; tamper,
  missing file, non-regular file → exit 1. `--json` works for `list` and `verify`.
- **Registry**: `<root>/registry.json`, schema `wkpkg/1`:
  `{schema, updatedAt, modules: {name: {name, sha256, size, installedAt, updatedAt, prev: [{sha256, size, file, installedAt, archivedAt}]}}}`.
  `sha256` values are normalized to lowercase on load (an uppercase hex entry in the registry still
  verifies and rolls back). A corrupt or symlinked registry is rejected, never overwritten.
- **Exit codes**: `0` ok, `1` operation/verification failure, `2` usage / invalid name / invalid arguments.

## Tests

```sh
node experiments/wkpkg/test_wkpkg.mjs
```

Node 24, no dependencies: 42 contract tests — install / hash-mismatch no-write / update stack / rollback (<1 s) /
tamper detection (current, `.bak`, missing) / 5 path-escape families / symlink guards (target, source, registry, `.bak`)
/ `--json` parsing / `$HOME/bin` default root and the `exec <name>` path contract (including the r1806 untracked
ABI 2 → 3 swap and rollback at the same path) / redteam regressions: `--permission` fsync fallback warning and
uppercase `registry.json` sha256 normalization.

Under `node --permission --allow-fs-read=* --allow-fs-write=<tmp>/*` the suite drives the real CLI in-process
(child processes and `fs.symlink` are denied), the symlink fixture tests print `# SKIP`, and the run still exits 0
(0 fail).

## Files

| File | Contents |
|---|---|
| `wkpkg.mjs` | CLI (`install`, `update`, `rollback`, `list`, `verify`), Node 24 only |
| `test_wkpkg.mjs` | Contract tests; builds tiny wasm fixtures in temp dirs, no binaries committed |
| `README.md` | This document |
