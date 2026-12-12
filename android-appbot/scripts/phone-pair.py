#!/usr/bin/env python3
"""Pairs a FRESH client with a phone's AppBot through the normal owner-approved OAuth road (the same road a brand-new user takes) and writes the
access token to a file that only the next step reads. Nothing is stored: the one-time pairing code is shown on the phone (Settings -> pairing), is
used once here, and the token lives for this run only.

  APPBOT_BASE          the phone's public endpoint without /mcp (default https://wkappbot-mcp.kiexpert.workers.dev)
  APPBOT_PAIRING_CODE_FILE  a file holding the ONE-TIME owner code the phone shows (the single human step of this road); a file, not an env
                       var, so the code never appears in a log's env block. APPBOT_PAIRING_CODE is accepted for a local run.
  APPBOT_TOKEN_FILE    where to write the access token (mode 0600)
Exit 0 and a SKIP line when no code is given; non-zero with the failing step named when the road breaks.
"""
import base64, hashlib, json, os, sys, urllib.error, urllib.parse, urllib.request

BASE = os.environ.get("APPBOT_BASE", "https://wkappbot-mcp.kiexpert.workers.dev").rstrip("/")
CODE_FILE = os.environ.get("APPBOT_PAIRING_CODE_FILE", "")
CODE = open(CODE_FILE).read().strip() if CODE_FILE and os.path.exists(CODE_FILE) else os.environ.get("APPBOT_PAIRING_CODE", "")
OUT = os.environ.get("APPBOT_TOKEN_FILE", "")
REDIRECT = "https://chatgpt.com/connector_platform_oauth_redirect"
if not CODE:
    print("SKIP: no pairing code (APPBOT_PAIRING_CODE_FILE; read the one-time code off the phone's pairing screen)"); sys.exit(0)
if not OUT:
    print("FAIL: APPBOT_TOKEN_FILE is required"); sys.exit(2)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k): return None


opener = urllib.request.build_opener(NoRedirect)


def req(path, method="GET", data=None):
    headers = {"Accept": "application/json"}
    if isinstance(data, dict):
        data = urllib.parse.urlencode(data).encode(); headers["Content-Type"] = "application/x-www-form-urlencoded"
    elif isinstance(data, (bytes, str)):
        data = data.encode() if isinstance(data, str) else data; headers["Content-Type"] = "application/json"
    r = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
    try:
        with opener.open(r, timeout=20) as resp:
            return resp.status, dict(resp.headers), resp.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers), e.read().decode()


def step(name, ok, detail=""):
    print(("PASS" if ok else "FAIL") + ": " + name + (" -- " + detail if detail else ""), flush=True)
    if not ok: sys.exit(1)


st, _, body = req("/register", "POST", json.dumps({"redirect_uris": [REDIRECT], "token_endpoint_auth_method": "none", "grant_types": ["authorization_code", "refresh_token"]}))
step("register a fresh client (dynamic client registration)", st == 201, "HTTP %d" % st)
client_id = json.loads(body)["client_id"]
verifier = base64.urlsafe_b64encode(os.urandom(48)).decode().rstrip("=")
challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
params = {"response_type": "code", "client_id": client_id, "redirect_uri": REDIRECT, "code_challenge": challenge, "code_challenge_method": "S256",
          "resource": BASE + "/mcp", "scope": "appbot:control offline_access", "state": "phone-suite"}
st, _, html = req("/authorize?" + urllib.parse.urlencode(params))
step("the phone serves its owner approval form", st == 200 and "one-time" in html.lower(), "HTTP %d" % st)
st, headers, _ = req("/authorize", "POST", {**params, "owner_code": CODE})
loc = headers.get("Location", "")
grant = urllib.parse.parse_qs(urllib.parse.urlparse(loc).query).get("code", [""])[0]
step("the owner code approved the pairing (one-time, used now)", st == 302 and loc.startswith(REDIRECT) and len(grant) >= 32, "HTTP %d" % st)
st, _, body = req("/token", "POST", {"grant_type": "authorization_code", "client_id": client_id, "code": grant, "redirect_uri": REDIRECT, "code_verifier": verifier, "resource": BASE + "/mcp"})
step("PKCE code exchange gave an access token", st == 200, "HTTP %d" % st)
token = json.loads(body)["access_token"]
fd = os.open(OUT, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
with os.fdopen(fd, "w") as f: f.write(token)
print("token written to the run's private file (never printed)")
