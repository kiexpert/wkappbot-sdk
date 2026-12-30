#!/usr/bin/env python3
import base64, json, math, os, re, sys, urllib.parse, urllib.request
from datetime import datetime, timezone, timedelta

LICENSE_REPO  = "kiexpert/wkappbot-sdk"
GH_API        = "https://api.github.com"
GH_TOKEN      = os.environ.get("GH_LICENSE_TOKEN", "")
PP_CLIENT_ID  = os.environ.get("PAYPAL_CLIENT_ID", "")
PP_SECRET     = os.environ.get("PAYPAL_CLIENT_SECRET", "")
# Default: production. Override PAYPAL_API_BASE=https://api-m.sandbox.paypal.com for sandbox testing.
PP_API_BASE   = os.environ.get("PAYPAL_API_BASE", "https://api-m.paypal.com")
STATE_PATH    = f"/repos/{LICENSE_REPO}/contents/.github/paypal_state.json"
MAX_IDS       = 1000
# PayPal: "a maximum of three hours for executed transactions to appear"; each run looks back further than that.
OVERLAP       = timedelta(hours=4)
WINDOW        = timedelta(days=30)   # one search may span at most 31 days
# After a longer silence than this, a person may have served older payments by hand: none is granted by itself.
STALE         = timedelta(days=3)


