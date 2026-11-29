#!/usr/bin/env python3
"""GitHub Actions failure-mail triage.

Scans the owner's Gmail for GitHub's own "workflow run failed/cancelled"
notification emails, cross-checks each against the GitHub API, and either:
  - trashes the mail if it is stale (a later run on the same workflow+branch
    already succeeded, or the repo/run is gone), or
  - keeps it and logs one row (repo, workflow, branch, run id, first failed
    step, conclusion) to a ledger file for a human to act on.

Never prints a subject, body or email address -- only counts and run ids.
Moves to Trash, never permanently deletes (Gmail trash auto-expires in 30
days, giving a safety margin). Never touches mail that isn't from GitHub's
own notification address.

Run modes:
  --selftest   Pure in-process fixtures, no network/secrets needed. Exits
               non-zero if any case fails.
  (default)    Real run: needs GMAIL_CLIENT_ID/GMAIL_CLIENT_SECRET and at
               least one of GMAIL_REFRESH_TOKEN / GMAIL_REFRESH_TOKEN_GKIEXPERT,
               plus a GitHub token in GH_LICENSE_TOKEN / WKAPPBOT_PAT /
               WKAPPBOT_CORE_PAT (first non-empty one wins).
  --dry-run    Real run, but never calls trash() -- used to prove the device
               would act, without actually acting.
"""
import argparse
import base64
import json
import os
import re
import sys
import urllib.error
import urllib.request
from email import message_from_bytes
from email.message import Message

GITHUB_API = "https://api.github.com"
RUN_URL_RE = re.compile(r"https://github\.com/([^/\s]+)/([^/\s]+)/actions/runs/(\d+)")
FAIL_SUBJECT_RE = re.compile(r"\b(failed|failing|cancelled|canceled)\b", re.IGNORECASE)
GITHUB_SENDER = "notifications@github.com"
LEDGER_PATH = os.environ.get("GH_FAILURE_LEDGER_PATH", "gh-failure-mail-ledger.md")


class MailMessage:
    def __init__(self, id_, sender, subject, body):
        self.id = id_
        self.sender = sender
        self.subject = subject
        self.body = body


def _extract_text(msg: Message) -> str:
    if msg.is_multipart():
        parts = []
        for part in msg.walk():
            if part.get_content_type() in ("text/plain", "text/html"):
                try:
                    parts.append(part.get_payload(decode=True).decode(part.get_content_charset() or "utf-8", "replace"))
                except Exception:
                    pass
        return "\n".join(parts)
    try:
        return msg.get_payload(decode=True).decode(msg.get_content_charset() or "utf-8", "replace")
    except Exception:
        return str(msg.get_payload())


class GmailAccount:
    """One Gmail account, reached via its own OAuth2 refresh token."""

    def __init__(self, client_id, client_secret, refresh_token):
        from google.oauth2.credentials import Credentials
        from googleapiclient.discovery import build

        creds = Credentials(
            None,
            refresh_token=refresh_token,
            client_id=client_id,
            client_secret=client_secret,
            token_uri="https://oauth2.googleapis.com/token",
        )
        self.service = build("gmail", "v1", credentials=creds)

    def search_github_failures(self):
        resp = self.service.users().messages().list(
            userId="me", q=f"from:{GITHUB_SENDER}", maxResults=200
        ).execute()
        out = []
        for m in resp.get("messages", []):
            raw = self.service.users().messages().get(userId="me", id=m["id"], format="raw").execute()
            parsed = message_from_bytes(base64.urlsafe_b64decode(raw["raw"]))
            out.append(MailMessage(m["id"], parsed.get("From", ""), parsed.get("Subject", ""), _extract_text(parsed)))
        return out

    def trash(self, msg_id):
        self.service.users().messages().trash(userId="me", id=msg_id).execute()


class MultiMailSource:
    """All configured Gmail accounts, combined. Real accounts only, never a fixture."""

    def __init__(self, accounts):
        self.accounts = accounts  # list of (account, GmailAccount)

    @classmethod
    def from_env(cls):
        client_id = os.environ.get("GMAIL_CLIENT_ID")
        client_secret = os.environ.get("GMAIL_CLIENT_SECRET")
        accounts = []
        for key in ("GMAIL_REFRESH_TOKEN", "GMAIL_REFRESH_TOKEN_GKIEXPERT"):
            token = os.environ.get(key)
            if client_id and client_secret and token:
                accounts.append((key, GmailAccount(client_id, client_secret, token)))
        return cls(accounts)

    def search_github_failures(self):
        out = []
        for account_name, account in self.accounts:
            for msg in account.search_github_failures():
                out.append((account_name, msg))
        return out

    def trash(self, account_name, msg_id):
        for name, account in self.accounts:
            if name == account_name:
                account.trash(msg_id)
                return
        raise ValueError(f"unknown account: {account_name}")


