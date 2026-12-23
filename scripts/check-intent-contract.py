#!/usr/bin/env python3
"""Compare a task's explicit behavior contract with same-revision test observations."""
import argparse
import json
import re
import sys

EVIDENCE = {"static", "synthetic", "emulator", "physical", "release"}


def need(condition):
    if not condition:
        raise ValueError("invalid_contract")


def revision(raw):
    need(isinstance(raw, str) and re.fullmatch(r"(?:[a-f0-9]{40}|[a-f0-9]{64})", raw))
    return raw


def index(rows, observed):
    need(isinstance(rows, list))
    table = {}
    for row in rows:
        fields = {"id", "state", "kind", "evidence", "revision", "surface"} if observed else {"id", "intent", "evidence", "surface"}
        need(isinstance(row, dict) and set(row) == fields)
        key = row["id"]
        need(isinstance(key, str) and re.fullmatch(r"[a-z][a-z0-9-]*", key) and key not in table)
        need(row["evidence"] in EVIDENCE)
        need(isinstance(row["surface"], str) and re.fullmatch(r"[a-z][a-z0-9-]*", row["surface"]))
        if observed:
            revision(row["revision"])
            need(row["state"] in {"present", "absent", "unknown"} and row["kind"] in {"behavior", "restriction"})
        else:
            need(row["intent"] in {"required", "prohibited", "authorized-gate"})
        table[key] = row
    return table


def check(spec):
    need(isinstance(spec, dict) and set(spec) == {"revision", "expected", "observed"})
    rev = revision(spec["revision"])
    rules, seen = index(spec["expected"], False), index(spec["observed"], True)
    need(bool(rules))
    findings = {}
    for key, rule in rules.items():
        obs = seen.get(key)
        intent = rule["intent"]
        if obs is None or obs["revision"] != rev or obs["state"] == "unknown":
            findings[key] = "not_verified"
        elif obs["kind"] == "restriction" and obs["state"] == "present" and intent != "authorized-gate":
            findings[key] = "unapproved_restriction"
        elif obs["surface"] != rule["surface"]:
            findings[key] = "wrong_entry_point"
        elif obs["evidence"] != rule["evidence"]:
            findings[key] = "wrong_evidence_kind"
        elif intent == "authorized-gate" and obs["kind"] != "restriction":
            findings[key] = "not_verified"
        elif obs["state"] != ("absent" if intent == "prohibited" else "present"):
            findings[key] = {
                "required": "omitted_behavior", "prohibited": "prohibited_behavior",
                "authorized-gate": "authorized_gate_missing",
            }[intent]
    for key, obs in seen.items():
        if key not in rules and obs["revision"] == rev and obs["kind"] == "restriction" and obs["state"] == "present":
            findings[key] = "unapproved_restriction"
    return findings


def self_test():
    rev = "a" * 40
    rules = [dict(id="import-all", intent="required", evidence="emulator", surface="android-mcp"),
             dict(id="send-network-copy", intent="prohibited", evidence="emulator", surface="android-mcp"),
             dict(id="owner-consent", intent="authorized-gate", evidence="synthetic", surface="android-mcp")]

    def obs(key, state, kind="behavior", evidence="emulator", git_rev=rev, surface="android-mcp"):
        return dict(id=key, kind=kind, state=state, evidence=evidence, revision=git_rev, surface=surface)

    good = [obs("import-all", "present"), obs("send-network-copy", "absent"),
            obs("owner-consent", "present", "restriction", "synthetic")]
    cases = [
        (good, {}),
        (good[1:], {"import-all": "not_verified"}),
        ([obs("import-all", "absent"), *good[1:]], {"import-all": "omitted_behavior"}),
        ([good[0], obs("send-network-copy", "present"), good[2]], {"send-network-copy": "prohibited_behavior"}),
        ([*good, obs("unrequested-category-filter", "present", "restriction")],
         {"unrequested-category-filter": "unapproved_restriction"}),
        ([obs("import-all", "present", git_rev="b" * 40), *good[1:]], {"import-all": "not_verified"}),
        ([obs("import-all", "present", evidence="physical"), *good[1:]], {"import-all": "wrong_evidence_kind"}),
        ([*good[:2], obs("owner-consent", "absent", "restriction", "synthetic")],
         {"owner-consent": "authorized_gate_missing"}),
        ([obs("import-all", "unknown"), *good[1:]], {"import-all": "not_verified"}),
        ([obs("import-all", "present", surface="android-ui"), *good[1:]], {"import-all": "wrong_entry_point"}),
    ]
    for observed, expected in cases:
        if check(dict(revision=rev, expected=rules, observed=observed)) != expected:
            raise AssertionError("unexpected verdict")
    try:
        check(dict(revision=rev, expected=rules, observed=good, transcript="excluded"))
    except ValueError:
        pass
    else:
        raise AssertionError("unknown fields accepted")
    print("PASS: intent contract fixtures (11/11 synthetic)")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="read a sanitized JSON contract from stdin")
    mode.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
    elif args.check:
        try:
            findings = check(json.load(sys.stdin))
        except (ValueError, TypeError, RecursionError):
            print('{"ok":false,"error":"invalid_contract"}')
            return 2
        print(json.dumps({"ok": not findings, "findings": findings}, sort_keys=True))
        return int(bool(findings))
    else:
        parser.print_help()
    return 0


if __name__ == "__main__":
    sys.exit(main())