def gh(method, path, body=None):
    url = f"{GH_API}{path}"
    data = json.dumps(body).encode() if body else None
    req = urllib.request.Request(
        url, data=data, method=method,
        headers={
            "Authorization": f"Bearer {GH_TOKEN}",
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
            "Content-Type": "application/json",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return json.loads(r.read()) if r.status not in (204, 404) else None
    except urllib.error.HTTPError as e:
        print(f"GitHub API {method} {path} → {e.code}: {e.read().decode()}")
        return None


def tier_from_amount(amount):
    return "sudo" if amount >= 363 else "cdp"


def grant(user, days, amount):
    from license_store import read, write, get_file_sha
    tier = tier_from_amount(amount)
    perm = "write" if tier == "sudo" else "read"
    now  = datetime.now(timezone.utc)

    _, expiries = read(user)
    prev = expiries.get(tier)
    base = prev if prev and prev > now else now
    exp  = base + timedelta(days=days)

    # merge with existing expiries so the other tier is preserved
    new_cdp  = exp  if tier == "cdp"  else expiries.get("cdp")
    new_sudo = exp  if tier == "sudo" else expiries.get("sudo")
    existing_tiers = {t for t, v in expiries.items() if v} | {tier}
    tier_str = "+".join(sorted(existing_tiers))

    sha = get_file_sha(user)
    gh("PUT", f"/repos/{LICENSE_REPO}/collaborators/{user}", {"permission": perm})
    write(user, tier_str, new_cdp, new_sudo, existing_sha=sha)
    print(f"Granted: {user} tier={tier} days={days} expires={exp.date()}")


class Refused(Exception):
    """PayPal answered 401 to the configured keys, or 403 to the search. args: state key, what to say."""


def paypal_token():
    creds = base64.b64encode(f"{PP_CLIENT_ID}:{PP_SECRET}".encode()).decode()
    req = urllib.request.Request(
        f"{PP_API_BASE}/v1/oauth2/token",
        data=b"grant_type=client_credentials",
        headers={"Authorization": f"Basic {creds}", "Content-Type": "application/x-www-form-urlencoded"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return json.loads(r.read())["access_token"]
    except urllib.error.HTTPError as e:
        if e.code == 401:
            raise Refused("auth_failed_on", "PayPal refuses the configured keys (401): no payment can be seen")
        sys.exit(f"::error::PayPal sign-in failed (HTTP {e.code})")


def paypal_transactions(token, start_date, end_date):
    """Every page of the window. Any error ends the run, so the window is asked again next time."""
    found, page = [], 1
    while True:
        params = urllib.parse.urlencode({"start_date": start_date, "end_date": end_date, "fields": "all",
                                         "transaction_status": "S", "page_size": 500, "page": page})
        req = urllib.request.Request(
            f"{PP_API_BASE}/v1/reporting/transactions?{params}",
            headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"},
        )
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                data = json.loads(r.read())
        except urllib.error.HTTPError as e:
            if e.code == 403:
                raise Refused("search_refused_on", "PayPal refuses the search (403): enable Transaction Search for the app")
            sys.exit(f"::error::PayPal transaction search failed (HTTP {e.code}); the window stays unread")
        found += data.get("transaction_details", [])
        if page >= int(data.get("total_pages") or 0):
            return found
        page += 1


def load_state():
    raw = gh("GET", STATE_PATH)
    if not (raw and raw.get("content")):
        sys.exit("::error::the payment state could not be read; nothing was done")
    state = json.loads(base64.b64decode(raw["content"]).decode())
    state["_sha"] = raw.get("sha")
    return state


def save_state(state):
    encoded = base64.b64encode(json.dumps({k: v for k, v in state.items() if k != "_sha"}, indent=2).encode()).decode()
    body = {"message": "chore(paypal): update state [skip ci]", "content": encoded}
    if state.get("_sha"):
        body["sha"] = state["_sha"]
    result = gh("PUT", STATE_PATH, body)
    if not result:
        sys.exit("::error::the payment state could not be saved; stopping before anything is done twice")
    state["_sha"] = result.get("content", {}).get("sha")


# What a buyer is told to write (SUBSCRIBE.md): @id, or github:id. A bare word could be anything ("thanks").
NOTE = re.compile(r"(?:@|github\s*:\s*@?)([a-z0-9](?:-?[a-z0-9]){0,38})", re.I)


def parse_github_user(note):
    m = NOTE.fullmatch((note or "").strip())
    return m.group(1) if m else None


def paid_before(info, moment):
    try:
        return datetime.fromisoformat(info["transaction_initiation_date"]) < moment
    except (KeyError, ValueError, TypeError):
        return True  # no readable date: treated as old


def main():
    if not GH_TOKEN:
        print("GH_LICENSE_TOKEN not set -- skipping license check (CI environment)")
        sys.exit(0)

    # Test mode: skip PayPal API, directly grant to test user
    test_user = os.environ.get("TEST_USER", "").strip()
    if test_user:
        test_amount = float(os.environ.get("TEST_AMOUNT", "8"))
        days = max(1, math.floor(test_amount * 30 / 100))
        print(f"[TEST MODE] Granting {days} days to @{test_user} (${test_amount:.0f})")
        grant(test_user, days, test_amount)
        return

    if not PP_CLIENT_ID or not PP_SECRET:
        print("Error: PAYPAL_CLIENT_ID / PAYPAL_CLIENT_SECRET not set")
        sys.exit(1)

    state = load_state()
    processed = list(state.get("processed_ids", []))  # oldest first, so the cut drops the oldest
    seen = set(processed)
    now = datetime.now(timezone.utc)

    last_checked = state.get("last_checked")
    last = datetime.fromisoformat(last_checked) if last_checked else now - timedelta(hours=24)
    start = last - OVERLAP
    stale = now - last > STALE
    manual = 0  # paid, but nothing could be granted: a person has to look
    try:
        token = paypal_token()
        while True:
            end = min(start + WINDOW, now)
            transactions = paypal_transactions(token, start.isoformat(), end.isoformat())
            print(f"Fetched {len(transactions)} transactions from {start.date()} to {end.date()}")
            for tx in transactions:
                info = tx.get("transaction_info", {})
                tid = info.get("transaction_id", "")
                money = info.get("transaction_amount", {})
                amount = float(money.get("value", "0"))
                if not tid or tid in seen or amount <= 0:  # money going out is not a purchase
                    continue
                MAX_DAYS_PER_GRANT = 180  # cap: prevent runaway stacking from large single payments
                days = min(MAX_DAYS_PER_GRANT, math.floor(amount * 30 / 100))
                user = parse_github_user(info.get("transaction_note", ""))
                old = stale and paid_before(info, now - STALE)
                if old or money.get("currency_code") != "USD" or days <= 0 or not user:
                    manual += 1
                    print(f"::warning::PayPal payment ending {tid[-4:]} cannot be granted by itself (old, currency, amount or note)")
                else:
                    grant(user, days, amount)
                processed.append(tid)
                seen.add(tid)
                # Saved at once: a later failure must not grant this one again.
                state["processed_ids"] = processed[-MAX_IDS:]
                save_state(state)
            state["last_checked"] = max(end, last).isoformat()
            save_state(state)
            if end >= now:
                break
            start = end
        state.pop("auth_failed_on", None)
        state.pop("search_refused_on", None)
        save_state(state)

    except Refused as refused:
        # Red once a day, not at every 15-minute run; last_checked stays, so nothing is skipped.
        key, message = refused.args
        today = now.date().isoformat()
        if state.get(key) == today:
            print("PayPal still refuses (reported today)")
            return
        state[key] = today
        save_state(state)
        sys.exit("::error::" + message)

    print("State updated.")
    # Red only after every other payment is served and the state is saved: GitHub then mails the owner.
    if manual:
        sys.exit(f"::error::{manual} PayPal payment(s) need a manual look in PayPal activity: nothing was granted")


if __name__ == "__main__":
    main()
