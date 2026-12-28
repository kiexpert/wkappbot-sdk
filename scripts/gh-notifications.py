#!/usr/bin/env python3
"""Clean the owner's GitHub web notification inbox (github.com/notifications).

Owner rules (2026-12-06):
  * handled or unneeded notifications go (marked done);
  * two or more notifications for one workflow is an order violation: keep only the newest.

What goes (marked done with DELETE /notifications/threads/{id}):
  * workflow-run (CheckSuite) notifications: all but the newest per repo + workflow; the newest too
    when that workflow's latest completed run on that branch has since succeeded (handled);
  * pull request / issue notifications whose PR or issue is closed or merged;
  * release notifications.
What stays: open PRs and issues, security and dependency alerts, discussions, anything unknown.

This runs in a PUBLIC repo: repo names never reach the log, only an 8-char sha256 prefix.
Modes: --dry-run (census, changes nothing), real (default), --selftest (fake API, no network).
"""
import argparse
import hashlib
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter

API = "https://api.github.com"
DONE_TYPES_RELEASE = {"Release"}
KEEP_TYPES = {"RepositoryVulnerabilityAlert", "RepositoryDependabotAlertsThread", "SecurityAdvisory",
              "Discussion", "RepositoryAdvisory"}
# "CI workflow run failed for main branch" / "Run failed: CI - main (abc1234)"
TITLE_OLD = re.compile(r"^(?P<wf>.+?) workflow run (?:failed|succeeded|cancelled|completed)[^,]*? for (?P<br>\S+) branch", re.I)
TITLE_NEW = re.compile(r"^Run (?:failed|succeeded|cancelled|completed)[^:]*:\s*(?P<wf>.+?) - (?P<br>\S+)", re.I)


def tag(repo):
    return hashlib.sha256(repo.encode()).hexdigest()[:8]


class Api:
    def __init__(self, token):
        self.token = token

    def _req(self, method, url):
        if not url.startswith("http"):
            url = API + url
        req = urllib.request.Request(url, method=method, headers={
            "Authorization": f"Bearer {self.token}", "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28", "User-Agent": "wk-notif-cleanup"})
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                body = r.read()
                return r.status, (json.loads(body) if body else None), r.headers
        except urllib.error.HTTPError as e:
            return e.code, None, e.headers
        except Exception:
            return 0, None, None

    def get(self, url):
        return self._req("GET", url)

    def done(self, thread_id):
        st, _, _ = self._req("DELETE", f"/notifications/threads/{thread_id}")
        return st in (200, 204, 205)

    def notifications(self):
        out, page = [], 1
        while True:
            st, data, _ = self.get(f"/notifications?all=true&per_page=50&page={page}")
            if st != 200 or not data:
                break
            out.extend(data)
            if len(data) < 50:
                break
            page += 1
        return out


def parse_run_title(title):
    for rx in (TITLE_NEW, TITLE_OLD):
        m = rx.match(title or "")
        if m:
            return m.group("wf").strip(), m.group("br").strip()
    return None, None


def latest_run_succeeded(api, repo, workflow, branch, cache):
    key = (repo, workflow, branch)
    if key in cache:
        return cache[key]
    ok = False
    st, data, _ = api.get(f"/repos/{repo}/actions/workflows?per_page=100")
    wid = None
    if st == 200 and data:
        for w in data.get("workflows", []):
            if w.get("name") == workflow:
                wid = w["id"]
                break
    if wid:
        br = urllib.parse.quote(branch, safe="")
        st, runs, _ = api.get(f"/repos/{repo}/actions/workflows/{wid}/runs?branch={br}&per_page=1&status=completed")
        if st == 200 and runs and runs.get("workflow_runs"):
            ok = runs["workflow_runs"][0].get("conclusion") == "success"
    cache[key] = ok
    return ok


