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
import time
import urllib.error
import urllib.request
from collections import Counter
from email import message_from_bytes
from email.message import Message

GITHUB_API = "https://api.github.com"
RUN_URL_RE = re.compile(r"https://github\.com/([^/\s]+)/([^/\s]+)/actions/runs/(\d+)")
FAIL_SUBJECT_RE = re.compile(r"\b(failed|failing|cancelled|canceled)\b", re.IGNORECASE)
RUN_RESULT_SUBJECT_RE = re.compile(r"\brun\b.*\b(failed|failing|cancelled|canceled|succeeded|success)\b", re.IGNORECASE)
# Never trashed by bulk cleanup regardless of age -- security, billing, and auth mail, even when
# GitHub itself is the sender. Deliberately broad/over-inclusive: when unsure, keep.
KEEP_SUBJECT_RE = re.compile(
    r"(security alert|vulnerab|dependabot|advisory|"
    r"sign.?in|signed in|new device|verify your|verification code|"
    r"password (was )?(changed|reset)|two.factor|\b2fa\b|"
    r"\bbill\b|invoice|receipt|payment|charge|subscription)",
    re.IGNORECASE,
)
GITHUB_SENDER = "notifications@github.com"
GITHUB_NOREPLY = "noreply@github.com"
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

    def _list_metadata(self, query):
        """Lightweight scan: Subject/From headers + starred flag, no body fetch."""
        out = []
        page_token = None
        while True:
            resp = self.service.users().messages().list(
                userId="me", q=query, maxResults=200, pageToken=page_token
            ).execute()
            for m in resp.get("messages", []):
                meta = self.service.users().messages().get(
                    userId="me", id=m["id"], format="metadata", metadataHeaders=["Subject", "From"]
                ).execute()
                headers = {h["name"]: h["value"] for h in meta.get("payload", {}).get("headers", [])}
                starred = "STARRED" in meta.get("labelIds", [])
                out.append({"id": m["id"], "sender": headers.get("From", ""), "subject": headers.get("Subject", ""), "starred": starred})
            page_token = resp.get("nextPageToken")
            if not page_token:
                break
        return out

    def list_github_mail(self):
        """Every mail from GitHub's own notification senders, excluding starred/flagged."""
        return self._list_metadata(f"from:({GITHUB_SENDER} OR {GITHUB_NOREPLY}) -is:starred")

    def fetch_body(self, msg_id):
        raw = self.service.users().messages().get(userId="me", id=msg_id, format="raw").execute()
        parsed = message_from_bytes(base64.urlsafe_b64decode(raw["raw"]))
        return _extract_text(parsed)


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
            try:
                for msg in account.search_github_failures():
                    out.append((account_name, msg))
            except Exception as e:
                print(f"account {account_name}: skipped ({type(e).__name__}: {e}) -- other configured accounts still run")
        return out

    def trash(self, account_name, msg_id):
        for name, account in self.accounts:
            if name == account_name:
                account.trash(msg_id)
                return
        raise ValueError(f"unknown account: {account_name}")

    def list_github_mail(self):
        out = []
        for account_name, account in self.accounts:
            try:
                for meta in account.list_github_mail():
                    out.append((account_name, meta))
            except Exception as e:
                print(f"account {account_name}: skipped ({type(e).__name__}: {e}) -- other configured accounts still run")
        return out

    def fetch_body(self, account_name, msg_id):
        for name, account in self.accounts:
            if name == account_name:
                return account.fetch_body(msg_id)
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


def keep_newest_per_workflow(entries):
    """Owner rule 2026-12-06: two or more mails for one workflow is an order violation.

    entries: list of (account_name, msg_id, details) for mails whose run is still failing.
    Groups by account + repo + workflow (branch ignored, as the owner counts per workflow),
    keeps only the mail of the newest run id in each group and returns (kept, extra);
    every extra mail is trashed by the caller, its ledger row dropped.
    """
    newest = {}
    for entry in entries:
        d = entry[2]
        key = (entry[0], d.get("repo"), d.get("workflow"))
        if key not in newest or (d.get("run_id") or 0) > (newest[key][2].get("run_id") or 0):
            newest[key] = entry
    kept_ids = {id(e) for e in newest.values()}
    kept = [e for e in entries if id(e) in kept_ids]
    extra = [e for e in entries if id(e) not in kept_ids]
    return kept, extra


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
    open_entries = []  # (account_name, msg_id, details)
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
            open_entries.append((account_name, msg.id, details))

    kept, extra = keep_newest_per_workflow(open_entries)
    for account_name, msg_id, _ in extra:
        if not dry_run:
            mail.trash(account_name, msg_id)
    open_rows = [d for _, _, d in kept]
    print(f"scanned={scanned} stale_trashed={stale_trashed} dup_trashed={len(extra)} open={len(open_rows)}")
    for row in open_rows:
        print(f"open run_id={row['run_id']}")
    if open_rows and not dry_run:
        write_ledger(open_rows)
    return 0


