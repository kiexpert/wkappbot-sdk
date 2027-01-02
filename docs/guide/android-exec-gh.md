# `exec gh` with the saved sign-in

The token never enters the gh process. gh gets a placeholder and speaks plain HTTP to a socket file in the run's private
folder (`http_unix_socket`); the app adds the token outside it and answers only the gh process of that call.

The sign-in is added only for `api.github.com` and `uploads.github.com`. A request for another host, such as where a
log or a download redirects to, goes on without it. With the sign-in, anything gh starts `git` for (`repo clone`,
`pr checkout`, git over https) does not work: gh has no other program on its `PATH`, and the placeholder opens nothing.

A command classified as only reading signs `GET`, `HEAD` and a GraphQL query, nothing else.

Refused at the socket, whatever words the command used: `DELETE` calls, forced ref updates, and GraphQL mutations that
delete or move refs. Writes need the same owner approval as the `github_*` tools before the sign-in is given at all.

Checked on a Linux host with the shipped gh version (`scripts/gh-socket-proof.py`); not yet run on a phone.

## Calling it from MCP

Send an **array** of strings in `args` (the parameter is `args`, not `argv`):

```json
{"name":"wkappbot_cli","arguments":{"args":["exec","gh","pr","list","-R","kiexpert/wkappbot-sdk","--json","number,title,url","--limit","30"]}}
```

- `-R owner/repo` (or `--repo`) names the repository. gh runs in the work folder
  (`workDir` in the answer, `/data/user/0/kr.kivilab.appbot/files/work/home/work`); there is no checkout and no `git`
  on gh's `PATH`, so repository inference from the current directory does not happen.
- The bundled `gh` and the Owner Git verbs (`wkappbot_cli {"args":["git",...]}`) require typed string argv. A single
  quoted string for `git` is refused with the array form to send (`{"args":["git","status"]}`).
- Reads (`pr view`, `pr list`, `issue view`, `run view`, `api` GET, ...) use the saved sign-in when the paired Owner Git
  repository covers the repository; writes (`pr create`, `pr comment`, `api -X POST`, ...) need the same owner approval
  and enrollment as the `github_*` tools.
- `wkappbot_cli` is not a shell: `exec gh ... --body-file -` (stdin) cannot be fed, and pipes/redirects belong in
  `exec bash -c "..."`, which has no GitHub token. See "Long bodies and comments" below.

## Output size and the budget