def subject_closed(api, subject):
    url = subject.get("url")
    if not url:
        return False
    st, data, _ = api.get(url)
    if st != 200 or not data:
        return False
    return data.get("state") == "closed" or bool(data.get("merged"))


def plan(api, notes):
    """Returns (to_done: list of (thread_id, reason), reasons Counter)."""
    reasons, to_done = Counter(), []
    runs = {}  # (repo, workflow) -> list of (note, branch)
    for n in notes:
        repo = n["repository"]["full_name"]
        s = n.get("subject", {})
        typ = s.get("type")
        if typ == "CheckSuite":
            wf, br = parse_run_title(s.get("title"))
            if not wf:
                reasons["kept: workflow notification, title not parsed"] += 1
                continue
            runs.setdefault((repo, wf), []).append((n, br))
        elif typ in ("PullRequest", "Issue"):
            if subject_closed(api, s):
                to_done.append((n["id"], "done: closed or merged " + typ))
            else:
                reasons["kept: open " + typ] += 1
        elif typ in DONE_TYPES_RELEASE:
            to_done.append((n["id"], "done: release notice"))
        elif typ in KEEP_TYPES:
            reasons["kept: " + typ] += 1
        else:
            reasons["kept: other " + str(typ)] += 1
    cache = {}
    for (repo, wf), items in runs.items():
        items.sort(key=lambda x: x[0].get("updated_at") or "", reverse=True)
        newest, br = items[0]
        for n, _ in items[1:]:
            to_done.append((n["id"], "done: older notice of the same workflow (newest kept)"))
        if latest_run_succeeded(api, repo, wf, br, cache):
            to_done.append((newest["id"], "done: workflow since succeeded (handled)"))
        else:
            reasons["kept: newest notice of a still-failing workflow"] += 1
            print(f"open workflow repo={tag(repo)} notices={len(items)}")
    for _, why in to_done:
        reasons[why] += 1
    return to_done, reasons


def run(api, dry_run):
    notes = api.notifications()
    to_done, reasons = plan(api, notes)
    marked, misses = 0, 0
    if not dry_run:
        for tid, _ in to_done:
            if api.done(tid):
                marked, misses = marked + 1, 0
            else:
                misses += 1
                if misses >= 5:  # rate limit or lost token: stop now, the next scheduled run resumes
                    print("stopping: 5 mark-done calls failed in a row")
                    break
    print(f"notifications: dry_run={dry_run} total={len(notes)} to_done={len(to_done)} marked_done={marked}")
    for k in sorted(reasons):
        print(f"category: {k} count={reasons[k]}")
    return 0


class FakeApi:
    def __init__(self, notes, objects, workflows):
        self.notes, self.objects, self.workflows, self.marked = notes, objects, workflows, []

    def notifications(self):
        return list(self.notes)

    def _names(self, repo):
        return sorted({w for (r, w, b) in self.workflows if r == repo})

    def get(self, url):
        if url in self.objects:
            return 200, self.objects[url], {}
        m = re.match(r"/repos/(.+)/actions/workflows\?per_page=100$", url)
        if m:
            return 200, {"workflows": [{"id": i, "name": n} for i, n in enumerate(self._names(m.group(1)), 1)]}, {}
        m = re.match(r"/repos/(.+)/actions/workflows/(\d+)/runs\?branch=([^&]+)&", url)
        if m:
            repo, wid, br = m.group(1), int(m.group(2)), urllib.parse.unquote(m.group(3))
            concl = self.workflows.get((repo, self._names(repo)[wid - 1], br))
            return 200, {"workflow_runs": [{"conclusion": concl}] if concl else []}, {}
        return 404, None, {}

    def done(self, tid):
        self.marked.append(tid)
        return True