def bulk_cleanup(mail, api, dry_run):
    """One-shot cleanup of the piled-up GitHub notification backlog.

    Scope (owner 2026-11-29, narrowed to GitHub mail only): every mail from
    notifications@github.com or noreply@github.com counts as unneeded and is trashed,
    REGARDLESS OF AGE, except:
      - anything matching KEEP_SUBJECT_RE (security alert, billing/payment, sign-in,
        verification, password)
      - starred/flagged mail (already excluded by list_github_mail()'s own query, re-checked
        here defensively)
      - an Actions run-result mail whose run is STILL FAILING on the newest run of that
        workflow+branch -- kept and logged to the open ledger for the spokesman to act on
    Never touches a non-GitHub sender.
    """
    reasons = Counter()
    open_entries = []  # (account_name, msg_id, details) of still-failing runs
    to_trash = []  # (account_name, msg_id)

    for account_name, meta in mail.list_github_mail():
        sender = (meta.get("sender") or "").lower()
        if not (GITHUB_SENDER in sender or GITHUB_NOREPLY in sender):
            reasons["kept: not a github sender"] += 1
            continue
        if meta.get("starred"):
            reasons["kept: starred/flagged"] += 1
            continue
        subject = meta.get("subject") or ""
        if KEEP_SUBJECT_RE.search(subject):
            reasons["kept: security/billing/signin/verification/password"] += 1
            continue
        if RUN_RESULT_SUBJECT_RE.search(subject):
            body = mail.fetch_body(account_name, meta["id"])
            info = parse_run_info(MailMessage(meta["id"], meta.get("sender"), subject, body))
            if info is None:
                to_trash.append((account_name, meta["id"]))
                reasons["trash: run-result mail, could not confirm still-failing"] += 1
                continue
            verdict, details = triage_one(info, api)
            if verdict == "stale":
                to_trash.append((account_name, meta["id"]))
                reasons["trash: stale run result (superseded or gone)"] += 1
            else:
                open_entries.append((account_name, meta["id"], details))
            continue
        to_trash.append((account_name, meta["id"]))
        reasons["trash: other github notification"] += 1

    kept, extra = keep_newest_per_workflow(open_entries)
    for account_name, msg_id, _ in extra:
        to_trash.append((account_name, msg_id))
        reasons["trash: older mail of a still-failing workflow (newest one kept)"] += 1
    open_rows = [d for _, _, d in kept]
    if open_rows:
        reasons["kept: run still failing, newest mail per workflow (logged to ledger)"] += len(open_rows)

    trashed = 0
    for i, (account_name, msg_id) in enumerate(to_trash):
        if not dry_run:
            mail.trash(account_name, msg_id)
            if i % 20 == 19:
                time.sleep(1)  # short pause every batch so the server doesn't throttle
        trashed += 1

    print(f"bulk_cleanup: dry_run={dry_run} trashed={trashed} open={len(open_rows)}")
    for reason, count in sorted(reasons.items()):
        print(f"category: {reason} count={count}")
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
    def __init__(self, messages=None, github_mail=None, bodies=None):
        self._messages = messages or []  # list of (account_name, MailMessage) -- run_real() style
        self._github_mail = github_mail or []  # list of (account_name, meta dict) -- bulk_cleanup() style
        self._bodies = bodies or {}  # msg_id -> body text, for bulk_cleanup()'s on-demand fetch
        self.trashed_ids = []

    def search_github_failures(self):
        return self._messages

    def list_github_mail(self):
        return self._github_mail

    def fetch_body(self, account_name, msg_id):
        return self._bodies.get(msg_id, "")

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


