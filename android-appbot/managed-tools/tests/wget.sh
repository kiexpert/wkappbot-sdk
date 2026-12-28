#!/bin/sh
# Black-box tests: wktools wget against the real GNU wget, on a local HTTP server.
# Usage: sh wget.sh WKTOOLS_BINARY      (no argument: prints a PASS line and exits 0)
unset http_proxy https_proxy all_proxy no_proxy HTTP_PROXY HTTPS_PROXY ALL_PROXY NO_PROXY

if [ $# -eq 0 ]; then
    echo "PASS wget tests: no WKTOOLS_BINARY given, nothing to run"
    exit 0
fi
[ -f "$1" ] || { echo "FAIL binary not found: $1"; exit 1; }
BIN=$(cd "$(dirname "$1")" && pwd)/$(basename "$1")
command -v wget >/dev/null 2>&1 || { echo "FAIL real wget is not installed"; exit 1; }
command -v python3 >/dev/null 2>&1 || { echo "FAIL python3 is not installed"; exit 1; }

# A binary named wget is already the tool; otherwise it is the wktools multi-tool.
case $(basename "$BIN") in
    wget|wget.exe) ours() { "$BIN" "$@"; } ;;
    *) ours() { "$BIN" wget "$@"; } ;;
esac

W=$(mktemp -d "${TMPDIR:-/tmp}/wgettest.XXXXXX") || exit 1
cat > "$W/server.py" <<'PYEOF'
import http.server, os, sys

BODY = b"hello world\n"
HANGUL = "/hangul/\ud55c\uae00.txt"

class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"

    def log_message(self, *args):
        pass

    def reply(self, code, body=b"", extra=()):
        self.send_response(code)
        for key, value in extra:
            self.send_header(key, value)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def ranged(self, body, use_range):
        rng = self.headers.get("Range")
        if not use_range or not rng or not rng.startswith("bytes=") or not rng.endswith("-"):
            return self.reply(200, body)
        start = int(rng[6:-1])
        if start >= len(body):
            return self.reply(416, b"", [("Content-Range", "bytes */%d" % len(body))])
        part = [("Content-Range", "bytes %d-%d/%d" % (start, len(body) - 1, len(body)))]
        return self.reply(206, body[start:], part)

    def do_GET(self):
        path = urllib_path(self.path)
        use_range = not path.startswith("/norange/")
        if not use_range:
            path = path[len("/norange"):]
        if path == "/hello.txt":
            return self.ranged(BODY, use_range)
        if path == HANGUL:
            return self.reply(200, b"hangul body\n")
        if path == "/dir/":
            return self.reply(200, b"index page\n")
        if path == "/redir":
            return self.reply(302, b"", [("Location", "/hello.txt")])
        if path == "/loop":
            return self.reply(302, b"", [("Location", "/loop")])
        if path == "/xhost":
            # 127.0.0.2 is a different host from 127.0.0.1, so credentials must not follow.
            target = "http://127.0.0.2:%d/echo" % self.server.server_address[1]
            return self.reply(302, b"", [("Location", target)])
        if path == "/echo":
            lines = ""
            for name in ("X-Test", "Authorization", "Cookie"):
                if self.headers.get(name) is not None:
                    lines += "%s: %s\n" % (name, self.headers.get(name))
            return self.reply(200, lines.encode())
        if path == "/err":
            return self.reply(500, b"boom")
        return self.reply(404, b"nope")

def urllib_path(raw):
    import urllib.parse
    return urllib.parse.unquote(urllib.parse.urlsplit(raw).path)

server = http.server.ThreadingHTTPServer(("0.0.0.0", 0), Handler)
tmp = sys.argv[1] + ".tmp"
with open(tmp, "w") as f:
    f.write(str(server.server_address[1]))
os.replace(tmp, sys.argv[1])
server.serve_forever()
PYEOF

python3 -I "$W/server.py" "$W/port" &
SRV=$!
trap 'kill $SRV 2>/dev/null; rm -rf "$W"' EXIT
i=0
while [ ! -s "$W/port" ] && [ $i -lt 100 ]; do sleep 0.1; i=$((i + 1)); done
[ -s "$W/port" ] || { echo "FAIL test server did not start"; exit 1; }
B="http://127.0.0.1:$(cat "$W/port")"