def selftest():
    def N(i, repo, typ, title, upd, url=None):
        return {"id": str(i), "updated_at": upd, "repository": {"full_name": repo},
                "subject": {"type": typ, "title": title, "url": url}}
    notes = [
        N(1, "o/a", "CheckSuite", "CI workflow run failed for main branch", "2026-12-01T00:00:00Z"),
        N(2, "o/a", "CheckSuite", "Run failed: CI - main (abc1234)", "2026-12-03T00:00:00Z"),
        N(3, "o/a", "CheckSuite", "CI workflow run failed for main branch", "2026-12-02T00:00:00Z"),
        N(4, "o/a", "CheckSuite", "Run failed: Lint - main (def5678)", "2026-12-02T00:00:00Z"),
        N(5, "o/a", "PullRequest", "merged PR", "2026-12-01T00:00:00Z", "https://api.github.com/pr/5"),
        N(6, "o/a", "PullRequest", "open PR", "2026-12-01T00:00:00Z", "https://api.github.com/pr/6"),
        N(7, "o/a", "Release", "v1", "2026-12-01T00:00:00Z"),
        N(8, "o/a", "RepositoryVulnerabilityAlert", "alert", "2026-12-01T00:00:00Z"),
        N(9, "o/a", "CheckSuite", "something odd", "2026-12-01T00:00:00Z"),
        N(10, "o/b", "CheckSuite", "Run failed: CI - main (aaa1111)", "2026-12-01T00:00:00Z"),
    ]
    objects = {"https://api.github.com/pr/5": {"state": "closed", "merged": True},
               "https://api.github.com/pr/6": {"state": "open"}}
    workflows = {("o/a", "CI", "main"): "failure", ("o/a", "Lint", "main"): "success",
                 ("o/b", "CI", "main"): "failure"}
    api = FakeApi(notes, objects, workflows)
    rc = run(api, dry_run=False)
    m = set(api.marked)
    cases = [
        ("rc is 0", rc == 0),
        ("older CI notices done", {"1", "3"} <= m),
        ("newest still-failing CI notice kept", "2" not in m),
        ("same workflow name in another repo kept apart", "10" not in m),
        ("Lint since succeeded -> done", "4" in m),
        ("merged PR done", "5" in m),
        ("open PR kept", "6" not in m),
        ("release done", "7" in m),
        ("security alert kept", "8" not in m),
        ("unparsed workflow title kept", "9" not in m),
    ]
    api2 = FakeApi(notes, objects, workflows)
    run(api2, dry_run=True)
    cases.append(("dry-run marks nothing", api2.marked == []))
    for name, ok in cases:
        print(("selftest: PASS " if ok else "selftest: FAIL ") + name)
    print(f"RESULT {sum(ok for _, ok in cases)}/{len(cases)}")
    return 0 if all(ok for _, ok in cases) else 1


def pick_token():
    owner = os.environ.get("OWNER_LOGIN", "")
    for name in ("NOTIF_TOKEN_A", "NOTIF_TOKEN_B", "NOTIF_TOKEN_C", "NOTIF_TOKEN_D"):
        tok = os.environ.get(name, "").strip()
        if not tok:
            print(f"token {name}: empty")
            continue
        api = Api(tok)
        st_u, u, _ = api.get("/user")
        st_n, _, h = api.get("/notifications?per_page=1")
        scopes = (h.get("X-OAuth-Scopes") if h else None) or "-"
        is_owner = (u or {}).get("login") == owner
        print(f"token {name}: user={st_u} owner={is_owner} notifications={st_n} scopes={scopes}")
        if st_n == 200 and is_owner:
            return api
    return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--selftest", action="store_true")
    ap.add_argument("--sweep", action="store_true", help="touch the real inbox (the workflow passes this)")
    a = ap.parse_args()
    # No mode flag = selftest: the SDK Script Self-Test job runs every changed script with no arguments.
    if a.selftest or not (a.sweep or a.dry_run):
        return selftest()
    api = pick_token()
    if not api:
        print("no configured token can read the owner's notifications (needs a classic PAT with the notifications or repo scope)")
        return 1
    return run(api, a.dry_run)


if __name__ == "__main__":
    sys.exit(main())
