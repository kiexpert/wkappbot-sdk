#!/usr/bin/env python3
"""Says whether the pushed main commit is the very tree a merged pull request already passed, so the emulator jobs need not run again.

`run` (in Actions, on a push to main) writes tested=true|false to $GITHUB_OUTPUT. With no argument it runs its own self-test.
Every doubt answers false: then everything runs."""
import json
import os
import subprocess
import sys

# the check names (prefixes) of the jobs a push may skip: each must have run on the pull request head and succeeded
# The MCP job is named by what it ran. A pull request's fast smoke never counts: only the full suite may be skipped on main.
FULL_MCP = "Emulator MCP full suite"
FAST_MCP = "Emulator MCP fast smoke"
SKIPPABLE = (FULL_MCP, "Emulator python3 and node", "python3 on arm64", "Exec shell rows", "Exec shell on arm64",
             "Compose UI screenshots", "DeX / freeform", "Emulator Play build", "Emulator core hot-swap",
             "Private dictation Git", "Stream-model storage")


def decide(main_tree, head_tree, checks):
    """checks: the head's check runs as dicts with name, status, conclusion. Returns (skip, why)."""
    if not main_tree or main_tree != head_tree:
        return False, "main is not the tree the pull request head has"
    try:
        latest = {}
        for c in sorted(checks, key=lambda c: c.get("id", 0)):
            latest[c["name"]] = c  # a re-run replaces the older run of the same name
        checks = list(latest.values())
        # cancelled before it started: the name is still the unevaluated template, so nothing can ever replace it
        checks = [c for c in checks if not (c["status"] == "completed" and c["conclusion"] == "cancelled" and "${{" in c["name"])]
        full_green = any(c["name"].startswith(FULL_MCP) and c["conclusion"] == "success" for c in checks)
        # a smoke cancelled because the full run took over says nothing against the tree
        checks = [c for c in checks if not (full_green and c["name"].startswith(FAST_MCP) and c["conclusion"] == "cancelled")]
        bad = [c["name"] for c in checks if c["status"] != "completed" or c["conclusion"] not in ("success", "skipped")]
    except (KeyError, TypeError):
        return False, "the head's checks could not be read"
    if bad:
        return False, "not green on the head: " + ", ".join(bad[:5])
    for prefix in SKIPPABLE:
        ran = [c["conclusion"] for c in checks if c["name"].startswith(prefix)]
        if not ran or any(conclusion != "success" for conclusion in ran):
            return False, "did not run and pass on the head: " + prefix
    return True, "same tree, every skippable job passed"


def self_test():
    good = [{"name": n + " (x)", "status": "completed", "conclusion": "success"} for n in SKIPPABLE if n != FULL_MCP]
    good.append({"name": "Emulator MCP full suite (API 34)", "status": "completed", "conclusion": "success"})
    good.append({"name": "Build signed release APK", "status": "completed", "conclusion": "skipped"})

    def change(name, **kw):
        return [dict(c, **kw) if c["name"].startswith(name) else c for c in good]

    fast = {"name": "Emulator MCP fast smoke (API 34)", "status": "completed", "conclusion": "success"}
    raw = {"name": "Emulator MCP ${{ github.event_name }} (API 34)", "status": "completed", "conclusion": "cancelled"}
    cases = [
        ("same tree, all green", "a", "a", good, True),
        ("another tree", "a", "b", good, False),
        ("no tree read", "", "", good, False),
        ("a red check", "a", "a", good + [{"name": "lint", "status": "completed", "conclusion": "failure"}], False),
        ("a cancelled check", "a", "a", change("DeX", conclusion="cancelled"), False),
        ("a check still running", "a", "a", change("Emulator MCP full", status="in_progress", conclusion=None), False),
        ("an emulator job skipped on the head", "a", "a", change("Exec shell rows", conclusion="skipped"), False),
        ("an emulator job absent on the head", "a", "a", [c for c in good if not c["name"].startswith("Emulator MCP")], False),
        ("only the fast smoke is green", "a", "a", [c for c in good if "full suite" not in c["name"]] + [fast], False),
        ("full suite green after a cancelled smoke", "a", "a", good + [dict(fast, conclusion="cancelled")], True),
        ("a red smoke beside a green full suite", "a", "a", good + [dict(fast, conclusion="failure")], False),
        ("an older red run replaced by a newer green one", "a", "a", good + [dict(good[0], id=-1, conclusion="failure")], True),
        # a job cancelled before it started keeps its unevaluated name, which no later run ever has
        ("a never-started job beside a green full suite", "a", "a", good + [raw], True),
        ("a never-started job and no real full suite", "a", "a", [c for c in good if "full suite" not in c["name"]] + [raw], False),
        ("a failed check with an unevaluated name", "a", "a", good + [dict(raw, conclusion="failure")], False),
        ("an unreadable check list", "a", "a", [{"nonsense": 1}], False),
        ("no checks at all", "a", "a", [], False),
    ]
    for name, main_tree, head_tree, checks, want in cases:
        got, why = decide(main_tree, head_tree, checks)
        assert got is want, f"{name}: {got} ({why})"
        print(f"PASS: {name} -> {want}")
    real = globals()["api"]
    for name, reply in (("the API fails", None), ("the API answers nonsense", "<html>")):
        def fake(path, jq=None, reply=reply):
            if reply is None:
                raise subprocess.CalledProcessError(1, path)
            return reply
        globals()["api"] = fake
        got, why = answer("o/r", "0" * 40)
        assert got is False, f"{name}: {got} ({why})"
        print(f"PASS: {name} -> False")
    globals()["api"] = real


def api(path, jq=None):
    cmd = ["gh", "api", path] + (["--jq", jq] if jq else [])
    return subprocess.run(cmd, check=True, capture_output=True, text=True).stdout


def look_up(repo, sha):
    pulls = [p for p in json.loads(api(f"repos/{repo}/commits/{sha}/pulls"))
             if p.get("merged_at") and p.get("merge_commit_sha") == sha and p["base"]["ref"] == "main"]
    if len(pulls) != 1:
        return False, "this commit is not the merge of one pull request"
    head = pulls[0]["head"]["sha"]
    trees = [api(f"repos/{repo}/git/commits/{c}", ".tree.sha").strip() for c in (sha, head)]
    checks, page = [], 1
    while True:
        got = json.loads(api(f"repos/{repo}/commits/{head}/check-runs?per_page=100&page={page}"))
        checks += got["check_runs"]
        if len(checks) >= got["total_count"] or not got["check_runs"]:
            break
        page += 1
    skip, why = decide(trees[0], trees[1], checks)
    return skip, f"#{pulls[0]['number']} head {head[:8]}: {why}"


def answer(repo, sha):
    try:
        return look_up(repo, sha)
    except Exception as error:  # any failure means: run everything
        return False, f"could not tell ({type(error).__name__})"


if __name__ == "__main__":
    if sys.argv[1:] != ["run"]:
        self_test()
        sys.exit(0)
    skip, why = False, "not a push to main"
    if os.environ.get("GITHUB_EVENT_NAME") == "push" and os.environ.get("GITHUB_REF") == "refs/heads/main":
        skip, why = answer(os.environ["GITHUB_REPOSITORY"], os.environ["GITHUB_SHA"])
    print(f"tested={str(skip).lower()}: {why}")
    with open(os.environ.get("GITHUB_OUTPUT", os.devnull), "a", encoding="utf-8") as out:
        out.write(f"tested={str(skip).lower()}\n")
