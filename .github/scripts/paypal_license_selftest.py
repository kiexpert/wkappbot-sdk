#!/usr/bin/env python3
"""Offline checks of paypal_license.py: PayPal, GitHub and the licence store are stubs; nothing leaves the machine."""
import base64, contextlib, io, json, os, sys, types, urllib.error, urllib.parse, urllib.request
from datetime import datetime, timezone, timedelta

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
for k in ("TEST_USER", "TEST_AMOUNT", "PAYPAL_API_BASE"):
    os.environ.pop(k, None)
os.environ.update(GH_LICENSE_TOKEN="made-up", PAYPAL_CLIENT_ID="made-up", PAYPAL_CLIENT_SECRET="made-up-secret")
granted = []
store = types.ModuleType("license_store")
store.read = lambda u: ("", {}); store.get_file_sha = lambda u: None
store.write = lambda u, *a, **k: granted.append(u)
sys.modules["license_store"] = store
import paypal_license as p

world = {}


def reset(txs=(), token=200, search=200, age=timedelta(minutes=15), pages=1):
    granted.clear()
    last = (datetime.now(timezone.utc) - age).isoformat()
    world.update(txs=list(txs), token=token, search=search, urls=[], pages=pages,
                 state={"processed_ids": [], "last_checked": last})
    return last


def gh(method, path, body=None):
    if "paypal_state" not in path:
        return {}
    if method == "PUT":
        world["state"] = json.loads(base64.b64decode(body["content"]))
        return {"content": {"sha": "s"}}
    return {"content": base64.b64encode(json.dumps(world["state"]).encode()).decode(), "sha": "s"}


def urlopen(req, timeout=0):
    url = req.full_url
    world["urls"].append(url)
    code = world["token"] if url.endswith("/oauth2/token") else world["search"]
    if code != 200:
        raise urllib.error.HTTPError(url, code, "no", {}, io.BytesIO(b"body that must not be printed"))
    if url.endswith("/oauth2/token"):
        return io.BytesIO(b'{"access_token": "made-up-token"}')
    page = int(urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)["page"][0])
    part = world["txs"][page - 1::world["pages"]]
    return io.BytesIO(json.dumps({"transaction_details": part, "total_pages": world["pages"]}).encode())


p.gh, urllib.request.urlopen = gh, urlopen


def tx(tid, value, note, currency="USD", age=timedelta(hours=1)):
    when = (datetime.now(timezone.utc) - age).strftime("%Y-%m-%dT%H:%M:%S+0000")
    return {"transaction_info": {"transaction_id": tid, "transaction_note": note, "transaction_initiation_date": when,
                                 "transaction_amount": {"value": value, "currency_code": currency}}}


def run():
    out = io.StringIO()
    code = 0
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
        try:
            p.main()
        except SystemExit as e:
            code = 0 if e.code in (None, 0) else 1
            print(e.code)
    text = out.getvalue()
    assert "made-up-secret" not in text and "made-up-token" not in text and "must not be printed" not in text
    return code, text


def main():
    # (a) a refused key is red once a day, and the window stays.
    last = reset(token=401)
    assert run()[0] == 1 and run()[0] == 0 and world["state"]["last_checked"] == last
    world["state"]["auth_failed_on"] = "2000-01-01"
    assert run()[0] == 1
    # (b) the documented address; any API error is red and does not move on.
    for status in (404, 500):
        last = reset(search=status)
        assert run()[0] == 1 and world["state"]["last_checked"] == last, status
    last = reset(search=403)
    code, text = run()
    assert code == 1 and "enable Transaction Search" in text and run()[0] == 0 and world["state"]["last_checked"] == last
    reset(); run()
    assert "/v1/reporting/transactions?" in world["urls"][-1]
    # (c) the window overlaps, long gaps are cut into windows, every page is read, nobody is served twice.
    last = reset([tx("T1", "100", "@first"), tx("T2", "100", "@second")], pages=2)
    assert run()[0] == 0 and granted == ["first", "second"]
    start = urllib.parse.parse_qs(urllib.parse.urlsplit(world["urls"][1]).query)["start_date"][0]
    assert datetime.fromisoformat(last) - datetime.fromisoformat(start) == p.OVERLAP >= timedelta(hours=3)
    assert run()[0] == 0 and granted == ["first", "second"]
    reset(age=timedelta(days=100)); run()
    assert sum("/reporting/" in u for u in world["urls"]) == 4
    # After a long silence, older payments are a manual look; newer ones are served.
    reset([tx("O1", "100", "@older", age=timedelta(days=40)), tx("N1", "100", "@newer")], age=timedelta(days=100))
    code, text = run()
    assert code == 1 and granted == ["newer"] and "1 PayPal payment(s)" in text
    # (d) only the form a buyer is told to write; the rest is a manual look, red after the others are served.
    for note, user in [("@octo-cat", "octo-cat"), (" @octo ", "octo"), ("GitHub: octo", "octo"), ("github:@octo", "octo"),
                       ("octo", None), ("thanks", None), ("thanks for the tool", None), ("github id @octo", None),
                       ("my id is @octo", None), ("@a--b", None), ("", None)]:
        assert p.parse_github_user(note) == user, note
    reset([tx("A1", "100", "thanks for the tool"), tx("A2", "100", "@octo"), tx("A3", "1", "tiny"),
           tx("A4", "50000", "won", "KRW"), tx("A5", "-20", "")])
    code, text = run()
    assert code == 1 and granted == ["octo"] and "3 PayPal payment(s)" in text and "thanks" not in text
    assert run()[0] == 0 and granted == ["octo"]
    print("PAYPAL SELFTEST PASS")


if __name__ == "__main__":
    main()
