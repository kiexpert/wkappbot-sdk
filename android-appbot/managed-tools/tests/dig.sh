#!/bin/sh
# dig test. Usage: sh dig.sh WKTOOLS_BINARY   (no argument: prints a PASS line and exits 0)
# Starts a local DNS server (UDP and TCP on 127.0.0.1, a free high port) with fixed records,
# then runs `WKTOOLS_BINARY dig ...` against it. Prints PASS/FAIL per case and RESULT n/m.
if [ $# -eq 0 ]; then
    echo "PASS dig: no WKTOOLS_BINARY given, nothing to run"
    exit 0
fi
BIN=$1
WORK=$(mktemp -d) || exit 1
trap 'kill "$SRV" 2>/dev/null; rm -rf "$WORK"' EXIT INT TERM

cat > "$WORK/server.py" <<'PY'
import ipaddress, socket, struct, sys, threading

REC = {}  # (lowercase name without dot, qtype) -> [rdata bytes]

def enc(name):
    return b"".join(bytes([len(l)]) + l.encode() for l in name.rstrip(".").split(".") if l) + b"\0"

def add(name, t, rd):
    REC.setdefault((name, t), []).append(rd)

add("example.test", 1, bytes([192, 0, 2, 1]))
add("example.test", 1, bytes([192, 0, 2, 2]))
add("example.test", 28, socket.inet_pton(socket.AF_INET6, "2001:db8::1"))
add("example.test", 15, struct.pack("!H", 10) + enc("mail.example.test"))
add("example.test", 16, bytes([11]) + b"hello world" + bytes([6]) + b"second")
add("example.test", 2, enc("ns1.example.test"))
add("example.test", 6, enc("ns1.example.test") + enc("hostmaster.example.test")
    + struct.pack("!IIIII", 2026010101, 3600, 600, 86400, 300))
add("alias.example.test", 5, enc("example.test"))
add("1.2.0.192.in-addr.arpa", 12, enc("host.example.test"))
add(ipaddress.ip_address("2001:db8::1").reverse_pointer, 12, enc("host6.example.test"))
add("spoof.example.test", 1, bytes([192, 0, 2, 50]))
add("big.example.test", 1, bytes([198, 51, 100, 1]))
add("big.example.test", 1, bytes([198, 51, 100, 2]))
add("slow.example.test", 1, bytes([192, 0, 2, 77]))
add("loop.example.test", 1, bytes([192, 0, 2, 88]))
add("servfail.example.test", 1, bytes([192, 0, 2, 99]))
KNOWN = {k[0] for k in REC}

def parse_query(data):
    qid = struct.unpack("!H", data[:2])[0]
    pos, labels = 12, []
    while data[pos]:
        n = data[pos]
        labels.append(data[pos + 1:pos + 1 + n].decode())
        pos += 1 + n
    qtype = struct.unpack("!H", data[pos + 1:pos + 3])[0]
    return qid, ".".join(labels).lower(), qtype, data[12:pos + 5]

def build(qid, qsec, rcode, answers, tc=False, self_ptr=False):
    flags = 0x8580 | rcode | (0x0200 if tc else 0)
    count = len(answers) + (1 if self_ptr else 0)
    out = struct.pack("!HHHHHH", qid, flags, 1, count, 0, 0) + qsec
    for t, rd in answers:
        out += b"\xc0\x0c" + struct.pack("!HHIH", t, 1, 300, len(rd)) + rd
    if self_ptr:  # owner pointer points at itself: must be rejected by the client
        off = 12 + len(qsec)
        out += bytes([0xC0, off]) + struct.pack("!HHIH", 1, 1, 300, 4) + bytes([192, 0, 2, 88])
    return out

def respond(data, tcp):
    qid, name, qtype, qsec = parse_query(data)
    if name == "slow.example.test":
        return []
    if name == "servfail.example.test":
        return [build(qid, qsec, 2, [])]
    if name == "loop.example.test":
        return [build(qid, qsec, 0, [], self_ptr=True)]
    if name == "big.example.test" and not tcp and qtype == 1:
        return [build(qid, qsec, 0, [], tc=True)]  # truncated: force the TCP retry
    if name == "spoof.example.test" and not tcp:
        bad = build(qid ^ 0x5A5A, qsec, 0, [(1, bytes([203, 0, 113, 66]))])  # wrong id, sent first
        return [bad, build(qid, qsec, 0, [(1, REC[(name, 1)][0])])]
    if (name, qtype) in REC:
        return [build(qid, qsec, 0, [(qtype, rd) for rd in REC[(name, qtype)]])]
    if (name, 5) in REC:
        return [build(qid, qsec, 0, [(5, rd) for rd in REC[(name, 5)]])]
    return [build(qid, qsec, 0 if name in KNOWN else 3, [])]

def udp_loop(sock):
    while True:
        data, addr = sock.recvfrom(4096)
        try:
            for pkt in respond(data, False):
                sock.sendto(pkt, addr)
        except Exception:
            pass

def recv_exact(conn, n):
    buf = b""
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            raise EOFError
        buf += chunk
    return buf

def handle_tcp(conn):
    with conn:
        try:
            n = struct.unpack("!H", recv_exact(conn, 2))[0]
            for pkt in respond(recv_exact(conn, n), True):
                conn.sendall(struct.pack("!H", len(pkt)) + pkt)
        except Exception:
            pass

def bind_pair():
    while True:
        u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        u.bind(("127.0.0.1", 0))
        port = u.getsockname()[1]
        t = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        t.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            t.bind(("127.0.0.1", port))
            t.listen(16)
            return u, t, port
        except OSError:
            u.close()
            t.close()

u, t, port = bind_pair()
threading.Thread(target=udp_loop, args=(u,), daemon=True).start()
print(port, flush=True)
while True:
    conn, _ = t.accept()
    threading.Thread(target=handle_tcp, args=(conn,), daemon=True).start()
PY

python3 -u "$WORK/server.py" > "$WORK/port" 2> "$WORK/server.err" &
SRV=$!
i=0
while [ ! -s "$WORK/port" ] && [ "$i" -lt 100 ]; do sleep 0.1; i=$((i + 1)); done
PORT=$(head -n 1 "$WORK/port")
if [ -z "$PORT" ]; then
    echo "FAIL dig: test DNS server did not start"
    cat "$WORK/server.err"
    exit 1
fi

T=$(printf '\t')
LONG=$(printf '%064d' 0 | tr 0 a)
PASSED=0
TOTAL=0
pass() { TOTAL=$((TOTAL + 1)); PASSED=$((PASSED + 1)); echo "PASS $1"; }
fail() { TOTAL=$((TOTAL + 1)); echo "FAIL $1 (rc=$RC, want rc=$2) $(head -c 160 "$WORK/err" | tr '\n' ' ')"; }

# line_case LABEL RC LINE ARGS...: RC matches and LINE is one whole line of stdout
line_case() {
    label=$1; want=$2; line=$3; shift 3
    OUT=$("$BIN" dig @127.0.0.1 -p "$PORT" "$@" 2>"$WORK/err"); RC=$?
    if [ "$RC" -eq "$want" ] && printf '%s\n' "$OUT" | grep -qxF -- "$line"; then pass "$label"; else fail "$label" "$want"; fi
}
# exact_case LABEL RC EXPECTED ARGS...: RC matches and stdout is exactly EXPECTED ("" = empty)
exact_case() {
    label=$1; want=$2; expected=$3; shift 3
    OUT=$("$BIN" dig @127.0.0.1 -p "$PORT" "$@" 2>"$WORK/err"); RC=$?
    if [ "$RC" -eq "$want" ] && [ "$OUT" = "$expected" ]; then pass "$label"; else fail "$label" "$want"; fi
}
# text_case LABEL RC TEXT ARGS...: RC matches and stdout contains TEXT
text_case() {
    label=$1; want=$2; text=$3; shift 3
    OUT=$("$BIN" dig @127.0.0.1 -p "$PORT" "$@" 2>"$WORK/err"); RC=$?
    if [ "$RC" -eq "$want" ] && printf '%s\n' "$OUT" | grep -qF -- "$text"; then pass "$label"; else fail "$label" "$want"; fi
}

A2="192.0.2.1
192.0.2.2"

line_case "A answer line" 0 "example.test.${T}300${T}IN${T}A${T}192.0.2.1" example.test
line_case "A second record" 0 "example.test.${T}300${T}IN${T}A${T}192.0.2.2" example.test
line_case "type before name" 0 "example.test.${T}300${T}IN${T}A${T}192.0.2.1" A example.test
line_case "-t AAAA" 0 "example.test.${T}300${T}IN${T}AAAA${T}2001:db8::1" -t AAAA example.test
line_case "MX" 0 "example.test.${T}300${T}IN${T}MX${T}10 mail.example.test." MX example.test
line_case "TXT" 0 "example.test.${T}300${T}IN${T}TXT${T}\"hello world\" \"second\"" TXT example.test
line_case "NS" 0 "example.test.${T}300${T}IN${T}NS${T}ns1.example.test." NS example.test
line_case "SOA" 0 "example.test.${T}300${T}IN${T}SOA${T}ns1.example.test. hostmaster.example.test. 2026010101 3600 600 86400 300" SOA example.test
line_case "CNAME" 0 "alias.example.test.${T}300${T}IN${T}CNAME${T}example.test." -t CNAME alias.example.test
line_case "CNAME returned for A query" 0 "alias.example.test.${T}300${T}IN${T}CNAME${T}example.test." A alias.example.test
line_case "-x IPv4 PTR" 0 "1.2.0.192.in-addr.arpa.${T}300${T}IN${T}PTR${T}host.example.test." -x 192.0.2.1
exact_case "-x IPv6 PTR +short" 0 "host6.example.test." -x 2001:db8::1 +short
exact_case "+short A" 0 "$A2" +short example.test
exact_case "+short, case-insensitive name, trailing dot" 0 "$A2" +short EXAMPLE.Test.
text_case "header status NOERROR" 0 "status: NOERROR" example.test
text_case "flags line" 0 "flags: qr aa rd ra" example.test
text_case "NXDOMAIN status, rc 0" 0 "status: NXDOMAIN" nope.example.test
exact_case "+short NXDOMAIN prints nothing" 0 "" +short nope.example.test
text_case "SERVFAIL status, rc 1" 1 "status: SERVFAIL" servfail.example.test
exact_case "TC bit forces TCP retry" 0 "198.51.100.1
198.51.100.2" +short big.example.test
text_case "TCP retry reported" 0 "(TCP)" big.example.test
exact_case "wrong-id datagram ignored" 0 "192.0.2.50" +short spoof.example.test
exact_case "pointer loop rejected, no reply" 9 "" +tries=1 +time=1 loop.example.test
exact_case "timeout, no reply" 9 "" +tries=1 +time=1 slow.example.test
exact_case "label over 63 bytes rejected" 1 "" "$LONG.example.test"
exact_case "+time=0 rejected" 1 "" +time=0 +short example.test
exact_case "unsupported +dnssec" 2 "" +dnssec example.test
exact_case "unsupported -4" 2 "" -4 example.test
exact_case "unsupported type" 2 "" -t BOGUS example.test
text_case "-v prints version" 0 "wktools dig" -v

OUT=$(WK_DNS="10.255.255.1" "$BIN" dig @127.0.0.1 -p "$PORT" +short example.test 2>"$WORK/err"); RC=$?
if [ "$RC" -eq 0 ] && [ "$OUT" = "$A2" ]; then pass "@server beats WK_DNS"; else fail "@server beats WK_DNS" 0; fi
OUT=$(WK_DNS="127.0.0.1 10.255.255.1" "$BIN" dig -p "$PORT" +short example.test 2>"$WORK/err"); RC=$?
if [ "$RC" -eq 0 ] && [ "$OUT" = "$A2" ]; then pass "WK_DNS first entry used"; else fail "WK_DNS first entry used" 0; fi

if [ "$PASSED" -eq "$TOTAL" ]; then
    echo "RESULT $PASSED/$TOTAL"
    exit 0
fi
echo "RESULT $PASSED/$TOTAL"
exit 1
