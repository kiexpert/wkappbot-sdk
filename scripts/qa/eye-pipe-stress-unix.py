#!/usr/bin/env python3
"""Hard stress test of the portable eye socket (macOS / Linux): the core CLI client and a raw wire client.
usage: eye-pipe-stress-unix.py <wkappbot-binary> <os-label> [--seq N]
Prints TABLE / CASE name PASS|RED / RESULT n/N lines only (no paths, no daemon stderr, no env values)."""
import base64, collections, glob, hashlib, json, os, re, signal, socket, subprocess, sys, tempfile, threading, time
ERRS = collections.Counter()

BIN = os.path.abspath(sys.argv[1]); LABEL = sys.argv[2]
SEQ = int(sys.argv[sys.argv.index('--seq') + 1]) if '--seq' in sys.argv else 500
WORK = tempfile.mkdtemp(prefix='pipe-stress-')
HQ = os.path.join(WORK, 'hq'); os.makedirs(HQ)
ENV = dict(os.environ, WKAPPBOT_HQ_DIR=HQ); ENV.pop('WKAPPBOT_EYE_DAEMON', None)
tot = ok = 0

def chk(name, cond, detail=''):
    global tot, ok
    tot += 1; ok += bool(cond)
    print(f"CASE {name} {'PASS' if cond else 'RED'} {detail}", flush=True)