Every read tool result passes through the output budget (`OutputBudget` and the core's `budget-core.js`):

| call | default budget |
| --- | ---: |
| most `wkappbot_cli` calls | 6,000 B |
| `wkappbot_cli exec gh ... --json` / `--jq` / `--template`, or `gh api` | 48,000 B (`OutputBudget.GH_JSON_DEFAULT`) |
| `a11y_tree` | 48,000 B |

An explicit MCP `budget` (200..4,000,000) and `keep` (terms to keep first) always win over the default. The default is
48,000 for gh JSON/API answers because that output is a machine contract the caller parses: measured 2027-01-02 on
7.14.1004.2303, `gh pr list --json number,title,url --limit 30` was 6,453 B and lost its tail at the 6,000 default.

When an `exec` answer still exceeds the budget, the answer is one JSON envelope (`ok`, `exitCode`, `stdout`, `stderr`,
`stdoutTruncated`, `stderrTruncated`, `workDir`, ...) and each stream is cut on its own:

- a JSON `stdout` stays valid JSON: items/strings are shortened in place and the core adds its cut marker (`_budget`
  on an object, a trailing `{cut, hint}` item on an array; `hint: "pass budget=<bytes> or keep=[terms] for more"`), so
  `JSON.parse(stdout)` still works;
- a plain text `stdout` gets the core's `[budget: kept ... parts, dropped ... bytes; pass budget=<bytes> ...]` footer;
- the envelope sets `stdoutTruncated: true` (or `stderrTruncated: true`) when that stream was cut.

Before this change the whole envelope text was cut as one string: `stdout` ended mid-token (`…[+1592]`), a JSON parser
failed on it, and the envelope still said `stdoutTruncated: false`.

## Long bodies and comments (`--body-file`)

`exec gh` runs in the work folder, so a file written there is readable by gh. For a long Korean body, do not paste it
into the gh argument list; write it to a file first and pass the relative path:

1. Base64-encode the UTF-8 body (only `A-Za-z0-9+/=` — nothing to escape inside the JSON string).
2. Write it into the work folder (this is `workDir`, the same folder `exec gh` runs in):

   ```json
   {"args":["exec","python3","-c","import base64;open('pr-body.md','wb').write(base64.b64decode('...'))"]}
   ```

   `python3 -c` runs in `workDir`; `exec python3 -c` is limited to 30 s and the code text is judged by the harness.
3. Pass the file to gh:

   ```json
   {"args":["exec","gh","pr","create","-R","kiexpert/wkappbot-sdk","--head","feat/x","--base","main","--title","...","--body-file","pr-body.md"]}
   ```

   The same `--body-file` was measured with `gh pr comment <n> -R owner/repo --body-file <file>` (comment 8303388012 on
   #1823, 2027-01-02) and takes the same form for `gh issue comment <n>`. `gh pr create` is the exception: see the last
   section.

The `Spec:` / `- App Name` / `Ref:` PR-body check (`GhPrBodyRule`) guards the named tools (`github_create_pull_request`,
`github_update_pull_request`, and `wkappbot_cli git github pr-create|pr-update`). A typed `exec gh pr create --body-file`
posts the file as written, so put those three lines in the file yourself to keep `pr-duties` green.

## `wkappbot git status` sign-in fields

`wkappbot_cli {"args":["git","status"]}` never prints a token. The sign-in facts mean:

| field | values | meaning |
| --- | --- | --- |
| `signInLasts` | `never_expires`, `renews_itself`, `ends_within_8_hours` | how long the saved sign-in lasts |
| `hasRefreshToken` | `true` / `false` | whether a refresh token is stored |
| `refreshState` | `not_needed`, `ready`, `renewed`, `pending`, `refused`, `missing` | what the refresh token state is |
| `refreshNote` | text | present with `not_needed`: this sign-in never expires, so no refresh token is needed |
| `expiresAt`, `refreshExpiresAt`, `lastRenewedAt` | epoch ms | present only when they apply (never for `never_expires`) |

`signInLasts: "never_expires"` with `hasRefreshToken: false` is **not** an expiring sign-in. Measured 2027-01-02 on
7.14.1004.2303 the same status printed `refreshState: "missing"`, which read like a sign-in about to lapse; a sign-in
without an end now prints `refreshState: "not_needed"` with the note. `missing` is only for a sign-in that has an end
and no refresh token.

## Common input mistakes and what the tool now answers

| sent | answer |
| --- | --- |
| `{"argv":["exec","gh",...]}` | names `args` and gives `{"args":["exec","gh","pr","list","-R","owner/repo"]}` |
| `{"args":"git status"}` | git verbs need an array: `{"args":["git","status"]}` (one quoted string is not accepted for git) |
| `{"args":["core","status"]}` | core status is the `core_status` MCP tool (`{}`); `wkappbot_cli {"args":["version"]}` for versions |

## Implemented and pending `github_*` tools (7.14.1004.2303 + two changes)

`tools/list` first published 80 connector `github_*` tools: 51 implemented, 29 placeholders answering
`not_implemented`. The first change implemented four writes (`github_add_issue_labels`, `github_remove_issue_label`,
`github_update_issue_comment`, `github_reply_to_review_comment`); the second implements eleven more
(`github_update_review_comment`, `github_add_issue_assignees`, `github_remove_issue_assignees`,
`github_lock_issue_conversation`, `github_unlock_issue_conversation`, and the six reaction writes on issue comments,
PRs and PR review comments). 14 placeholders remain:

- review threads: `github_resolve_review_thread`, `github_unresolve_review_thread`, `github_dismiss_pull_request_review` (3)
- automation: `github_enable_auto_merge` (1)
- repository/installation listing and search: `github_search`, `github_fetch`, `github_download_user_content`,
  `github_get_users_recent_prs_in_repo`, `github_list_installations`, `github_list_installed_accounts`,
  `github_list_repositories_by_affiliation`, `github_list_repositories_by_installation`,
  `github_search_installed_repositories_streaming`, `github_search_installed_repositories_v2` (10)

Already implemented and unchanged: PR create/update/merge/draft/ready/review/reviewers/label, issue create/update,
comments, PR/issue/commit/workflow-run/workflow-job/job-log/artifact/status reads, PR diff/patch/file patch, review
threads, repo/file/commit/search reads, profile/org/repo reads, watch registry.

The connector names have no release tool, so the second change adds two local read tools (also in
`android-appbot/scripts/mcp-tools-contract.json`): `github_list_releases` (paged `GET /repos/{repo}/releases`) and
`github_get_release` (the latest published release, or `tag` for one release). `exec gh release ...` still works.

## Payload text is masked for the harness (not judged as shell syntax)

A typed argv (`wkappbot_cli` `args` array) is not a shell line, but the harness reads the line the app builds from it
as one. Its pinned reader drops single quotes before its rules run, so text inside a quoted argument was read as shell
syntax: a file with more than ten `{a, b}` groups refused `wkappbot git file-write` / `file-edit` and a long
`exec gh ... --body` with `a brace expansion too large to read` (live 2027-01-02: a 1 KB `exec gh pr edit --body` with
twelve `{a,b}` groups got "WKAppBot harness refused", the same body without them reached gh). `CommandPayload` now
replaces only payload text with a short marker (`appbot-text-<bytes>`) in the line the gate judges:

- `git file-write FILE CONTENT`, `git file-edit FILE OLD NEW`, `git commit FILE MESSAGE`: the text arguments;
- `exec gh`: the values of `--body`, `--title`, `--notes`, `--comment` (and `-b`/`-t`/`-n` where they mean body, title
  or notes, attached or not; nothing after `--` is read as a flag). Every `gh api` `-f`/`-F` field stays as written,
  because the risk floor reads them (`query=...`, `force=true`, the route): for a long `gh api` text use
  `-F body=@file.md`, `--input`, or the matching `github_*` tool;
- a `github_*` write body: the text fields (`body`, `comment`, `title`, `message`, `review`, `notes`, `commit_title`,
  `commit_message`) and only each inline review comment's `body` (its `path`/`line` stay).

Every command word, flag, path, repository, number, label, `sha` and `force` stays as it was, the real arguments are
what the app runs, and the same gh risk floor still refuses a repository/ref delete or a forced ref update.

## Monitoring and scheduled checks without the container `gh`

After the Pickle GitHub connection is disconnected, `git` and `gh` inside the agent container have no GitHub credential
(2027-01-02: `git ls-remote` is refused with `auth_required`; `gh api` cannot sign in). A scheduled `check.sh` that calls
`gh api` therefore fails. The routes that still work:

1. **Unauthenticated public reads** (no token; 60 requests/hour per IP for REST; measured HTTP 200 on 2027-01-02):
   `curl -sS https://api.github.com/repos/kiexpert/wkappbot-sdk/pulls?state=open&per_page=100` (add
   `-H 'User-Agent: <name>'`). Public repositories only; no comments/writes on private `WKAppBot`.
2. **Phone AppBot through the MCP gateway** (authenticated, uses Owner Git): any agent run or sector can call
   `wkappbot_cli {"args":["exec","gh",...]}` for reads/writes (PR view, comments, CI runs, merge) and
   `wkappbot_cli {"args":["git",...]}` for Owner Git branch/file/commit/push. `git status` shows the enrolled
   repositories. This is the route for private `kiexpert/WKAppBot` and for any write.
3. **Split the watch**: a `check.sh` may poll the public REST API and exit 0 with a small JSON diff when something new
   appears; the follow-up run then uses `exec gh` through the phone for details, comments or merges. Do not put a token
   in `check.sh` or a state file.

## Limits measured on 2027-01-02 (phone 7.14.1004.2303)

- **`gh pr create` needs a git program the bundled gh does not have.** `exec gh pr create -R owner/repo --base main
  --head <branch> --title ... --body-file pr-body.md` answered `unable to find git executable in PATH; please install
  git before retrying` and opened nothing. The answer now carries a `note` with the way that needs no git:
  `exec gh api -X POST repos/<owner>/<repo>/pulls -f title=<title> -f head=<branch> -f base=main -F body=@pr-body.md`
  (measured: opened #1823) or the `github_create_pull_request` MCP tool. `gh pr view|list|comment|diff|checks` and
  `gh api` do not need git.
- **Long inline `--body` text can be refused by the command harness.** A 4.4 KB Korean comment sent as
  `exec gh issue comment --body ...` was refused before gh ran; the same body written to a work-folder file and passed
  with `--body-file` is the route above. Keep the gh command line short and put the text in the file.
- **The saved sign-in never issues a DELETE.** `exec gh api -X DELETE ...` answers `gh_credential_refused`
  (`a delete call does not run with the saved sign-in`) before gh starts, so deleting a comment, label or ref with
  `exec gh` is outside this sign-in by design. No `github_delete_*` tool exists either; a delete needs the owner.
- **`exec gh` socket answers (the `gh.sock` `read:` failures).** Each run has its own socket folder
  `cache/gh-<uuid>/gh.sock` and a 30 s cap; there is no shared socket or lock between runs (six concurrent `exec gh`
  calls on 2027-01-02 all answered in 2–4 s). The `read unix @->.../gh.sock: read:` notices came when the app closed
  the connection without a complete answer — a slow or dropped phone network during a request (the same inbox showed
  `UnknownHostException`) or the 30 s cap cutting a long answer. The gateway now tries a failed GET/HEAD once more (a
  write is never sent twice), reads an answer body ahead (up to 4 MiB; `text/event-stream` still streams as it
  arrives) so a body that breaks becomes a 502 JSON answer naming the host and failure instead of a socket read error,
  keeps accepting after a transient accept error, times out a silent connection after 15 s, and uses an 8 s connect /
  22 s read timeout so that answer reaches gh before the 30 s cap. Still: keep one `exec gh` call at a time on a slow
  link, trim the answer (`--json <fields>`, `--jq`, `--limit`, MCP `budget`), and retry after a `task_failed` notice:
  empty stdout means nothing was returned, not that GitHub refused.
- **A client that calls the gateway in parallel keeps its scratch files per call.** The app makes a private folder and
  socket per `exec gh` run, but a local helper script that writes its JSON-RPC request/response to one fixed pair of
  files (`_req.json` / `_out.txt`) lets two overlapping calls read each other's answer. Give every call its own temp
  directory (seen 2027-01-02 with a phone helper script; the second inspection client used `tempfile.mkdtemp`).
- **`wkappbot git` facts.** `git status` now includes the selected `branch`; `wkappbot help` names `status` and
  `use OWNER/REPO`. `file-edit` names the cause before the native edit (OLD empty, file missing, OLD not found, OLD
  matches more than once) and an oversized text answer names its size against the 1 MiB limit. Multi-file changes are
  still one `file-write` + `commit` per file (the native op is single-file); for a whole tree at once the Git Data API
  through `exec gh api` (`git/blobs` → `git/trees` → `git/commits` → `git/refs`) stays the compact route.