class GithubApi:
    """Real GitHub REST API, read-only."""

    def __init__(self, token):
        self.token = token

    def _get(self, path, **params):
        url = f"{GITHUB_API}{path}"
        if params:
            url += "?" + "&".join(f"{k}={v}" for k, v in params.items())
        req = urllib.request.Request(url, headers={
            "Authorization": f"Bearer {self.token}",
            "Accept": "application/vnd.github+json",
            "User-Agent": "gh-failure-mail-triage",
        })
        try:
            with urllib.request.urlopen(req, timeout=15) as resp:
                return resp.status, json.loads(resp.read().decode())
        except urllib.error.HTTPError as e:
            return e.code, None

    def get_run(self, owner, repo, run_id):
        return self._get(f"/repos/{owner}/{repo}/actions/runs/{run_id}")

    def get_latest_run_for_branch(self, owner, repo, workflow_path, branch):
        code, data = self._get(f"/repos/{owner}/{repo}/actions/runs", branch=branch, per_page=10)
        if code != 200 or not data:
            return code, None
        runs = data.get("workflow_runs", [])
        for run in runs:
            if run.get("path") == workflow_path:
                return code, run
        return code, (runs[0] if runs else None)

    def get_first_failed_step(self, owner, repo, run_id):
        code, data = self._get(f"/repos/{owner}/{repo}/actions/runs/{run_id}/jobs")
        if code != 200 or not data:
            return None
        for job in data.get("jobs", []):
            for step in job.get("steps", []):
                if step.get("conclusion") == "failure":
                    return step.get("name")
        return None


def parse_run_info(msg: MailMessage):
    """Owner/repo/run id from the run URL GitHub always includes in the mail body."""
    m = RUN_URL_RE.search(msg.body or "") or RUN_URL_RE.search(msg.subject or "")
    if not m:
        return None
    owner, repo, run_id = m.group(1), m.group(2), int(m.group(3))
    # Best-effort from the subject; the run's own API data is the fallback for both.
    workflow = None
    m2 = re.match(r"^\[[^\]]+\]\s*(.+?)\s+run (?:failed|cancelled|canceled)", msg.subject or "", re.IGNORECASE)
    if m2:
        workflow = m2.group(1).strip()
    branch = None
    m3 = re.search(r"for\s+([^\s\"']+)\s*$", msg.subject or "")
    if m3:
        branch = m3.group(1)
    return {"owner": owner, "repo": repo, "run_id": run_id, "workflow": workflow, "branch": branch}


def triage_one(info, api):
    """('stale', details) if a later run already resolved it; else ('open', details)."""
    code, run = api.get_run(info["owner"], info["repo"], info["run_id"])
    if code == 404:
        return "stale", {**info, "reason": "repo or run gone"}
    if code != 200 or run is None:
        # Can't confirm either way -- stay conservative, let a human look at it.
        return "open", {
            "repo": f"{info['owner']}/{info['repo']}", "workflow": info.get("workflow"),
            "branch": info.get("branch"), "run_id": info["run_id"],
            "first_failed_step": None, "conclusion": "unknown",
        }
    workflow_name = info.get("workflow") or run.get("name")
    branch = info.get("branch") or run.get("head_branch")
    _, latest = api.get_latest_run_for_branch(info["owner"], info["repo"], run.get("path"), branch)
    if latest and latest.get("conclusion") == "success":
        return "stale", {**info, "reason": "newest run on this workflow+branch succeeded"}
    first_failed_step = api.get_first_failed_step(info["owner"], info["repo"], info["run_id"])
    return "open", {
        "repo": f"{info['owner']}/{info['repo']}", "workflow": workflow_name, "branch": branch,
        "run_id": info["run_id"], "first_failed_step": first_failed_step,
        "conclusion": run.get("conclusion"),
    }


