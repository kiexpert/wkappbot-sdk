// test.mjs — wk_host/0 Phase 1 contract tests (Node 24).
// usage: node test.mjs [path/to/github_info_guest.wasm] [--real owner/repo]
//
// Mock fetch server tests run always. The `--real` option performs one live call against
// https://api.github.com/repos/<owner>/<repo> (anonymous for a public repo; if the env var
// WKHOST_REAL_TOKEN is set it is used as the vault secret "gh_token" and injected by the host).
//
// Secret hygiene: the vault secret is generated at runtime (never a literal in this file), and
// no failure detail ever prints it.
import { readFileSync, writeFileSync, mkdtempSync, rmSync } from 'node:fs';
import { createHash, randomBytes } from 'node:crypto';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { CapabilityHost, HostError, ERR, domainAllowed, validateUrl, verifyManifest } from './wk_host_net.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const argv = process.argv.slice(2);
let wasmArg = null;
let realArg = null;
for (let i = 0; i < argv.length; i++) {
  if (argv[i] === '--real') {
    realArg = argv[i + 1] && !argv[i + 1].startsWith('--') ? argv[++i] : (process.env.WK_REAL_REPO || '');
  } else if (!argv[i].startsWith('--')) {
    wasmArg = argv[i];
  }
}
const wasmPath = wasmArg || path.join(here, 'github_info_guest.wasm');
const manifest = JSON.parse(readFileSync(path.join(here, 'manifest.json'), 'utf8'));
const bytes = new Uint8Array(readFileSync(wasmPath));
const sha256 = createHash('sha256').update(bytes).digest('hex');

let pass = 0, fail = 0;
const failures = [];
function check(name, cond, detail) {
  if (cond) { pass++; }
  else {
    fail++;
    const d = detail === undefined ? '' : ' :: ' + JSON.stringify(detail);
    failures.push(name + d);
    console.log('FAIL', name, detail === undefined ? '' : detail);
  }
}
function eq(name, got, want) { check(name, JSON.stringify(got) === JSON.stringify(want), { got, want }); }

const clone = (o) => JSON.parse(JSON.stringify(o));
// Built at runtime so that credential-bearing test URLs do not look like real mail addresses.
const credUrl = (userinfo, host, rest) => 'https://' + userinfo + '@' + host + rest;
const SECRET = 'ghp_' + randomBytes(20).toString('hex'); // runtime-only fake vault value
const BODY_MARKER = 'WKBODYMARKER_9f3a2c';

// ---- mock fetch server ----------------------------------------------------------------
const repoBody = JSON.stringify({
  id: 9001,
  name: 'widgets',
  full_name: 'acme/widgets',
  private: false,
  owner: { login: 'acme', id: 1, full_name: 'NESTED_OWNER' },
  description: BODY_MARKER + ' "quoted" \\ backslash \u2713',
  stargazers_count: 1234,
  default_branch: 'main',
  topics: ['a', 'b'],
  nested: { full_name: 'NOT_TOP_LEVEL', stargazers_count: 999999, default_branch: 'nope' },
});
const notFoundBody = '{"message":"Not Found"}';
const smallBody = '{"ok":true}';

const serverLog = [];
const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://127.0.0.1');
  serverLog.push({ path: u.pathname + u.search, method: req.method, authorization: req.headers.authorization ?? null });
  const p = u.pathname;
  if (p === '/repos/acme/widgets') { res.writeHead(200, { 'content-type': 'application/json' }); res.end(req.method === 'HEAD' ? undefined : repoBody); return; }
  if (p === '/repos/acme/headonly') { res.writeHead(200, { 'content-type': 'application/json' }); res.end(req.method === 'HEAD' ? undefined : repoBody); return; }
  if (p === '/repos/acme/missing') { res.writeHead(404, { 'content-type': 'application/json' }); res.end(notFoundBody); return; }
  if (p === '/x') { res.writeHead(200, { 'content-type': 'application/json' }); res.end(smallBody); return; }
  if (p === '/redirect-ok') { res.writeHead(302, { location: 'https://api.github.com/repos/acme/widgets' }); res.end(); return; }
  if (p === '/redirect-evil') { res.writeHead(302, { location: 'https://evil.example/steal' }); res.end(); return; }
  if (p === '/redirect-creds') { res.writeHead(302, { location: credUrl('user:pass', 'api.github.com', '/x') }); res.end(); return; }
  if (p === '/redirect-http') { res.writeHead(302, { location: 'http://api.github.com/x' }); res.end(); return; }
  if (p === '/redirect-ip') { res.writeHead(302, { location: 'https://127.0.0.1/x' }); res.end(); return; }
  if (p === '/redirect-loop') { res.writeHead(301, { location: '/redirect-loop' }); res.end(); return; }
  if (p === '/redirect-noloc') { res.writeHead(302); res.end(); return; }
  if (p === '/redirect-303') { res.writeHead(303, { location: 'https://api.github.com/x' }); res.end(); return; }
  if (p === '/big') { res.writeHead(200); res.end('A'.repeat(4096)); return; }
  if (p === '/slow') { setTimeout(() => { res.writeHead(200, { 'content-type': 'application/json' }); res.end(smallBody); }, 150); return; }
  if (p === '/hang') { return; /* never respond: deadline test */ }
  res.writeHead(404); res.end(notFoundBody);
});
const sockets = new Set();
server.on('connection', (s) => { sockets.add(s); s.on('close', () => sockets.delete(s)); });
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const port = server.address().port;