def selftest_bulk_cleanup():
    """Keep-list guard for bulk_cleanup() (owner 2026-11-29, narrowed to GitHub mail only, no age limit):
    a human sender, a security alert, billing mail, and a starred mail must never be trashed regardless
    of age; a still-failing Actions run must be kept and logged to the ledger; any other GitHub
    notification (however fresh) and a stale/unparseable run-result mail must be trashed. Exercises the
    Python-side guards directly (belt-and-suspenders over the Gmail query's own -is:starred/sender
    filters)."""
    results = []

    human_meta = {"id": "h1", "sender": "friend@example.com", "subject": "let's grab lunch"}
    security_meta = {"id": "s1", "sender": f"GitHub <{GITHUB_SENDER}>",
                      "subject": "[o/r] Security alert: 3 vulnerable dependencies found"}
    billing_meta = {"id": "b1", "sender": f"GitHub <{GITHUB_NOREPLY}>",
                     "subject": "Your GitHub invoice is ready"}
    starred_meta = {"id": "st1", "sender": f"GitHub <{GITHUB_NOREPLY}>",
                     "subject": "[o/r] New comment on issue #44", "starred": True}
    fresh_other_meta = {"id": "f1", "sender": f"GitHub <{GITHUB_NOREPLY}>",
                         "subject": "[o/r] New comment on issue #43"}
    stale_run_meta = {"id": "r1", "sender": f"GitHub <{GITHUB_SENDER}>",
                       "subject": "[o/r] CI run succeeded for main"}
    still_failing_meta = {"id": "r2", "sender": f"GitHub <{GITHUB_SENDER}>",
                           "subject": "[o2/r2] CI run failed for main"}
    unparseable_meta = {"id": "r3", "sender": f"GitHub <{GITHUB_SENDER}>",
                         "subject": "[o/r] CI run failed for main"}

    mail = FakeMailSource(
        github_mail=[
            ("acct1", human_meta), ("acct1", security_meta), ("acct1", billing_meta),
            ("acct1", starred_meta), ("acct1", fresh_other_meta), ("acct1", stale_run_meta),
            ("acct1", still_failing_meta), ("acct1", unparseable_meta),
        ],
        bodies={
            "r1": "View results: https://github.com/o/r/actions/runs/333",
            "r2": "View results: https://github.com/o2/r2/actions/runs/444",
            "r3": "no run url in this body at all",
        },
    )
    api = FakeGithubApi(
        runs={
            ("o", "r", 333): {"name": "CI", "head_branch": "main", "conclusion": "success", "path": ".github/workflows/ci.yml"},
            ("o2", "r2", 444): {"name": "CI", "head_branch": "main", "conclusion": "failure", "path": ".github/workflows/ci.yml"},
        },
        latest_by_branch={
            ("o", "r", "main"): {"conclusion": "success"},
            ("o2", "r2", "main"): {"conclusion": "failure"},
        },
    )
    rc = bulk_cleanup(mail, api, dry_run=False)
    trashed = set(mail.trashed_ids)

    results.append(("rc is 0", rc == 0))
    results.append(("human sender never trashed", ("acct1", "h1") not in trashed))
    results.append(("security alert never trashed", ("acct1", "s1") not in trashed))
    results.append(("billing mail never trashed", ("acct1", "b1") not in trashed))
    results.append(("starred mail never trashed", ("acct1", "st1") not in trashed))
    results.append(("fresh non-run notification trashed too (no age limit)", ("acct1", "f1") in trashed))
    results.append(("stale run-result mail trashed", ("acct1", "r1") in trashed))
    results.append(("still-failing run kept, not trashed", ("acct1", "r2") not in trashed))
    results.append(("unparseable run-result mail trashed", ("acct1", "r3") in trashed))

    # Dry run: same detection, but nothing actually trashed.
    mail_dry = FakeMailSource(github_mail=[("acct1", fresh_other_meta)])
    bulk_cleanup(mail_dry, api, dry_run=True)
    results.append(("bulk dry-run moves nothing", mail_dry.trashed_ids == []))

    ok = True
    for name, passed in results:
        print(f"selftest(bulk): {name} -> {'PASS' if passed else 'FAIL'}")
        ok = ok and passed
    return 0 if ok else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--selftest", action="store_true", help="run fixture-based selftest, no network/secrets")
    parser.add_argument("--dry-run", action="store_true", help="detect and report, but trash nothing")
    parser.add_argument("--bulk-cleanup", action="store_true",
                         help="one-shot cleanup of the piled-up GitHub notification backlog "
                              "(every GitHub notification except the keep list and still-failing runs); "
                              "combine with --dry-run for the pre-flight census (counts per category)")
    args = parser.parse_args()

    if args.selftest:
        rc1 = selftest()
        rc2 = selftest_bulk_cleanup()
        return rc1 if rc1 != 0 else rc2

    token = _resolve_github_token()
    if not token:
        print("no GitHub token available (GH_LICENSE_TOKEN / WKAPPBOT_PAT / WKAPPBOT_CORE_PAT)", file=sys.stderr)
        return 1
    mail = MultiMailSource.from_env()
    if not mail.accounts:
        print("no Gmail account configured (GMAIL_CLIENT_ID/GMAIL_CLIENT_SECRET + a refresh token)", file=sys.stderr)
        return 1

    if args.bulk_cleanup:
        return bulk_cleanup(mail, GithubApi(token), args.dry_run)

    return run_real(args.dry_run, mail, GithubApi(token))


if __name__ == "__main__":
    sys.exit(main())