# Setup functions run inside the test directory before each tool.
noop() { :; }
partial_hello() { printf 'hello ' > hello.txt; }
full_hello() { printf 'hello world\n' > hello.txt; }
old_hello() { printf 'old' > hello.txt; }

TOTAL=0
PASS=0

# compare NAME SETUP ARGS...: run real wget and wktools wget in fresh dirs, compare exit code, files, stdout.
compare() {
    name=$1; setup=$2; shift 2
    TOTAL=$((TOTAL + 1))
    root="$W/case$TOTAL"
    mkdir -p "$root/real" "$root/ours"
    (cd "$root/real" && "$setup"; wget "$@" > "$root/real.out" 2> "$root/real.err"); rc_real=$?
    (cd "$root/ours" && "$setup"; ours "$@" > "$root/ours.out" 2> "$root/ours.err"); rc_ours=$?
    why=""
    [ "$rc_real" = "$rc_ours" ] || why="exit $rc_ours, real wget $rc_real"
    diff -r "$root/real" "$root/ours" > /dev/null 2>&1 || why="${why:+$why; }files differ"
    cmp -s "$root/real.out" "$root/ours.out" || why="${why:+$why; }stdout differs"
    report "$name" "$why" "exit $rc_ours"
}

# expect NAME WANT_EXIT SETUP ARGS...: check only the wktools exit code (no real-wget comparison).
expect() {
    name=$1; want=$2; setup=$3; shift 3
    TOTAL=$((TOTAL + 1))
    root="$W/case$TOTAL"
    mkdir -p "$root"
    (cd "$root" && "$setup"; ours "$@" > /dev/null 2> "$root.err"); rc=$?
    why=""
    [ "$rc" = "$want" ] || why="exit $rc, want $want"
    report "$name" "$why" "exit $rc"
}

report() {
    if [ -z "$2" ]; then
        PASS=$((PASS + 1))
        echo "PASS $1 ($3)"
    else
        echo "FAIL $1: $2"
    fi
}

compare "plain download"                 noop "$B/hello.txt"
compare "-O custom file name"            noop -O out.bin "$B/hello.txt"
compare "-O - writes stdout"             noop -q -O - "$B/hello.txt"
compare "-qO- clustered short options"   noop -qO- "$B/hello.txt"
compare "--output-document=- long form"  noop -q --output-document=- "$B/hello.txt"
compare "-P creates the directory"       noop -P sub/deeper "$B/hello.txt"
compare "redirect keeps URL file name"   noop "$B/redir"
compare "directory URL gives index.html" noop "$B/dir/"
compare "percent-encoded Hangul name"    noop "$B/hangul/%ED%95%9C%EA%B8%80.txt"
compare "existing name gets .1"          old_hello "$B/hello.txt"
compare "HTTP 500 exits 8"               noop "$B/err"
compare "HTTP 404 exits 8, no file"      noop "$B/missing"
compare "redirect loop exits 8"          noop "$B/loop"
compare "connection refused exits 4"     noop "http://127.0.0.1:1/x"
compare "-c resumes with Range"          partial_hello -c "$B/hello.txt"
compare "-c on a complete file (416)"    full_hello -c "$B/hello.txt"
compare "-c, server ignores Range"       partial_hello -c "$B/norange/hello.txt"
compare "--header is sent"               noop -q --header "X-Test: abc" -O echo.txt "$B/echo"
compare "Authorization kept, same host"  noop -q --header "Authorization: Bearer t" -O echo.txt "$B/echo"
compare "Authorization and Cookie dropped on cross-host redirect" noop -q \
    --header "Authorization: Bearer t" --header "Cookie: a=b" --header "X-Test: 1" -O echo.txt "$B/xhost"

# Known differences from real wget, checked against the task spec instead.
expect "-O into missing directory exits 3" 3 noop -O nodir/x.txt "$B/hello.txt"
expect "unsupported option exits 2"       2 noop -r "$B/hello.txt"
expect "unknown long option exits 2"      2 noop --bogus-option "$B/hello.txt"
expect "non-http scheme exits 2"          2 noop ftp://127.0.0.1/x
expect "--version exits 0"                0 noop --version
expect "--help exits 0"                   0 noop --help

echo "RESULT $PASS/$TOTAL"
[ "$PASS" = "$TOTAL" ]