def pct(v, p):
    if not v: return float('nan')
    s = sorted(v); return round(s[min(len(s) - 1, max(0, int(-(-p * len(s) // 1)) - 1))], 1)

def row(label, v): return f"| {label} | {pct(v,.5)} | {pct(v,.95)} | {pct(v,.99)} | {pct(v,1.0)} |"

def norm(text):
    return '\n'.join(l for l in text.splitlines() if not l.startswith(('[LOG]', '[ACT]'))).strip()

def cli(args, direct=False, timeout=60):
    env = dict(ENV); 
    if direct: env['WKAPPBOT_EYE_PIPE'] = '0'
    t = time.perf_counter()
    try:
        p = subprocess.run([BIN] + args, env=env, capture_output=True, timeout=timeout)
        return p.returncode, p.stdout.decode('utf-8', 'replace'), (time.perf_counter() - t) * 1000
    except subprocess.TimeoutExpired:
        return -1, '', (time.perf_counter() - t) * 1000

def sock_path():
    g = glob.glob(os.path.join(tempfile.gettempdir(), 'wk-eye-*.sock')); return g[0] if g else None

SENT = threading.local()
def wire(args, path, cwd=WORK, timeout=60):
    """One request: JSON line, then read O<b64 stdout> / E<b64 stderr> / X<code> lines."""
    req = json.dumps([f'__cwd:{cwd}', f'__env:WKAPPBOT_HQ_DIR={HQ}'] + args) + '\n'
    t = time.perf_counter()
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); s.settimeout(timeout)
    try:
        SENT.v = False
        s.connect(path); s.sendall(req.encode()); SENT.v = True; buf = b''
        while b'\nX' not in buf and not buf.startswith(b'X'):
            c = s.recv(1 << 20)
            if not c: break
            buf += c
        out = b''; code = None
        for line in buf.decode().splitlines():
            if line.startswith('O'): out += base64.b64decode(line[1:])
            elif line.startswith('X'): code = int(line[1:])
        return code, out, (time.perf_counter() - t) * 1000
    except Exception as e:
        ERRS[type(e).__name__] += 1
        return None, b'', (time.perf_counter() - t) * 1000
    finally:
        s.close()

def start_eye():
    subprocess.run([BIN, 'eye', 'start'], env=ENV, capture_output=True, timeout=60)
    for _ in range(60):
        if sock_path(): return True
        time.sleep(0.5)
    return False

def stop_eye():
    subprocess.run([BIN, 'eye', 'stop'], env=ENV, capture_output=True, timeout=30)
    subprocess.run(['pkill', '-9', '-f', BIN + ' eye'], capture_output=True)
    for f in glob.glob(os.path.join(tempfile.gettempdir(), 'wk-eye-*.sock')):
        try: os.unlink(f)
        except OSError: pass
    time.sleep(0.5)

def served():
    rc, out, _ = cli(['eye', 'status'])
    import re; m = re.search(r'served=(\d+)', out); return int(m.group(1)) if m else -1

def mkfile(name, text):
    p = os.path.join(WORK, name)
    with open(p, 'w', encoding='utf-8') as f: f.write(text)
    return p

ref_file = mkfile('ref.txt', 'STRESS-REF\nsecond line\n')
rc, ref_out, ms = cli(['file', 'read', ref_file], direct=True)
ref = norm(ref_out)
chk('reference-direct-reply', rc == 0 and 'STRESS-REF' in ref, f'rc={rc} ms={int(ms)}')
stop_eye(); chk('eye-starts', start_eye(), '')
path = sock_path()
if not path: print(f"RESULT {ok}/{tot} {LABEL}"); sys.exit(1)

# 1. warm latency: raw wire calls vs direct CLI calls; CLI pipe path measured with the served counter
code, out, _ = wire(['file', 'read', ref_file], path)
chk('wire-protocol-works', code == 0 and 'STRESS-REF' in norm(out.decode('utf-8', 'replace')), f'code={code}')
w = []; bad = 0
for _ in range(SEQ):
    c, o, m = wire(['file', 'read', ref_file], path); w.append(m)
    if c != 0 or norm(o.decode('utf-8', 'replace')) != ref: bad += 1
d = []; dbad = 0
t0 = time.time()
for _ in range(SEQ):
    c, o, m = cli(['file', 'read', ref_file], direct=True); d.append(m)
    if c != 0 or norm(o) != ref: dbad += 1
print(f"STEP direct calls took {int(time.time()-t0)} s")
before = served(); N = 50; cl = []; cbad = 0
for _ in range(N):
    c, o, m = cli(['file', 'read', ref_file]); cl.append(m)
    if c != 0 or norm(o) != ref: cbad += 1
hits = served() - before
print(f"TABLE 1 warm latency, {SEQ} sequential calls each (ms)"); print('| path | p50 | p95 | p99 | max |'); print('|---|---|---|---|---|')
print(row('eye wire client', w)); print(row('direct CLI (WKAPPBOT_EYE_PIPE=0)', d)); print(row(f'CLI with eye ({N} calls)', cl))
print(f"pipe hit rate: wire {SEQ - bad}/{SEQ} answered correctly; CLI {hits}/{N} served by the eye")
chk('warm-replies-identical', bad == 0 and dbad == 0 and cbad == 0, f'wire_bad={bad} direct_bad={dbad} cli_bad={cbad}')
chk('warm-hit-rate', hits >= 0.95 * N, f'cli_hits={hits}/{N} (needs >= 95%)')

# 2. concurrency: unique file per client, each reply must carry only its own marker
for n in (8, 32):
    files = [mkfile(f'c{n}-{i}.txt', f'STRESS-C{n}-{i}\n') for i in range(n)]
    lat = []; lost = [0]; garbled = [0]; lock = threading.Lock()
    def client(i):
        for _ in range(100):
            c, o, m = wire(['file', 'read', files[i]], path)
            txt = o.decode('utf-8', 'replace')
            with lock:
                lat.append(m)
                if c != 0 or not txt: lost[0] += 1
                elif not re.search(rf'STRESS-C{n}-{i}(?!\d)', txt) or any(re.search(rf'STRESS-C{n}-{j}(?!\d)', txt) for j in range(n) if j != i): garbled[0] += 1
    t0 = time.time(); th = [threading.Thread(target=client, args=(i,)) for i in range(n)]
    [t.start() for t in th]; [t.join() for t in th]
    print(f"STEP concurrency x{n} took {int(time.time()-t0)} s; failed connections by error type: {dict(ERRS) or 'none'}"); ERRS.clear()
    print(f"TABLE 2 concurrency {n} clients x 100 calls (ms)"); print('| clients | p50 | p95 | p99 | max |'); print('|---|---|---|---|---|'); print(row(str(n), lat))
    chk(f'concurrency-{n}-no-lost-no-garbled', lost[0] == 0 and garbled[0] == 0, f'lost={lost[0]} garbled={garbled[0]}')

# 3. cold start: eye absent, consecutive CLI calls until the eye serves one
first = []; hit_try = []; cold_bad = 0
for _ in range(10):
    stop_eye(); hit = 'none'
    for t in (1, 2, 3):
        b = served() if sock_path() else 0
        c, o, m = cli(['file', 'read', ref_file])
        if t == 1: first.append(m)
        if c != 0 or norm(o) != ref: cold_bad += 1
        if sock_path() and hit == 'none' and served() > b: hit = f'try{t}'
    hit_try.append(hit)
print('TABLE 3 cold start, 10 trials (first call = eye absent)'); print('| metric | value |'); print('|---|---|')
print(f"| time to first reply p50 / max ms | {pct(first,.5)} / {pct(first,1.0)} |")
print('| served by the eye on | ' + ', '.join(f'{k} x{hit_try.count(k)}' for k in sorted(set(hit_try))) + ' |')
chk('cold-replies-correct', cold_bad == 0, f'garbled/failed={cold_bad}')

# 4. crash recovery: SIGKILL the eye while 4 CLI clients are mid-burst
stop_eye(); start_eye()
fails = [0]; flock = threading.Lock(); codes = []
def burst():
    for _ in range(40):
        c, o, m = cli(['file', 'read', ref_file])
        if c != 0 or norm(o) != ref:
            with flock: fails[0] += 1; codes.append(c)
th = [threading.Thread(target=burst) for _ in range(4)]; [t.start() for t in th]
time.sleep(2.0)
killed = subprocess.run(['pkill', '-9', '-f', BIN + ' eye'], capture_output=True).returncode == 0
[t.join() for t in th]
chk('crash-burst-zero-failures', fails[0] == 0 and killed, f'failures={fails[0]} exit_codes={sorted(set(codes))} eye_killed={killed}')
# the portable eye has no supervisor, so "comes back" is out of scope; what must hold is that a client does not hang on the dead eye's leftover socket
t0 = time.time(); c, o, m = cli(['file', 'read', ref_file], timeout=30)
chk('crash-client-falls-back-after-kill', c == 0 and norm(o) == ref and m < 5000, f'rc={c} reply_ok={norm(o) == ref} in {int(m)} ms (must be < 5000; no auto-restart on this build by design)')

# 5. large payload and Korean text, byte-identical wire vs direct
stop_eye(); start_eye(); path = sock_path()
big = mkfile('big.txt', ''.join(f'line {i} ' + 'x' * 60 + ' 한글\n' for i in range(30000)))
BIGARGS = ['--limit', '100000', '--raw']  # the elided read is capped near 7 KB; --raw returns the whole file
dc, do, _ = cli(['file', 'read', big] + BIGARGS, direct=True, timeout=120); wc, wo, _ = wire(['file', 'read', big] + BIGARGS, path, timeout=120)
print(f"large reply: direct {len(do)} chars, wire {len(wo)} bytes")
chk('large-reply-over-1MB', len(do.encode()) > 1 << 20 and len(wo) > 1 << 20, f'direct={len(do.encode())} wire={len(wo)}')
chk('large-reply-identical', dc == 0 and wc == 0 and norm(do) == norm(wo.decode('utf-8', 'replace')), '')
ko = mkfile('한글-경로-테스트.txt', '안녕하세요 대변인 좌석 1211\n거절을 지우는 법\n')
kc, ko_d, _ = cli(['file', 'read', ko], direct=True); kw, ko_w, _ = wire(['file', 'read', ko], path)
ko_wt = ko_w.decode('utf-8', 'replace')
chk('korean-roundtrip-identical', kc == 0 and kw == 0 and norm(ko_d) == norm(ko_wt) and '안녕하세요 대변인 좌석 1211' in ko_wt and '거절을 지우는 법' in ko_wt, '')

# 6. stale socket: (a) a leftover socket file with no server, (b) a server that accepts and never answers
stop_eye(); p = os.path.join(tempfile.gettempdir(), os.path.basename(path or 'wk-eye-00000000.sock'))
s = socket.socket(socket.AF_UNIX); s.bind(p); s.close()           # file stays, nobody listens
b = []; bad = 0
for _ in range(3):
    c, o, m = cli(['file', 'read', ref_file], timeout=30); b.append(m)
    if c != 0 or norm(o) != ref: bad += 1
chk('stale-socket-no-listener', bad == 0 and max(b) < 10000, f'max={int(max(b))} ms (must be < 10000) failures={bad}')
os.unlink(p)
srv = socket.socket(socket.AF_UNIX); srv.bind(p); srv.listen(8); held = []
def hold():
    while True:
        try: held.append(srv.accept()[0])
        except OSError: return
threading.Thread(target=hold, daemon=True).start()
c, o, m = cli(['file', 'read', ref_file], timeout=170)
print(f"TABLE 6 stale socket: leftover file max {int(max(b))} ms; server that never answers returned rc={c} after {int(m)} ms (bound waited 170000 ms; the client's default reply timeout is 120 s)")
chk('stale-socket-silent-server-no-hang', c != -1 and m < 150000, f'rc={c} after {int(m)} ms (must return < 150000; exit 3 is the documented silent-socket answer)')
srv.close()
try: os.unlink(p)
except OSError: pass
# 7. eye stop during a 32-client burst: every request that was sent must get its complete reply; no daemon left after 6 s
stop_eye(); start_eye(); path = sock_path()
files7 = [mkfile(f's{i}.txt', f'STRESS-S{i}\n') for i in range(32)]
cut = [0]; done_ok = [0]; refused = [0]; l7 = threading.Lock(); t_stop = [None]
def burst7(i):
    end = time.time() + 4
    while time.time() < end:
        c, o, m = wire(['file', 'read', files7[i]], path, timeout=20)
        txt = o.decode('utf-8', 'replace')
        with l7:
            if c == 0 and re.search(rf'STRESS-S{i}(?!\d)', txt): done_ok[0] += 1
            elif getattr(SENT, 'v', False): cut[0] += 1
            else: refused[0] += 1
            if c is None and not getattr(SENT, 'v', False) and t_stop[0] is not None: pass
th = [threading.Thread(target=burst7, args=(i,)) for i in range(32)]; [t.start() for t in th]
time.sleep(0.7); t_stop[0] = time.time()
sp = subprocess.run([BIN, 'eye', 'stop'], env=ENV, capture_output=True, timeout=60)
[t.join() for t in th]
time.sleep(max(0, 6 - (time.time() - t_stop[0])))
alive = subprocess.run(['pgrep', '-f', BIN + ' eye'], capture_output=True).returncode == 0
print(f"TABLE 7 eye stop under load: {done_ok[0]} complete replies, {cut[0]} cut replies (sent, no complete answer), {refused[0]} refused after stop; daemon alive after 6 s: {alive}")
chk('stop-under-load-no-cut-reply', cut[0] == 0 and done_ok[0] > 0, f'cut={cut[0]} complete={done_ok[0]} refused={refused[0]}')
chk('stop-leaves-no-daemon', not alive, f'alive_after_6s={alive}')
stop_eye()
print(f"RESULT {ok}/{tot} {LABEL}")
sys.exit(tot - ok)