def write_ledger(rows, path=LEDGER_PATH):
    lines = ["| repo | workflow | branch | run_id | first_failed_step | conclusion |",
             "|---|---|---|---|---|---|"]
    for r in rows:
        lines.append(
            f"| {r['repo']} | {r['workflow']} | {r['branch']} | {r['run_id']} | "
            f"{r.get('first_failed_step') or ''} | {r.get('conclusion') or ''} |"
        )
    with open(path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")


def run_real(dry_run, mail, api):
    scanned = 0
    stale_trashed = 0
    open_rows = []
    for account_name, msg in mail.search_github_failures():
        if GITHUB_SENDER not in (msg.sender or "").lower():
            continue  # never touch non-GitHub mail
        if not FAIL_SUBJECT_RE.search(msg.subject or ""):
            continue
        info = parse_run_info(msg)
        if info is None:
            continue
        scanned += 1
        verdict, details = triage_one(info, api)
        if verdict == "stale":
            if not dry_run:
                mail.trash(account_name, msg.id)
            stale_trashed += 1
        else:
            open_rows.append(details)

    print(f"scanned={scanned} stale_trashed={stale_trashed} open={len(open_rows)}")
    for row in open_rows:
        print(f"open run_id={row['run_id']}")
    if open_rows and not dry_run:
        write_ledger(open_rows)
    return 0


def _resolve_github_token():
    for env_name in ("GH_LICENSE_TOKEN", "WKAPPBOT_PAT", "WKAPPBOT_CORE_PAT"):
        v = os.environ.get(env_name)
        if v and v != "SET-ME":
            return v
    return None


# --- Selftest: pure in-process fixtures, no network/secrets. -------------------------------

class FakeMailSource:
    def __init__(self, messages):
        self._messages = messages  # list of (account_name, MailMessage)
        self.trashed_ids = []

    def search_github_failures(self):
        return self._messages

    def trash(self, account_name, msg_id):
        self.trashed_ids.append((account_name, msg_id))


class FakeGithubApi:
    def __init__(self, runs, latest_by_branch):
        self.runs = runs
        self.latest_by_branch = latest_by_branch

    def get_run(self, owner, repo, run_id):
        run = self.runs.get((owner, repo, run_id))
        return (404, None) if run is None else (200, run)

    def get_latest_run_for_branch(self, owner, repo, workflow_path, branch):
        return 200, self.latest_by_branch.get((owner, repo, branch))

    def get_first_failed_step(self, owner, repo, run_id):
        return "build"


def selftest():
    results = []

    stale_msg = MailMessage("m-stale", f"GitHub <{GITHUB_SENDER}>", "[o/r] CI run failed for main",
                             "View results: https://github.com/o/r/actions/runs/111")
    open_msg = MailMessage("m-open", f"GitHub <{GITHUB_SENDER}>", "[o/r] CI run failed for main",
                            "View results: https://github.com/o/r/actions/runs/222")
    non_github_msg = MailMessage("m-other", "someone@example.com", "failed delivery",
                                  "nothing to do with github actions")

    api = FakeGithubApi(
        runs={
            ("o", "r", 111): {"name": "CI", "head_branch": "main", "conclusion": "failure", "path": ".github/workflows/ci.yml"},
            ("o", "r", 222): {"name": "CI", "head_branch": "main", "conclusion": "failure", "path": ".github/workflows/ci.yml"},
        },
        latest_by_branch={
            ("o", "r", "main"): {"conclusion": "success"},  # stale_msg's run is superseded by this
        },
    )
    # Case: still-failing uses a SEPARATE fake branch state so it doesn't share stale's "now fixed" world.
    api_open = FakeGithubApi(
        runs=api.runs,
        latest_by_branch={("o", "r", "main"): {"conclusion": "failure"}},
    )

    # 1. Stale: newest run on the same workflow+branch already succeeded -> trashed, never kept.
    mail1 = FakeMailSource([("acct1", stale_msg), ("acct1", non_github_msg)])
    rc1 = run_real(dry_run=False, mail=mail1, api=api)
    results.append(("stale case is trashed", rc1 == 0 and mail1.trashed_ids == [("acct1", "m-stale")]))
    results.append(("non-github mail never touched", non_github_msg.id not in [i for _, i in mail1.trashed_ids]))

    # 2. Still failing: newest run on the same workflow+branch is ALSO a failure -> kept, not trashed.
    mail2 = FakeMailSource([("acct1", open_msg)])
    rc2 = run_real(dry_run=False, mail=mail2, api=api_open)
    results.append(("still-failing case kept, not trashed", rc2 == 0 and mail2.trashed_ids == []))

    # 3. Dry run: would detect the same stale case, but must trash nothing.
    mail3 = FakeMailSource([("acct1", stale_msg)])
    rc3 = run_real(dry_run=True, mail=mail3, api=api)
    results.append(("dry-run moves nothing", rc3 == 0 and mail3.trashed_ids == []))

    ok = True
    for name, passed in results:
        print(f"selftest: {name} -> {'PASS' if passed else 'FAIL'}")
        ok = ok and passed
    return 0 if ok else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--selftest", action="store_true", help="run fixture-based selftest, no network/secrets")
    parser.add_argument("--dry-run", action="store_true", help="detect and report, but trash nothing")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    token = _resolve_github_token()
    if not token:
        print("no GitHub token available (GH_LICENSE_TOKEN / WKAPPBOT_PAT / WKAPPBOT_CORE_PAT)", file=sys.stderr)
        return 1
    mail = MultiMailSource.from_env()
    if not mail.accounts:
        print("no Gmail account configured (GMAIL_CLIENT_ID/GMAIL_CLIENT_SECRET + a refresh token)", file=sys.stderr)
        return 1
    return run_real(args.dry_run, mail, GithubApi(token))


if __name__ == "__main__":
    sys.exit(main())