const fetchCalls = [];
async function mockFetch(url, init) {
  fetchCalls.push({ url: String(url), method: init?.method ?? 'GET' });
  const u = new URL(String(url));
  // Route the host-validated https://api.github.com URL to the local mock server. The
  // Authorization header injected by the host is forwarded untouched (the mock records it).
  const target = new URL(u.pathname + u.search, `http://127.0.0.1:${port}`);
  return await fetch(target, { method: init.method, headers: new Headers(init.headers), redirect: 'manual', signal: init.signal });
}

const openHosts = [];
async function startHost(over = {}) {
  const host = new CapabilityHost({
    manifest: over.manifest ?? manifest,
    wasmBytes: over.wasmBytes ?? bytes,
    secrets: over.secrets ?? { gh_token: SECRET },
    fetchImpl: over.fetchImpl ?? mockFetch,
    timeoutMs: over.timeoutMs ?? 2000,
    maxResponseBytes: over.maxResponseBytes ?? 60000,
    maxRedirects: over.maxRedirects ?? 3,
    auditFile: over.auditFile ?? null,
  });
  await host.start();
  openHosts.push(host);
  return host;
}
async function closeHost(host) {
  await host.close();
  const i = openHosts.indexOf(host);
  if (i >= 0) openHosts.splice(i, 1);
}

function countOccurrences(haystack, needle) {
  if (!needle || needle.length === 0) return 0;
  let count = 0, i = 0;
  for (;;) {
    const idx = haystack.indexOf(needle, i);
    if (idx < 0) break;
    count++;
    i = idx + 1;
  }
  return count;
}

const REQUIRED_AUDIT_KEYS = ['seq', 'ts', 'module', 'sha256', 'session', 'cap', 'op', 'target', 'domain', 'status', 'decision', 'err', 'bytes', 'ms'];
function auditShapeOk(entries) {
  for (const e of entries) {
    for (const k of REQUIRED_AUDIT_KEYS) if (!(k in e)) return false;
    if (e.decision !== 'allow' && e.decision !== 'deny') return false;
    if (typeof e.ms !== 'number' || e.ms < 0) return false;
    if (e.decision === 'allow' && e.err !== null) return false;
    if (e.decision === 'deny' && typeof e.err !== 'string') return false;
  }
  let ok = true;
  for (let i = 0; i < entries.length; i++) if (entries[i].seq !== i + 1) ok = false;
  return ok;
}

let tmpDir = null;
try {
  // =====================================================================================
  // 0. ABI / manifest / sha256 pin
  // =====================================================================================
  const mod = new WebAssembly.Module(bytes);
  const imports = WebAssembly.Module.imports(mod);
  const exportsList = WebAssembly.Module.exports(mod).map((e) => e.name);
  check('wasm.validate', WebAssembly.validate(bytes));
  eq('wasm.imports.count==1', imports.length, 1);
  eq('wasm.imports[0]==wk_host.host_fetch', { module: imports[0]?.module, name: imports[0]?.name, kind: imports[0]?.kind }, { module: 'wk_host', name: 'host_fetch', kind: 'function' });
  for (const e of ['memory', 'wk_abi_version', 'wk_inbuf', 'wk_inbuf_cap', 'wk_outbuf', 'wk_outbuf_cap', 'wk_repo_info', 'wk_fetch_raw']) {
    check('wasm.exports.' + e, exportsList.includes(e));
  }
  check('wasm.size<64KiB', bytes.length < 65536, bytes.length);
  eq('manifest.id', manifest.id, 'github_info');
  eq('manifest.abi', manifest.abi, 'wk-host/0');
  eq('manifest.phase', manifest.phase, 1);
  eq('manifest.domains', manifest.capabilities['http.fetch'].domains, ['api.github.com']);
  eq('manifest.methods', manifest.capabilities['http.fetch'].methods, ['GET', 'HEAD']);
  eq('manifest.vault.keys', manifest.capabilities.vault.keys, ['gh_token']);
  check('manifest.max_memory_mb<=4', manifest.wasm.max_memory_mb <= 4);
  eq('sha256.pin.matches', sha256, manifest.wasm.sha256);
  eq('verifyManifest.ok', verifyManifest(manifest, bytes).sha256, sha256);

  // =====================================================================================
  // 1. happy path: allowed domain + vault injection (secret never in guest memory)
  // =====================================================================================
  const host = await startHost();
  eq('host.meta.id', host.meta.id, 'github_info');
  eq('host.meta.sha256', host.meta.sha256, sha256);
  check('host.meta.memory<=4MiB', host.meta.memoryBytes > 0 && host.meta.memoryBytes <= 4 * 1024 * 1024, host.meta.memoryBytes);

  const r = await host.repoInfo('acme', 'widgets');
  check('repo.happy.rc>=0', r.rc >= 0, r.rc);
  eq('repo.happy.json.full_name', r.json?.full_name, 'acme/widgets');
  eq('repo.happy.json.stargazers_count', r.json?.stargazers_count, 1234);
  eq('repo.happy.json.default_branch', r.json?.default_branch, 'main');
  check('repo.happy.topLevelOnly', r.json?.full_name !== 'NOT_TOP_LEVEL' && r.json?.stargazers_count !== 999999 && r.json?.default_branch !== 'nope');

  const srvLast = serverLog.at(-1);
  eq('repo.happy.server.method', srvLast.method, 'GET');
  eq('repo.happy.server.path', srvLast.path, '/repos/acme/widgets');
  check('repo.happy.server.sawInjectedBearer', srvLast.authorization === 'Bearer ' + SECRET);
  eq('repo.happy.fetchCalls==1', fetchCalls.length, 1);
  eq('repo.happy.fetchUrl', fetchCalls[0].url, 'https://api.github.com/repos/acme/widgets');

  const mem1 = await host.dumpGuestMemory();
  check('guest.memory.nonEmpty', mem1.length > 0, mem1.length);
  eq('guest.memory.secretBytes==0', countOccurrences(mem1, Buffer.from(SECRET)), 0);
  eq('guest.memory.bearerBytes==0', countOccurrences(mem1, Buffer.from('Bearer ')), 0);
  check('guest.out.noSecret', typeof r.out === 'string' && !r.out.includes(SECRET) && !r.out.includes('Bearer'));

  const e1 = host.auditEntries;
  eq('audit.happy.lineCount', e1.length, 2);
  eq('audit.happy.vaultLine', e1.some((e) => e.cap === 'vault' && e.op === 'inject' && e.target === 'gh_token' && e.decision === 'allow' && e.status === null && e.bytes === 0), true);
  eq('audit.happy.fetchLine', e1.some((e) => e.cap === 'http.fetch' && e.op === 'fetch' && e.domain === 'api.github.com' && e.status === 200 && e.decision === 'allow' && e.bytes === Buffer.byteLength(repoBody)), true);
  eq('audit.shapeOk', auditShapeOk(e1), true);
  check('audit.noSecret', !host.auditJsonl.includes(SECRET));
  check('audit.noBearer', !host.auditJsonl.includes('Bearer'));
  check('audit.noResponseBody', !host.auditJsonl.includes(BODY_MARKER));
  check('audit.moduleSha', e1.every((e) => e.module === 'github_info' && e.sha256 === sha256));

  // one worker at a time in this sandbox: close before opening the next host
  await closeHost(host);

  // audit file: append-only JSONL, monotonic seq, continues across host restarts
  tmpDir = mkdtempSync(path.join(os.tmpdir(), 'wk-host-net-'));
  const auditPath = path.join(tmpDir, 'audit.jsonl');
  const hostFile1 = await startHost({ auditFile: auditPath });
  await hostFile1.repoInfo('acme', 'widgets');
  await hostFile1.repoInfo('acme', 'widgets');
  await closeHost(hostFile1);
  const fileText1 = readFileSync(auditPath, 'utf8');
  const fileLines1 = fileText1.trim().split('\n').map((l) => JSON.parse(l));
  eq('auditFile.linesAfter2Calls', fileLines1.length, 4);
  eq('auditFile.seq1to4', fileLines1.map((e) => e.seq), [1, 2, 3, 4]);
  check('auditFile.noSecret', !fileText1.includes(SECRET));
  check('auditFile.noBody', !fileText1.includes(BODY_MARKER));
  const hostFile2 = await startHost({ auditFile: auditPath });
  await hostFile2.repoInfo('acme', 'widgets');
  await closeHost(hostFile2);
  const fileLines2 = readFileSync(auditPath, 'utf8').trim().split('\n').map((l) => JSON.parse(l));
  eq('auditFile.appendOnly.seq1to6', fileLines2.map((e) => e.seq), [1, 2, 3, 4, 5, 6]);
  check('auditFile.appendOnly.keepsFirstLines', fileLines2[0].seq === 1 && fileLines2[3].cap === 'http.fetch');

  // =====================================================================================
  // 2. default DENY — manifest (id, sha256) + http.fetch domain allowlist required
  // =====================================================================================
  const expectStartRefusal = async (name, m, b, code) => {
    const h = new CapabilityHost({ manifest: m, wasmBytes: b, secrets: { gh_token: SECRET }, fetchImpl: mockFetch });
    let err = null;
    try { await h.start(); } catch (e) { err = e; }
    check(`deny.${name}.thrown`, err instanceof HostError, err?.code ?? null);
    eq(`deny.${name}.code`, err?.code, code);
    const ae = h.auditEntries;
    eq(`deny.${name}.auditLine`, ae.length === 1 && ae[0].cap === 'manifest' && ae[0].op === 'load' && ae[0].decision === 'deny' && ae[0].err === code, true);
    check(`deny.${name}.noSecretInAudit`, !h.auditJsonl.includes(SECRET));
    if (h.meta) await closeHost(h);
  };

  const tampered = Uint8Array.from(bytes);
  tampered[tampered.length - 1] ^= 0x01;
  await expectStartRefusal('shaMismatch', manifest, tampered, 'wasm_sha256_mismatch');

  const noId = clone(manifest); delete noId.id;
  await expectStartRefusal('noId', noId, bytes, 'manifest_id_missing');

  const noPin = clone(manifest); delete noPin.wasm.sha256;
  await expectStartRefusal('noShaPin', noPin, bytes, 'wasm_sha256_missing');

  const badAbi = clone(manifest); badAbi.abi = 'wk-host/9';
  await expectStartRefusal('badAbi', badAbi, bytes, 'manifest_abi_unsupported');

  const noHttp = clone(manifest); delete noHttp.capabilities['http.fetch'];
  await expectStartRefusal('noHttpCap', noHttp, bytes, 'cap_http_not_in_manifest');

  const emptyDomains = clone(manifest); emptyDomains.capabilities['http.fetch'].domains = [];
  await expectStartRefusal('emptyDomains', emptyDomains, bytes, 'cap_http_not_in_manifest');

  const postDeclared = clone(manifest); postDeclared.capabilities['http.fetch'].methods = ['GET', 'POST'];
  await expectStartRefusal('writeMethodDeclared', postDeclared, bytes, 'manifest_method_not_readonly');

  // vault default DENY: key not declared / capability absent / secret not available
  const callsBeforeVault = fetchCalls.length;

  const noVaultKey = clone(manifest); noVaultKey.capabilities.vault = { keys: [] };
  const hostNoKey = await startHost({ manifest: noVaultKey });
  const rNoKey = await hostNoKey.repoInfo('acme', 'widgets');
  eq('vault.keyNotInManifest.rc', rNoKey.rc, ERR.ENOTINMANIFEST);
  eq('vault.keyNotInManifest.audit', hostNoKey.auditEntries.map((e) => [e.cap, e.decision, e.err]), [['vault', 'deny', 'vault_key_not_in_manifest'], ['http.fetch', 'deny', 'vault_key_not_in_manifest']]);
  await closeHost(hostNoKey);

  const noVaultCap = clone(manifest); delete noVaultCap.capabilities.vault;
  const hostNoVault = await startHost({ manifest: noVaultCap });
  const rNoVault = await hostNoVault.repoInfo('acme', 'widgets');
  eq('vault.notInManifest.rc', rNoVault.rc, ERR.ENOTINMANIFEST);
  eq('vault.notInManifest.auditErr', hostNoVault.auditEntries[0].err, 'vault_not_in_manifest');
  await closeHost(hostNoVault);

  const hostNoSecret = await startHost({ secrets: {} });
  const rNoSecret = await hostNoSecret.repoInfo('acme', 'widgets');
  eq('vault.secretUnavailable.rc', rNoSecret.rc, ERR.EPERM);
  eq('vault.secretUnavailable.auditErr', hostNoSecret.auditEntries[0].err, 'vault_secret_unavailable');
  await closeHost(hostNoSecret);

  eq('vault.denyPaths.noFetchCall', fetchCalls.length, callsBeforeVault);

  // =====================================================================================
  // 3. domain allowlist (guest-driven through wk_fetch_raw -> host_fetch)
  // =====================================================================================
  eq('domainAllowed.exact', domainAllowed('api.github.com', ['api.github.com']), true);
  eq('domainAllowed.other', domainAllowed('evil.example', ['api.github.com']), false);
  eq('domainAllowed.wildcardOneLabel', domainAllowed('a.example.com', ['*.example.com']), true);
  eq('domainAllowed.wildcardTwoLabels', domainAllowed('a.b.example.com', ['*.example.com']), false);
  eq('domainAllowed.wildcardBare', domainAllowed('example.com', ['*.example.com']), false);
  eq('validateUrl.ipv4', validateUrl('https://127.0.0.1/x').err, 'ip_denied');
  eq('validateUrl.ipv6', validateUrl('https://[::1]/x').err, 'ip_denied');

  const polHost = await startHost();
  const denyCases = [
    ['domain.evil', { method: 'GET', url: 'https://evil.example/repos/acme/widgets' }, ERR.EPERM, 'http_domain_denied', 'evil.example'],
    ['domain.suffixTrick', { method: 'GET', url: 'https://api.github.com.evil.example/x' }, ERR.EPERM, 'http_domain_denied', 'api.github.com.evil.example'],
    ['domain.prefixTrick', { method: 'GET', url: 'https://evilapi.github.com/x' }, ERR.EPERM, 'http_domain_denied', 'evilapi.github.com'],
    ['domain.subdomain', { method: 'GET', url: 'https://x.api.github.com/x' }, ERR.EPERM, 'http_domain_denied', 'x.api.github.com'],
    ['domain.trailingDot', { method: 'GET', url: 'https://api.github.com./x' }, ERR.EPERM, 'http_domain_denied', 'api.github.com.'],
    ['url.schemeHttp', { method: 'GET', url: 'http://api.github.com/repos/acme/widgets' }, ERR.EPERM, 'http_scheme_denied', 'api.github.com'],
    ['url.schemeFtp', { method: 'GET', url: 'ftp://api.github.com/x' }, ERR.EPERM, 'http_scheme_denied', 'api.github.com'],
    ['url.credentials', { method: 'GET', url: credUrl('user:pass', 'api.github.com', '/repos/acme/widgets') }, ERR.EPERM, 'http_credentials_denied', 'api.github.com'],
    ['url.usernameOnly', { method: 'GET', url: credUrl('user', 'api.github.com', '/x') }, ERR.EPERM, 'http_credentials_denied', 'api.github.com'],
    ['url.port8443', { method: 'GET', url: 'https://api.github.com:8443/x' }, ERR.EPERM, 'http_port_denied', 'api.github.com'],
    ['url.port80', { method: 'GET', url: 'https://api.github.com:80/x' }, ERR.EPERM, 'http_port_denied', 'api.github.com'],
    ['url.ipv4', { method: 'GET', url: 'https://127.0.0.1/x' }, ERR.EPERM, 'http_ip_denied', '127.0.0.1'],
    ['url.ipv6', { method: 'GET', url: 'https://[::1]/x' }, ERR.EPERM, 'http_ip_denied', '[::1]'],
    ['url.invalid', { method: 'GET', url: 'not a url' }, ERR.EPERM, 'http_url_invalid', null],
    ['url.empty', { method: 'GET', url: '' }, ERR.EPERM, 'http_url_invalid', null],
    ['url.nonString', { method: 'GET', url: 123 }, ERR.EPERM, 'http_url_invalid', null],
  ];
  for (const [name, req, code, errCode, domain] of denyCases) {
    const before = fetchCalls.length;
    const rr = await polHost.fetchRaw(req);
    eq(name + '.rc', rr.rc, code);
    const last = polHost.auditEntries.at(-1);
    eq(name + '.auditDecision', [last.cap, last.op, last.decision, last.err], ['http.fetch', 'fetch', 'deny', errCode]);
    eq(name + '.auditDomain', last.domain, domain);
    eq(name + '.noFetchAttempt', fetchCalls.length, before);
  }

  // case-insensitive allowed host + main thread not blocked by the blocking guest
  let ticked = false;
  const timer = setTimeout(() => { ticked = true; }, 20);
  const rSlow = await polHost.fetchRaw({ method: 'GET', url: 'https://API.GITHUB.COM/slow' });
  clearTimeout(timer);
  eq('domain.caseInsensitive.slow.rc', rSlow.rc, 8 + Buffer.byteLength(smallBody));
  eq('domain.caseInsensitive.slow.status', rSlow.status, 200);
  check('mainThread.notBlockedDuringFetch', ticked === true);

  // wildcard manifest (one extra label only)
  await closeHost(polHost);
  const wildManifest = clone(manifest);
  wildManifest.capabilities['http.fetch'].domains = ['*.example.com'];
  const wildHost = await startHost({ manifest: wildManifest });
  const rW1 = await wildHost.fetchRaw({ method: 'GET', url: 'https://a.example.com/x' });
  eq('wildcard.oneLabel.allow', [rW1.rc, rW1.status], [8 + Buffer.byteLength(smallBody), 200]);
  const rW2 = await wildHost.fetchRaw({ method: 'GET', url: 'https://a.b.example.com/x' });
  eq('wildcard.twoLabels.deny', rW2.rc, ERR.EPERM);
  eq('wildcard.twoLabels.err', wildHost.auditEntries.at(-1).err, 'http_domain_denied');
  const rW3 = await wildHost.fetchRaw({ method: 'GET', url: 'https://example.com/x' });
  eq('wildcard.bareDeny', rW3.rc, ERR.EPERM);
  await closeHost(wildHost);

  // =====================================================================================
  // 4. methods: GET/HEAD only, no body, no guest headers
  // =====================================================================================
  const methodHost = await startHost();
  const beforeMethod = fetchCalls.length;
  for (const m of ['POST', 'DELETE', 'PUT', 'PATCH']) {
    const rr = await methodHost.fetchRaw({ method: m, url: 'https://api.github.com/repos/acme/widgets' });
    eq('method.' + m + '.rc', rr.rc, ERR.EPERM);
    eq('method.' + m + '.auditErr', methodHost.auditEntries.at(-1).err, 'http_method_denied');
  }
  eq('method.denyPaths.noFetchAttempt', fetchCalls.length, beforeMethod);

  const rBody = await methodHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/repos/acme/widgets', body: 'x=1' });
  eq('method.bodyOnGet.rc', rBody.rc, ERR.EPERM);
  eq('method.bodyOnGet.auditErr', methodHost.auditEntries.at(-1).err, 'http_body_denied');

  const rHdr = await methodHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/repos/acme/widgets', headers: { 'X-Evil': '1' } });
  eq('method.unknownField.rc', rHdr.rc, ERR.EINVAL);
  eq('method.unknownField.auditErr', methodHost.auditEntries.at(-1).err, 'request_field_unknown');

  const rBadJson = await methodHost.fetchRaw('{not json');
  eq('method.badJson.rc', rBadJson.rc, ERR.EINVAL);
  eq('method.badJson.auditErr', methodHost.auditEntries.at(-1).err, 'request_invalid');

  const rLower = await methodHost.fetchRaw({ method: 'get', url: 'https://api.github.com/x' });
  eq('method.lowercaseGet.allow', [rLower.rc, rLower.status], [8 + Buffer.byteLength(smallBody), 200]);

  const rHead = await methodHost.fetchRaw({ method: 'HEAD', url: 'https://api.github.com/repos/acme/headonly' });
  eq('method.head.allow', [rHead.rc, rHead.status, rHead.body], [8, 200, '']);
  eq('method.head.serverSawHEAD', serverLog.at(-1).method, 'HEAD');

  const r404 = await methodHost.repoInfo('acme', 'missing');
  eq('repo.404.guestRc', r404.rc, ERR.EBADRESP);
  const a404 = methodHost.auditEntries.at(-1);
  eq('repo.404.auditAllowWithStatus', [a404.cap, a404.decision, a404.status, a404.bytes], ['http.fetch', 'allow', 404, Buffer.byteLength(notFoundBody)]);
  await closeHost(methodHost);

  // =====================================================================================
  // 5. redirects: re-validated hop by hop, capped, vault header re-applied on allowed hops
  // =====================================================================================
  const redirHost = await startHost();
  const rOk = await redirHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/redirect-ok' });
  eq('redirect.ok.rc', rOk.rc, 8 + Buffer.byteLength(repoBody));
  eq('redirect.ok.status', rOk.status, 200);
  const redirLast2 = serverLog.slice(-2).map((x) => x.path);
  eq('redirect.ok.serverHops', redirLast2, ['/redirect-ok', '/repos/acme/widgets']);
  const aRedirOk = redirHost.auditEntries.at(-1);
  eq('redirect.ok.audit', [aRedirOk.decision, aRedirOk.domain, aRedirOk.status, aRedirOk.bytes], ['allow', 'api.github.com', 200, Buffer.byteLength(repoBody)]);

  const rOkVault = await redirHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/redirect-ok', vault: [{ handle: 'gh_token', header: 'Authorization' }] });
  check('redirect.vaultInjectedFinalHop', rOkVault.rc >= 0 && serverLog.at(-1).authorization === 'Bearer ' + SECRET);

  const evilBefore = fetchCalls.length;
  const rEvil = await redirHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/redirect-evil' });
  eq('redirect.evil.rc', rEvil.rc, ERR.EPERM);
  const aEvil = redirHost.auditEntries.at(-1);
  eq('redirect.evil.audit', [aEvil.decision, aEvil.domain, aEvil.err], ['deny', 'evil.example', 'redirect_domain_denied']);
  eq('redirect.evil.onlyInitialHopFetched', fetchCalls.length, evilBefore + 1);
  eq('redirect.evil.neverFetched', fetchCalls.slice(evilBefore).some((c) => c.url.includes('evil.example')), false);

  const rCreds = await redirHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/redirect-creds' });
  eq('redirect.creds', [rCreds.rc, redirHost.auditEntries.at(-1).err], [ERR.EPERM, 'redirect_credentials_denied']);

  const rHttp = await redirHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/redirect-http' });
  eq('redirect.http', [rHttp.rc, redirHost.auditEntries.at(-1).err], [ERR.EPERM, 'redirect_scheme_denied']);

  const rIp = await redirHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/redirect-ip' });
  eq('redirect.ip', [rIp.rc, redirHost.auditEntries.at(-1).err], [ERR.EPERM, 'redirect_ip_denied']);

  const loopBefore = fetchCalls.length;
  const rLoop = await redirHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/redirect-loop' });
  eq('redirect.loop.rc', rLoop.rc, ERR.EPERM);
  eq('redirect.loop.err', redirHost.auditEntries.at(-1).err, 'redirect_limit');
  eq('redirect.loop.hopsFetched', fetchCalls.length - loopBefore, 4); // maxRedirects 3 => initial + 3

  const rNoLoc = await redirHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/redirect-noloc' });
  eq('redirect.noLocation', [rNoLoc.rc, redirHost.auditEntries.at(-1).err], [ERR.EBADRESP, 'redirect_missing_location']);

  const r303 = await redirHost.fetchRaw({ method: 'HEAD', url: 'https://api.github.com/redirect-303' });
  eq('redirect.303.allow', r303.rc, 8 + Buffer.byteLength(smallBody));
  eq('redirect.303.methodBecomesGet', serverLog.at(-1).method, 'GET');
  await closeHost(redirHost);

  // =====================================================================================
  // 6. deadline, response size cap, memory boundary, guest-side argument validation
  // =====================================================================================
  const slowHost = await startHost({ timeoutMs: 150 });
  const t0 = Date.now();
  const rHang = await slowHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/hang' });
  const hangMs = Date.now() - t0;
  eq('timeout.rc', rHang.rc, ERR.EDEADLINE);
  eq('timeout.auditErr', [slowHost.auditEntries.at(-1).decision, slowHost.auditEntries.at(-1).err], ['deny', 'timeout']);
  check('timeout.bounded', hangMs < 1500, hangMs);
  await closeHost(slowHost);

  // a network failure is its own code, not "not permitted"
  const downHost = await startHost({ fetchImpl: async () => { throw new TypeError('fetch failed'); } });
  const rDown = await downHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/repos/acme/widgets' });
  eq('ERR.EAGAIN', ERR.EAGAIN, -7);
  eq('network.rc', rDown.rc, -7);
  eq('network.auditErr', [downHost.auditEntries.at(-1).decision, downHost.auditEntries.at(-1).err], ['deny', 'network_error']);
  await closeHost(downHost);

  const smallHost = await startHost({ maxResponseBytes: 512 });
  const rBig = await smallHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/big' });
  eq('sizeCap.rc', rBig.rc, ERR.ENOSPC);
  eq('sizeCap.auditErr', [smallHost.auditEntries.at(-1).decision, smallHost.auditEntries.at(-1).err], ['deny', 'response_too_large']);
  await closeHost(smallHost);

  const exactHost = await startHost({ maxResponseBytes: 4096 });
  const rExact = await exactHost.fetchRaw({ method: 'GET', url: 'https://api.github.com/big' });
  eq('sizeCap.exactFits.allow', [rExact.rc, rExact.status], [8 + 4096, 200]);
  eq('sizeCap.exactFits.auditBytes', exactHost.auditEntries.at(-1).bytes, 4096);
  await closeHost(exactHost);

  // fresh host for the boundary probe, vault invariants and audit hygiene
  const host2 = await startHost();

  const bounds = await host2.probeBounds();
  eq('bounds.oobRequestPtr', bounds[0], ERR.EINVAL);
  eq('bounds.oobOutPtr', bounds[1], ERR.EINVAL);
  eq('bounds.negativePtr', bounds[2], ERR.EINVAL);

  const auditCountBeforeGuestBad = host2.auditEntries.length;
  const badArgs = [
    ['slashInOwner', ['acme/widgets', 'x']],
    ['dotdotRepo', ['acme', '../..']],
    ['emptyOwner', ['', 'x']],
    ['tooLongOwner', ['a'.repeat(65), 'x']],
    ['leadingHyphen', ['-bad', 'x']],
    ['tooLongRepo', ['acme', 'x'.repeat(101)]],
    ['spaceInRepo', ['acme', 'a b']],
  ];
  for (const [name, [ow, rp]] of badArgs) {
    const rr = await host2.repoInfo(ow, rp);
    eq('guestArg.' + name + '.rc', rr.rc, ERR.EINVAL);
  }
  eq('guestArg.noHostCalls', host2.auditEntries.length, auditCountBeforeGuestBad);

  // =====================================================================================
  // 7. vault invariants: non-enumerable handle, header allowlist, no secret anywhere
  // =====================================================================================
  const inj = await host2.vaultInject('gh_token', 'Authorization');
  eq('vaultInject.ok', [inj.ok, inj.header], [true, 'Authorization']);
  check('vaultInject.jsonHasNoSecret', !JSON.stringify(inj).includes(SECRET) && !JSON.stringify(inj).includes('Bearer'));
  check('vaultInject.spreadHasNoSecret', !Object.values({ ...inj }).some((v) => typeof v === 'string' && v.includes(SECRET)));
  eq('vaultInject.oneHiddenSymbol', Object.getOwnPropertySymbols(inj).length, 1);
  eq('vaultInject.auditLine', [host2.auditEntries.at(-1).cap, host2.auditEntries.at(-1).op, host2.auditEntries.at(-1).target, host2.auditEntries.at(-1).decision], ['vault', 'inject', 'gh_token', 'allow']);
  const badHandleRes = await host2.vaultInject('other', 'Authorization');
  eq('vaultInject.badHandle', [badHandleRes.ok, host2.auditEntries.at(-1).err], [false, 'vault_key_not_in_manifest']);
  const badHeaderRes = await host2.vaultInject('gh_token', 'X-Api-Key');
  eq('vaultInject.badHeader', [badHeaderRes.ok, host2.auditEntries.at(-1).err], [false, 'vault_header_denied']);

  const vaultLinesBefore = host2.auditEntries.filter((e) => e.cap === 'vault').length;
  const callsBeforeV2 = fetchCalls.length;
  const rBadHdr = await host2.fetchRaw({ method: 'GET', url: 'https://api.github.com/x', vault: [{ handle: 'gh_token', header: 'X-Api-Key' }] });
  eq('vault.guestBadHeader', [rBadHdr.rc, host2.auditEntries.at(-1).err], [ERR.EPERM, 'vault_header_denied']);
  const rBadHandle = await host2.fetchRaw({ method: 'GET', url: 'https://api.github.com/x', vault: [{ handle: 'other', header: 'Authorization' }] });
  eq('vault.guestBadHandle', [rBadHandle.rc, host2.auditEntries.at(-1).err], [ERR.ENOTINMANIFEST, 'vault_key_not_in_manifest']);
  const rTwo = await host2.fetchRaw({ method: 'GET', url: 'https://api.github.com/x', vault: [{ handle: 'gh_token', header: 'Authorization' }, { handle: 'gh_token', header: 'Authorization' }] });
  eq('vault.guestTwoEntries', [rTwo.rc, host2.auditEntries.at(-1).err], [ERR.EPERM, 'vault_invalid']);
  const rVaultEvil = await host2.fetchRaw({ method: 'GET', url: 'https://evil.example/x', vault: [{ handle: 'gh_token', header: 'Authorization' }] });
  eq('vault.evilDomainRefusedFirst', [rVaultEvil.rc, host2.auditEntries.at(-1).err], [ERR.EPERM, 'http_domain_denied']);
  eq('vault.evilDomain.noVaultTouched', host2.auditEntries.filter((e) => e.cap === 'vault').length, vaultLinesBefore + 2); // badHdr + badHandle reached vault; twoEntries (vault_invalid) and evil domain (domain check first) never did
  eq('vault.guestDenyPaths.noFetchAttempt', fetchCalls.length, callsBeforeV2);

  // JS-level http.fetch capability entry shares the same dispatch/audit pipeline
  const capOk = await host2.fetchCapability({ method: 'GET', url: 'https://api.github.com/repos/acme/widgets' });
  eq('fetchCapability.ok', [capOk.decision, capOk.status, typeof capOk.body === 'string' && capOk.body.includes('"full_name":"acme/widgets"')], ['allow', 200, true]);
  const capPost = await host2.fetchCapability({ method: 'POST', url: 'https://api.github.com/repos/acme/widgets' });
  eq('fetchCapability.postDenied', [capPost.decision, capPost.err], ['deny', 'http_method_denied']);

  const mem2 = await host2.dumpGuestMemory();
  eq('guest.memory.secretBytes==0.afterAll', countOccurrences(mem2, Buffer.from(SECRET)), 0);
  eq('guest.memory.bearerBytes==0.afterAll', countOccurrences(mem2, Buffer.from('Bearer ')), 0);

  // =====================================================================================
  // 8. audit hygiene + single dispatch audit point (static)
  // =====================================================================================
  const allEntries = host2.auditEntries;
  eq('audit.all.shapeOk', auditShapeOk(allEntries), true);
  check('audit.all.noSecret', !host2.auditJsonl.includes(SECRET));
  check('audit.all.noBearer', !host2.auditJsonl.includes('Bearer'));
  check('audit.all.noResponseBody', !host2.auditJsonl.includes(BODY_MARKER));
  check('audit.all.hasBothCaps', allEntries.some((e) => e.cap === 'vault') && allEntries.some((e) => e.cap === 'http.fetch'));
  check('audit.all.jsonlLinesParse', host2.auditJsonl.split('\n').every((l) => { try { JSON.parse(l); return true; } catch { return false; } }));
  eq('audit.all.moduleSha', allEntries.every((e) => e.module === 'github_info' && e.sha256 === sha256), true);

  const hostSrc = readFileSync(path.join(here, 'wk_host_net.mjs'), 'utf8');
  eq('singleAudit.recordCallsiteCount', (hostSrc.match(/this\.#record\(/g) || []).length, 1);
  eq('singleAudit.appendCallsiteCount', (hostSrc.match(/appendFileSync\(/g) || []).length, 1);
  const dispatchAt = hostSrc.indexOf('async dispatch(');
  const recordDefAt = hostSrc.indexOf('\n  #record(');
  check('singleAudit.dispatchExists', dispatchAt >= 0 && recordDefAt > dispatchAt);
  eq('singleAudit.recordOnlyInsideDispatch', (hostSrc.slice(dispatchAt, recordDefAt).match(/this\.#record\(/g) || []).length, 1);
  eq('singleAudit.recordNeverBeforeDispatch', (hostSrc.slice(0, dispatchAt).match(/this\.#record\(/g) || []).length, 0);

  await closeHost(host2);

  // =====================================================================================
  // 9. optional live run against the real GitHub API (--real owner/repo)
  // =====================================================================================
  const real = { requested: realArg !== null, ran: false };
  if (realArg !== null) {
    const spec = realArg || process.env.WK_REAL_REPO || '';
    const [owner, repo] = spec.split('/');
    if (owner && repo) {
      const token = process.env.WKHOST_REAL_TOKEN || '';
      const realHost = new CapabilityHost({
        manifest, wasmBytes: bytes,
        secrets: token ? { gh_token: token } : {},
        fetchImpl: globalThis.fetch,
        timeoutMs: 10000,
      });
      await realHost.start();
      openHosts.push(realHost);
      const rr = await realHost.repoInfo(owner, repo, { vault: !!token });
      check('real.rc>=0', rr.rc >= 0, rr.rc);
      eq('real.full_name', String(rr.json?.full_name || '').toLowerCase(), `${owner}/${repo}`.toLowerCase());
      check('real.stargazers_count', Number.isInteger(rr.json?.stargazers_count) && rr.json.stargazers_count >= 0, rr.json?.stargazers_count);
      check('real.default_branch', typeof rr.json?.default_branch === 'string' && rr.json.default_branch.length > 0, rr.json?.default_branch);
      if (token) {
        const memReal = await realHost.dumpGuestMemory();
        eq('real.guestMemory.secretBytes==0', countOccurrences(memReal, Buffer.from(token)), 0);
        check('real.audit.noSecret', !realHost.auditJsonl.includes(token));
      }
      Object.assign(real, { ran: true, repo: `${owner}/${repo}`, vault: !!token, rc: rr.rc, json: rr.json });
      await closeHost(realHost);
    }
  }
  globalThis.__real = real;

  const report = {
    wasm: path.basename(wasmPath), bytes: bytes.length, sha256,
    node: process.version, v8: process.versions.v8,
    pass, fail, failures, real: globalThis.__real,
    ranAt: new Date().toISOString(),
  };
  writeFileSync(path.join(here, 'test_report.json'), JSON.stringify(report, null, 2));
  console.log(JSON.stringify(report));
  process.exitCode = fail === 0 ? 0 : 1;
} finally {
  for (const h of openHosts.slice()) { try { await h.close(); } catch { /* ignore */ } }
  for (const s of sockets) s.destroy();
  await new Promise((resolve) => server.close(resolve));
  if (tmpDir) { try { rmSync(tmpDir, { recursive: true, force: true }); } catch { /* ignore */ } }
}
