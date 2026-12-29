// test_wkweb.mjs — wkweb contract tests (Node 24, zero external deps).
// Run: node experiments/wkweb/test_wkweb.mjs
//
// Proves the a11y-first contract:
//   - CDP Accessibility.getFullAXTree and Android AccessibilityNodeInfo project to the SAME
//     canonical a11y node (node-level and whole-tree, including refs).
//   - The 5 verbs (open/find/click/fill/state) work over the wk_host/1 JSONL envelope.
//   - The harness gate is consulted before any adapter call; a deny leaves adapter calls at 0.
//   - Stale refs, non-clickable/non-fillable targets, dangerous URL schemes and plaintext
//     secrets on sensitive fields are all refused before an adapter call.
//   - Secrets never appear in a response, an error, or the audit log (0 bytes).

import { randomBytes } from 'node:crypto';
import {
  PROTOCOL, VERBS, REQUEST_FIELDS, RESPONSE_FIELDS, AUDIT_FIELDS, STATE_FIELDS,
  CANONICAL_ROLES, ACTION_VOCAB, ERR_CODES, REDACTED,
  normalizeA11yNode, projectCdpAxNode, projectAndroidNode,
  projectCdpAxTree, projectAndroidTree, projectCanonicalTree,
  validateAdapterContract, createWkwebHost,
} from './wkweb.mjs';

// Runtime-generated secret: never a literal in this file.
const SECRET = `wkweb-pw-${randomBytes(12).toString('hex')}`;
const TOKEN = `wkweb-tok-${randomBytes(12).toString('hex')}`;
const INPUT_VALUE = 'sample-input-value';
const INPUT_VALUE_UPPER = 'SAMPLE-INPUT-VALUE';
const NEW_VALUE = 'new-input-value';
const FILL_VALUE = 'fill-input-value';

let passed = 0;
let failed = 0;
let checks = 0;
const failures = [];

function assert(cond, msg) {
  checks += 1;
  if (!cond) throw new Error(msg);
}
function eq(actual, expected, msg) {
  checks += 1;
  const a = JSON.stringify(actual);
  const b = JSON.stringify(expected);
  if (a !== b) throw new Error(`${msg}: expected ${b} got ${a}`);
}
function includes(haystack, needle, msg) {
  checks += 1;
  if (!String(haystack).includes(needle)) throw new Error(`${msg}: missing ${needle}`);
}
function excludes(haystack, needle, msg) {
  checks += 1;
  if (String(haystack).includes(needle)) throw new Error(`${msg}: leaked secret material`);
}
async function throwsCode(fn, code, msg) {
  checks += 1;
  let caught = null;
  try { await fn(); } catch (e) { caught = e; }
  if (!caught) throw new Error(`${msg}: expected throw ${code}`);
  if (caught.code !== code) throw new Error(`${msg}: expected code ${code} got ${caught.code} (${caught.message})`);
  return caught;
}

async function test(name, fn) {
  try {
    await fn();
    passed += 1;
    console.log(`PASS ${name}`);
  } catch (e) {
    failed += 1;
    failures.push({ name, error: e.message });
    console.log(`FAIL ${name}: ${e.message}`);
  }
}

// ---------------------------------------------------------------------------------------------
// Fixtures: one login page expressed twice, raw CDP AX tree and raw Android node tree.
// ---------------------------------------------------------------------------------------------

function cdpLoginNodes(secret) {
  return [
    { nodeId: '1', role: { value: 'RootWebArea' }, name: { value: '로그인' }, childIds: ['2', '3', '4', '5', '6', '7', '8'] },
    { nodeId: '2', parentId: '1', role: { value: 'StaticText' }, name: { value: '환영합니다' } },
    { nodeId: '3', parentId: '1', role: { value: 'textbox' }, name: { value: '이메일' }, value: { value: INPUT_VALUE }, properties: [{ name: 'editable', value: { value: true } }] },
    { nodeId: '4', parentId: '1', role: { value: 'textbox' }, name: { value: '비밀번호' }, value: { value: secret }, inputType: 'password', properties: [{ name: 'editable', value: { value: true } }] },
    { nodeId: '5', parentId: '1', role: { value: 'checkbox' }, name: { value: '기억하기' }, properties: [{ name: 'checked', value: { type: 'tristate', value: 'false' } }] },
    { nodeId: '6', parentId: '1', role: { value: 'button' }, name: { value: '로그인' } },
    { nodeId: '7', parentId: '1', role: { value: 'link' }, name: { value: '비밀번호 찾기' } },
    { nodeId: '8', parentId: '1', role: { value: 'button' }, name: { value: '비활성 버튼' }, properties: [{ name: 'disabled', value: { value: true } }] },
  ];
}

function androidLoginNodes(secret) {
  return [{
    className: 'android.webkit.WebView',
    contentDescription: '로그인',
    isVisibleToUser: true,
    children: [
      { className: 'android.widget.TextView', text: '환영합니다', isVisibleToUser: true },
      { className: 'android.widget.EditText', hintText: '이메일', text: INPUT_VALUE, isEditable: true, isVisibleToUser: true, isEnabled: true },
      { className: 'android.widget.EditText', hintText: '비밀번호', text: secret, isPassword: true, isEditable: true, isVisibleToUser: true, isEnabled: true },
      { className: 'android.widget.CheckBox', text: '기억하기', isCheckable: true, isChecked: false, isVisibleToUser: true, isEnabled: true },
      { className: 'android.widget.Button', text: '로그인', isVisibleToUser: true, isEnabled: true },
      { className: 'android.widget.TextView', text: '비밀번호 찾기', isClickable: true, isVisibleToUser: true, isEnabled: true },
      { className: 'android.widget.Button', text: '비활성 버튼', isVisibleToUser: true, isEnabled: false },
    ],
  }];
}

function makeAdapter(kind, page) {
  const calls = { open: [], snapshot: 0, click: [], fill: [], total: 0 };
  const state = {
    url: page.url,
    title: page.title,
    nodes: page.nodes,
    titles: page.titles ?? {},
  };
  const adapter = {
    kind,
    tabIsolation: 'dedicated',
    calls,
    async open(url) {
      calls.open.push(url);
      calls.total += 1;
      state.url = url;
      if (state.titles[url]) state.title = state.titles[url];
      if (adapter._throwOpen) throw adapter._throwOpen;
    },
    async snapshot() {
      calls.snapshot += 1;
      calls.total += 1;
      return { url: state.url, title: state.title, nodes: state.nodes };
    },
    async click(node) {
      calls.click.push(node);
      calls.total += 1;
      if (adapter._throwClick) throw adapter._throwClick;
    },
    async fill(node, value) {
      calls.fill.push({ ref: node.ref, role: node.role, name: node.name, value });
      calls.total += 1;
      if (adapter._throwFill) throw adapter._throwFill;
    },
  };
  return adapter;
}

function allowGate() {
  const calls = [];
  const fn = async (payload) => { calls.push(payload); return { allow: true }; };
  fn.calls = calls;
  return fn;
}

function cdpPage(secret = SECRET) {
  return { url: 'https://example.com/login', title: '로그인', nodes: cdpLoginNodes(secret) };
}
function androidPage(secret = SECRET) {
  return { url: 'https://example.com/login', title: '로그인', nodes: androidLoginNodes(secret) };
}

async function setup(kind = 'cdp', opts = {}) {
  const page = kind === 'cdp' ? cdpPage(opts.secret ?? SECRET) : androidPage(opts.secret ?? SECRET);
  const adapter = opts.adapter ?? makeAdapter(kind, page);
  const gate = opts.gate ?? allowGate();
  const audit = [];
  const host = createWkwebHost({
    adapter,
    gate,
    audit: (entry) => audit.push(entry),
    vault: opts.vault,
    session: 'test-session',
    maxNodes: opts.maxNodes,
  });
  let res = null;
  if (opts.open !== false) {
    res = await host.dispatch({
      v: 1, id: 1, cap: 'wkweb', op: 'open', args: { url: page.url },
    });
  }
  return { page, adapter, gate, audit, host, res };
}

const flatOf = (result) => result.nodes.map((n) => ({ ...n }));
const findNode = (result, role, name) => result.nodes.find((n) => n.role === role && n.name === name);

// =============================================================================================
// A. Canonical a11y model + CDP / Android equivalence
// =============================================================================================

await test('A1 canonical node schema: fixed key order and state fields', async () => {
  const node = normalizeA11yNode({
    role: 'button', name: '저장',
    state: { disabled: false },
  });
  eq(Object.keys(node), ['ref', 'role', 'name', 'state', 'actions', 'children'], 'node keys');
  eq(Object.keys(node.state), STATE_FIELDS, 'state keys');
  eq(node.ref, null, 'unassigned ref');
  eq(node.role, 'button', 'role');
  eq(node.name, '저장', 'name');
  eq(node.actions, ['click'], 'derived actions');
  eq(node.children, [], 'children');
  eq(node.state.value, null, 'value default');
});

await test('A2 CDP button ≡ Android Button (identical canonical node)', async () => {
  const cdp = projectCdpAxNode({ nodeId: '1', role: { value: 'button' }, name: { value: '저장' }, properties: [{ name: 'focusable', value: { value: true } }] }, { ref: 'x1' });
  const android = projectAndroidNode({ className: 'android.widget.Button', text: '저장', isEnabled: true, isVisibleToUser: true }, { ref: 'x1' });
  eq(cdp, android, 'cdp/android button');
  eq(cdp.ref, 'x1', 'ref option');
  eq(cdp.actions, ['click'], 'button clickable');
  eq(android.role, 'button', 'android role');
});

await test('A3 CDP textbox ≡ Android EditText (name=hint, value=text, fill action)', async () => {
  const cdp = projectCdpAxNode({
    role: { value: 'textbox' }, name: { value: '이메일' }, value: { value: INPUT_VALUE },
    properties: [{ name: 'editable', value: { value: true } }],
  });
  const android = projectAndroidNode({
    className: 'android.widget.EditText', hintText: '이메일', text: INPUT_VALUE,
    isEditable: true, isEnabled: true, isVisibleToUser: true,
  });
  eq(cdp, android, 'cdp/android textbox');
  eq(cdp.state.editable, true, 'editable');
  eq(cdp.state.value, INPUT_VALUE, 'value');
  eq(cdp.actions, ['fill'], 'fill action');
  eq(android.name, '이메일', 'android name from hint');
});

await test('A4 password field ≡ Android isPassword (value REDACTED, sensitive flag)', async () => {
  const cdp = projectCdpAxNode({
    role: { value: 'textbox' }, name: { value: '비밀번호' }, value: { value: SECRET },
    inputType: 'password', properties: [{ name: 'editable', value: { value: true } }],
  });
  const android = projectAndroidNode({
    className: 'android.widget.EditText', hintText: '비밀번호', text: SECRET,
    isPassword: true, isEditable: true, isEnabled: true, isVisibleToUser: true,
  });
  eq(cdp, android, 'cdp/android password');
  eq(cdp.state.sensitive, true, 'sensitive');
  eq(cdp.state.value, REDACTED, 'masked value');
  excludes(JSON.stringify(cdp), SECRET, 'projected node');
  eq(cdp.actions, ['fill'], 'password still fillable via vault');
});

await test('A5 checkbox checked/unchecked ≡ Android CheckBox (tri-state parity)', async () => {
  const cdpChecked = projectCdpAxNode({ role: { value: 'checkbox' }, name: { value: '기억하기' }, properties: [{ name: 'checked', value: { value: 'true' } }] });
  const androidChecked = projectAndroidNode({ className: 'android.widget.CheckBox', text: '기억하기', isCheckable: true, isChecked: true, isVisibleToUser: true, isEnabled: true });
  eq(cdpChecked, androidChecked, 'checked checkbox');
  eq(cdpChecked.state.checked, true, 'checked true');
  eq(cdpChecked.actions, ['click'], 'checkbox clickable');

  const cdpUnchecked = projectCdpAxNode({ role: { value: 'checkbox' }, name: { value: '기억하기' }, properties: [{ name: 'checked', value: { value: 'false' } }] });
  const androidUnchecked = projectAndroidNode({ className: 'android.widget.CheckBox', text: '기억하기', isCheckable: true, isChecked: false, isVisibleToUser: true, isEnabled: true });
  eq(cdpUnchecked, androidUnchecked, 'unchecked checkbox');
  eq(cdpUnchecked.state.checked, false, 'checked false');
});

await test('A6 disabled button ≡ Android isEnabled=false (actions empty)', async () => {
  const cdp = projectCdpAxNode({ role: { value: 'button' }, name: { value: '제출' }, properties: [{ name: 'disabled', value: { value: true } }] });
  const android = projectAndroidNode({ className: 'android.widget.Button', text: '제출', isEnabled: false, isVisibleToUser: true });
  eq(cdp, android, 'disabled button');
  eq(cdp.state.disabled, true, 'disabled');
  eq(cdp.actions, [], 'no actions when disabled');
});

await test('A7 heading / link / img / statictext ≡ Android classes (and clickable TextView = link)', async () => {
  const headingCdp = projectCdpAxNode({ role: { value: 'heading' }, name: { value: '환영합니다' }, properties: [{ name: 'level', value: { value: 1 } }] });
  const headingAndroid = projectAndroidNode({ className: 'android.widget.TextView', text: '환영합니다', isHeading: true, isVisibleToUser: true });
  eq(headingCdp, headingAndroid, 'heading parity');
  eq(headingCdp.role, 'heading', 'heading role');

  const linkCdp = projectCdpAxNode({ role: { value: 'link' }, name: { value: '더 보기' } });
  const linkAndroid = projectAndroidNode({ className: 'android.widget.TextView', text: '더 보기', isClickable: true, isVisibleToUser: true });
  eq(linkCdp, linkAndroid, 'link parity');
  eq(linkCdp.actions, ['click'], 'link clickable');

  const imgCdp = projectCdpAxNode({ role: { value: 'image' }, name: { value: '로고' } });
  const imgAndroid = projectAndroidNode({ className: 'android.widget.ImageView', contentDescription: '로고', isVisibleToUser: true });
  eq(imgCdp, imgAndroid, 'img parity');
  eq(imgCdp.role, 'img', 'image role alias');

  const textCdp = projectCdpAxNode({ role: { value: 'StaticText' }, name: { value: '본문' } });
  const textAndroid = projectAndroidNode({ className: 'android.widget.TextView', text: '본문', isVisibleToUser: true });
  eq(textCdp, textAndroid, 'statictext parity');
  eq(textCdp.actions, [], 'statictext no actions');
});

await test('A8 normalizeA11yNode ignores unknown fields and maps unknown roles to generic', async () => {
  const node = normalizeA11yNode({
    role: 'space_widget_9000', name: '위젯', due_date: 'tomorrow',
    state: { disabled: false, future_flag: true, checked: 'mixed', expanded: 'true' },
    custom_payload: { nested: [1, 2, 3] },
    children: [{ role: 'button', name: '자식', unknown_child_field: 7 }],
  });
  eq(node.role, 'generic', 'unknown role -> generic');
  eq(node.state.checked, 'mixed', 'tri-state checked preserved');
  eq(node.state.expanded, true, 'expanded normalized');
  assert(!('future_flag' in node.state), 'unknown state field dropped');
  assert(!('custom_payload' in node), 'unknown node field dropped');
  assert(!('due_date' in node), 'unknown top field dropped');
  eq(node.children.length, 1, 'child kept');
  eq(node.children[0].name, '자식', 'child normalized');
});

await test('A9 normalizeA11yNode is idempotent; provided actions can only restrict', async () => {
  const raw = { role: 'button', name: '확인', state: { disabled: false } };
  const once = normalizeA11yNode(raw);
  const twice = normalizeA11yNode(once);
  eq(twice, once, 'idempotent');
  const restricted = normalizeA11yNode({ role: 'button', name: '확인', actions: ['click', 'invoke'] });
  eq(restricted.actions, ['click'], 'unknown action dropped');
  const forged = normalizeA11yNode({ role: 'statictext', name: '글', actions: ['click'] });
  eq(forged.actions, [], 'cannot forge an action that the role/state does not allow');
});

await test('A10 ignored CDP node → null; hidden Android node stays flagged, important=false → null', async () => {
  eq(projectCdpAxNode({ nodeId: '9', ignored: true, role: { value: 'generic' } }), null, 'ignored cdp');
  const hiddenAndroid = projectAndroidNode({ className: 'android.widget.Button', text: '숨김', isVisibleToUser: false, isEnabled: true });
  eq(hiddenAndroid.state.hidden, true, 'hidden flag');
  eq(hiddenAndroid.actions, [], 'hidden node has no actions');
  eq(projectAndroidNode({ className: 'android.widget.Button', isImportantForAccessibility: false }), null, 'not important');
});

await test('A11 whole-tree projection: CDP AX tree ≡ Android node tree (identical flat snapshot with refs)', async () => {
  const cdp = projectCdpAxTree(cdpLoginNodes(SECRET), { generation: 1 });
  const android = projectAndroidTree(androidLoginNodes(SECRET), { generation: 1 });
  eq(cdp.flat, android.flat, 'flat snapshots equal');
  eq(cdp.roots, android.roots, 'canonical trees equal');
  eq(cdp.flat.map((n) => n.ref), ['e1g1', 'e2g1', 'e3g1', 'e4g1', 'e5g1', 'e6g1', 'e7g1', 'e8g1'], 'dfs refs');
  eq(cdp.flat.map((n) => n.depth), [0, 1, 1, 1, 1, 1, 1, 1], 'depths');
  eq(cdp.flat[0].role, 'document', 'root role');
  eq(cdp.flat[1].role, 'statictext', 'first child role');
  eq(cdp.flat[3].state.value, REDACTED, 'password masked in snapshot');
  excludes(JSON.stringify(cdp.flat), SECRET, 'snapshot');
  eq(cdp.truncated, false, 'not truncated');
  eq(cdp.byRef.size, 8, 'ref map');
});

await test('A12 tree projection handles ignored CDP wrapper (children lifted) and cycles safely', async () => {
  const nodes = [
    { nodeId: '1', role: { value: 'RootWebArea' }, name: { value: '문서' }, childIds: ['2'] },
    { nodeId: '2', parentId: '1', ignored: true, childIds: ['3'] },
    { nodeId: '3', parentId: '2', role: { value: 'button' }, name: { value: '확인' } },
  ];
  const r = projectCdpAxTree(nodes, { generation: 2 });
  eq(r.flat.map((n) => [n.ref, n.role, n.name, n.depth]), [
    ['e1g2', 'document', '문서', 0],
    ['e2g2', 'button', '확인', 1],
  ], 'lifted ignored node');
  const cyclic = [
    { nodeId: '1', role: { value: 'button' }, name: { value: 'A' }, childIds: ['2'] },
    { nodeId: '2', parentId: '1', role: { value: 'button' }, name: { value: 'B' }, childIds: ['1'] },
  ];
  const rc = projectCdpAxTree(cyclic, { generation: 1 });
  assert(rc.flat.length === 2, 'cycle stops');
});

await test('A13 tree truncation at maxNodes keeps contiguous refs and flags truncated', async () => {
  const nodes = [{ nodeId: '1', role: { value: 'RootWebArea' }, name: { value: '목록' }, childIds: ['2', '3', '4', '5'] }];
  for (let i = 2; i <= 5; i += 1) {
    nodes.push({ nodeId: String(i), parentId: '1', role: { value: 'button' }, name: { value: `항목 ${i}` } });
  }
  const r = projectCdpAxTree(nodes, { generation: 3, maxNodes: 3 });
  eq(r.flat.length, 3, 'capped count');
  eq(r.flat.map((n) => n.ref), ['e1g3', 'e2g3', 'e3g3'], 'contiguous refs');
  eq(r.truncated, true, 'truncated flag');
});

await test('A14 CDP tree without parentId fields still yields one root (childIds drive the tree)', async () => {
  const nodes = [
    { nodeId: '1', role: { value: 'RootWebArea' }, name: { value: '문서' }, childIds: ['2', '3'] },
    { nodeId: '2', role: { value: 'button' }, name: { value: '확인' } },
    { nodeId: '3', role: { value: 'link' }, name: { value: '도움말' } },
  ];
  const r = projectCdpAxTree(nodes, { generation: 1 });
  eq(r.flat.map((n) => [n.ref, n.role, n.depth]), [
    ['e1g1', 'document', 0],
    ['e2g1', 'button', 1],
    ['e3g1', 'link', 1],
  ], 'single root, no duplicates');
  eq(r.roots.length, 1, 'one root');
  eq(r.roots[0].children.length, 2, 'two children');
});

// =============================================================================================
// B. Host 5 verbs over JSONL
// =============================================================================================

await test('B1 open: valid https URL → gate → adapter.open → snapshot (generation 1)', async () => {
  const { res, adapter, gate, audit } = await setup('cdp');
  eq(res.ok, true, 'ok');
  eq(Object.keys(res), RESPONSE_FIELDS, 'response key order');
  eq(res.result.generation, 1, 'generation');
  eq(res.result.url, 'https://example.com/login', 'url');
  eq(res.result.title, '로그인', 'title');
  eq(res.result.count, 8, 'node count');
  eq(res.result.truncated, false, 'truncated');
  eq(res.result.nodes.map((n) => n.ref), ['e1g1', 'e2g1', 'e3g1', 'e4g1', 'e5g1', 'e6g1', 'e7g1', 'e8g1'], 'refs');
  eq(adapter.calls.open, ['https://example.com/login'], 'adapter open');
  eq(adapter.calls.snapshot, 1, 'snapshot calls');
  eq(gate.calls.length, 1, 'gate called once');
  eq(gate.calls[0].op, 'open', 'gate op');
  eq(gate.calls[0].target, 'https://example.com', 'gate target origin');
  eq(audit.length, 1, 'one audit line');
  eq(audit[0].decision, 'allow', 'audit allow');
  eq(audit[0].target, 'https://example.com', 'audit target origin');
  eq(audit[0].op, 'open', 'audit op');
  excludes(JSON.stringify(audit[0]), INPUT_VALUE, 'audit has no query/value data');
});

await test('B2 state: refreshes snapshot from adapter and bumps generation', async () => {
  const { host, adapter, res } = await setup('cdp');
  const r2 = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'state', args: {} });
  eq(r2.ok, true, 'ok');
  eq(r2.result.generation, 2, 'generation bumped');
  eq(r2.result.nodes[0].ref, 'e1g2', 'refs carry new generation');
  eq(adapter.calls.snapshot, 2, 'snapshot called again');
  eq(res.result.generation, 1, 'old result unchanged');
  eq(host.generation, 2, 'host generation');
});

await test('B3 find: text / name / role / regex matching on the snapshot', async () => {
  const { host } = await setup('cdp');
  const call = (args) => host.dispatch({ v: 1, id: 9, cap: 'wkweb', op: 'find', args });

  const byText = await call({ text: '로그인' });
  eq(byText.ok, true, 'text ok');
  eq(byText.result.total, 2, '로그인 matches root+button');
  eq(byText.result.matches.map((m) => m.role).sort(), ['button', 'document'], 'matched roles');

  const byRole = await call({ role: 'textbox' });
  eq(byRole.result.total, 2, 'two textboxes');
  eq(byRole.result.matches.map((m) => m.name).sort(), ['비밀번호', '이메일'], 'textbox names');
  assert(byRole.result.matches.every((m) => m.actions.includes('fill')), 'matches carry actions');

  const byName = await call({ role: 'button', name: '로그인' });
  eq(byName.result.count, 1, 'role+name AND');
  eq(byName.result.matches[0].ref, 'e6g1', 'button ref');

  const byValue = await call({ text: INPUT_VALUE_UPPER, caseSensitive: false });
  eq(byValue.result.count, 1, 'case-insensitive value match');
  eq(byValue.result.matches[0].name, '이메일', 'value search hits textbox');
  const sensitiveValue = await call({ text: SECRET });
  eq(sensitiveValue.result.count, 0, 'sensitive value is never searchable');
  excludes(JSON.stringify(sensitiveValue), SECRET, 'find result');

  const byRegex = await call({ regex: '^비밀번호' });
  eq(byRegex.result.total, 2, 'regex matches two names');
  const badRegex = await call({ regex: '(' });
  eq(badRegex.ok, false, 'invalid regex');
  eq(badRegex.err.code, ERR_CODES.ERR_ARGS, 'invalid regex code');
  const badLimit = await call({ limit: 0 });
  eq(badLimit.err.code, ERR_CODES.ERR_ARGS, 'bad limit');
  const limited = await call({ role: 'button', limit: 1 });
  eq(limited.result.total, 2, 'total before limit');
  eq(limited.result.count, 1, 'count after limit');
  const hiddenExcluded = await call({ role: 'statictext' });
  eq(hiddenExcluded.result.count, 1, 'statictext visible');
});

await test('B4 find before any snapshot → ERR_NO_SNAPSHOT (adapter calls 0)', async () => {
  const { host, adapter } = await setup('cdp', { open: false });
  const r = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'find', args: { text: 'x' } });
  eq(r.ok, false, 'denied');
  eq(r.err.code, ERR_CODES.ERR_NO_SNAPSHOT, 'no snapshot code');
  eq(adapter.calls.total, 0, 'adapter untouched');
  eq(host.generation, 0, 'generation unchanged');
});

await test('B5 click: gate → adapter.click → re-snapshot, refs rotate', async () => {
  const { host, adapter, gate } = await setup('cdp');
  const find = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'find', args: { role: 'button', name: '로그인' } });
  const ref = find.result.matches[0].ref;
  const r = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'click', args: { ref } });
  eq(r.ok, true, 'ok');
  eq(Object.keys(r), RESPONSE_FIELDS, 'response keys');
  eq(r.result.clicked, true, 'clicked');
  eq(r.result.ref, ref, 'ref echoed');
  eq(r.result.generation, 2, 'generation 2 after click');
  eq(r.result.nodes[0].ref, 'e1g2', 'new refs');
  eq(adapter.calls.click.length, 1, 'adapter click once');
  eq(adapter.calls.click[0].ref, ref, 'clicked node ref');
  eq(adapter.calls.click[0].role, 'button', 'clicked node role');
  eq(adapter.calls.click[0].name, '로그인', 'clicked node name');
  eq(adapter.calls.snapshot, 2, 're-snapshot once');
  const lastGate = gate.calls.at(-1);
  eq(lastGate.op, 'click', 'gate op click');
  eq(lastGate.node.ref, ref, 'gate sees node');
});

await test('B6 fill (non-sensitive): gate → adapter.fill receives value → re-snapshot; value is not echoed or audited', async () => {
  const { host, adapter, gate, audit } = await setup('cdp');
  const find = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'find', args: { role: 'textbox', name: '이메일' } });
  const ref = find.result.matches[0].ref;
  const r = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'fill', args: { ref, value: NEW_VALUE } });
  eq(r.ok, true, 'ok');
  eq(r.result.filled, true, 'filled');
  eq(r.result.via, 'value', 'via value');
  eq(r.result.generation, 2, 'generation bumped');
  eq(adapter.calls.fill.length, 1, 'adapter fill once');
  eq(adapter.calls.fill[0].value, NEW_VALUE, 'adapter got value');
  eq(adapter.calls.fill[0].role, 'textbox', 'filled role');
  const g = gate.calls.at(-1);
  eq(g.op, 'fill', 'gate op fill');
  assert(!('value' in g.args), 'gate args omit value');
  eq(g.value_bytes, Buffer.byteLength(NEW_VALUE), 'gate sees byte length only');
  excludes(JSON.stringify(r), NEW_VALUE, 'response');
  excludes(JSON.stringify(audit), NEW_VALUE, 'audit');
  eq(audit.at(-1).value_bytes, Buffer.byteLength(NEW_VALUE), 'audit byte length');
});

await test('B7 Android adapter through the same host: open result equals CDP host result (caller cannot tell the backend)', async () => {
  const cdp = await setup('cdp');
  const android = await setup('android');
  eq(cdp.res.ok, true, 'cdp ok');
  eq(android.res.ok, true, 'android ok');
  eq(android.res.result, cdp.res.result, 'open results identical');
  eq(android.adapter.kind, 'android', 'android adapter kind');

  const f1 = await cdp.host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'find', args: { role: 'checkbox' } });
  const f2 = await android.host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'find', args: { role: 'checkbox' } });
  eq(f2.result, f1.result, 'find results identical');

  const c1 = await cdp.host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'click', args: { ref: 'e6g1' } });
  const c2 = await android.host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'click', args: { ref: 'e6g1' } });
  eq(c1.ok, true, 'cdp click');
  eq(c2.ok, true, 'android click');
  eq(c2.result, c1.result, 'click results identical');
  eq(android.adapter.calls.click[0], cdp.adapter.calls.click[0], 'clicked canonical node identical');
});

await test('B8 unknown fields in envelope/args are ignored (forward-compatible)', async () => {
  const { host, adapter } = await setup('cdp', { open: false });
  const r = await host.dispatch({
    v: 1, id: 'req-77', cap: 'wkweb', op: 'open',
    args: { url: 'https://example.com/login', future_option: { deep: [1, 2] } },
    trace_id: 'abc', client: { name: 'future-agent' },
  });
  eq(r.ok, true, 'ok');
  eq(r.id, 'req-77', 'string id echoed');
  eq(adapter.calls.open.length, 1, 'opened despite unknown fields');
  const s = await host.dispatch({ v: 1, id: 78, cap: 'wkweb', op: 'state', args: {}, future: true });
  eq(s.ok, true, 'state with unknown field');
});

await test('B9 cap alias "web" and canonical "wkweb" both accepted; other caps refused', async () => {
  const { host, adapter } = await setup('cdp', { open: false });
  const viaAlias = await host.dispatch({ v: 1, id: 1, cap: 'web', op: 'open', args: { url: 'https://example.com/login' } });
  eq(viaAlias.ok, true, 'alias web accepted');
  const viaCanon = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'state', args: {} });
  eq(viaCanon.ok, true, 'wkweb accepted');
  const wrongCap = await host.dispatch({ v: 1, id: 3, cap: 'browser', op: 'state', args: {} });
  eq(wrongCap.ok, false, 'unknown cap refused');
  eq(wrongCap.err.code, ERR_CODES.ERR_UNSUPPORTED_CAP, 'unsupported cap code');
  eq(wrongCap.err.scope, 'cap', 'scope cap');
  const callsBefore = adapter.calls.total;
  const wrongOp = await host.dispatch({ v: 1, id: 4, cap: 'wkweb', op: 'tap', args: {} });
  eq(wrongOp.err.code, ERR_CODES.ERR_UNSUPPORTED_CAP, 'unknown op code');
  eq(wrongOp.err.scope, 'op', 'scope op');
  eq(adapter.calls.total, callsBefore, 'adapter not called on unsupported op');
});

// =============================================================================================
// C. JSONL envelope (wk_host/1 rules)
// =============================================================================================

await test('C1 handleLine JSONL round trip: response is one line with fixed key order', async () => {
  const { host } = await setup('cdp', { open: false });
  const line = await host.handleLine(JSON.stringify({ v: 1, id: 10, cap: 'wkweb', op: 'open', args: { url: 'https://example.com/login' } }));
  assert(typeof line === 'string' && !line.includes('\n'), 'single line');
  assert(line.startsWith('{"v":1,"id":10,"ok":true,"result":'), 'fixed prefix');
  const parsed = JSON.parse(line);
  eq(Object.keys(parsed), RESPONSE_FIELDS, 'response fields order');
  eq(parsed.ok, true, 'ok');
});

await test('C2 malformed frame errors: parse, non-object, bad id, missing/wrong version, args', async () => {
  const { host, adapter } = await setup('cdp', { open: false });
  const parseErr = JSON.parse(await host.handleLine('{broken'));
  eq(parseErr.ok, false, 'parse fail');
  eq(parseErr.err.code, ERR_CODES.ERR_PARSE, 'ERR_PARSE');
  eq(parseErr.id, null, 'null id on parse error');
  eq(Object.keys(parseErr), RESPONSE_FIELDS, 'parse error keys');

  const arr = JSON.parse(await host.handleLine('[1,2,3]'));
  eq(arr.err.code, ERR_CODES.ERR_FRAME, 'array frame');

  const badId = await host.dispatch({ v: 1, id: {}, cap: 'wkweb', op: 'state' });
  eq(badId.err.code, ERR_CODES.ERR_FRAME, 'bad id');
  eq(badId.id, null, 'null id');

  const noVersion = await host.dispatch({ id: 1, cap: 'wkweb', op: 'state', args: {} });
  eq(noVersion.err.code, ERR_CODES.ERR_FRAME, 'missing v');

  const v2 = await host.dispatch({ v: 2, id: 2, cap: 'wkweb', op: 'state', args: {} });
  eq(v2.err.code, ERR_CODES.ERR_VERSION, 'v2 unsupported');
  eq(v2.err.supported_versions, [1], 'supported versions');
  eq(v2.v, 1, 'response version always 1');

  const badArgs = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'state', args: [] });
  eq(badArgs.err.code, ERR_CODES.ERR_FRAME, 'args array');

  const badOpType = await host.dispatch({ v: 1, id: 4, cap: 'wkweb', op: 5, args: {} });
  eq(badOpType.err.code, ERR_CODES.ERR_FRAME, 'op non-string');
  eq(adapter.calls.total, 0, 'adapter untouched');
});

// =============================================================================================
// D. Harness gate (pre-judgment, adapter calls 0 on deny)
// =============================================================================================

function denyFor(ops, code = 'ERR_APPROVAL_REQUIRED', message = 'user_approval_required') {
  const calls = [];
  const fn = async (payload) => {
    calls.push(payload);
    if (ops.includes(payload.op)) return { allow: false, code, message };
    return { allow: true };
  };
  fn.calls = calls;
  return fn;
}

await test('D1 open gate deny → adapter.open calls 0, audit deny with gate code', async () => {
  const gate = denyFor(['open']);
  const { host, adapter, audit } = await setup('cdp', { gate, open: false });
  const r = await host.dispatch({ v: 1, id: 1, cap: 'wkweb', op: 'open', args: { url: 'https://example.com/login' } });
  eq(r.ok, false, 'denied');
  eq(r.err.code, 'ERR_APPROVAL_REQUIRED', 'gate code propagated');
  eq(r.err.message, 'user_approval_required', 'gate message');
  eq(adapter.calls.total, 0, 'no adapter call');
  eq(gate.calls.length, 1, 'gate called');
  eq(audit[0].decision, 'deny', 'audit deny');
  eq(audit[0].err, 'ERR_APPROVAL_REQUIRED', 'audit err code');
  eq(host.generation, 0, 'generation unchanged');
});

await test('D2 click gate deny → adapter.click 0 and snapshot 0, generation unchanged', async () => {
  const gate = denyFor(['click']);
  const { host, adapter, audit } = await setup('cdp', { gate });
  const before = adapter.calls.total;
  const r = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'click', args: { ref: 'e6g1' } });
  eq(r.ok, false, 'denied');
  eq(r.err.code, 'ERR_APPROVAL_REQUIRED', 'code');
  eq(adapter.calls.click.length, 0, 'click calls 0');
  eq(adapter.calls.snapshot, 1, 'no extra snapshot');
  eq(adapter.calls.total, before, 'total adapter calls unchanged');
  eq(host.generation, 1, 'generation unchanged');
  eq(audit.at(-1).decision, 'deny', 'audit deny');
  eq(audit.at(-1).ref, 'e6g1', 'audit ref recorded');
  eq(gate.calls.at(-1).op, 'click', 'gate called for click');
});

await test('D3 fill gate deny → adapter.fill 0 and snapshot 0', async () => {
  const gate = denyFor(['fill']);
  const { host, adapter } = await setup('cdp', { gate });
  const before = adapter.calls.total;
  const r = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'fill', args: { ref: 'e3g1', value: FILL_VALUE } });
  eq(r.ok, false, 'denied');
  eq(r.err.code, 'ERR_APPROVAL_REQUIRED', 'code');
  eq(adapter.calls.fill.length, 0, 'fill calls 0');
  eq(adapter.calls.total, before, 'adapter total unchanged');
  eq(host.generation, 1, 'generation unchanged');
});

await test('D4 state gate deny → adapter.snapshot 0', async () => {
  const gate = denyFor(['state']);
  const { host, adapter } = await setup('cdp', { gate });
  const r = await host.dispatch({ v: 1, id: 4, cap: 'wkweb', op: 'state', args: {} });
  eq(r.ok, false, 'denied');
  eq(adapter.calls.snapshot, 1, 'no refresh after deny');
  eq(adapter.calls.total, 2, 'only the original open+snapshot happened');
  eq(host.generation, 1, 'generation unchanged');
});

await test('D5 throwing gate fails closed (ERR_GATE_DENIED), adapter calls 0', async () => {
  const gate = async (payload) => {
    if (payload.op === 'click') throw new Error('gate exploded');
    return { allow: true };
  };
  const { host, adapter } = await setup('cdp', { gate });
  const before = adapter.calls.total;
  const r = await host.dispatch({ v: 1, id: 5, cap: 'wkweb', op: 'click', args: { ref: 'e6g1' } });
  eq(r.ok, false, 'denied');
  eq(r.err.code, ERR_CODES.ERR_GATE_DENIED, 'fail closed code');
  eq(adapter.calls.total, before, 'adapter untouched');
});

await test('D6 missing gate defaults to DENY for every verb', async () => {
  const page = cdpPage();
  const adapter = makeAdapter('cdp', page);
  const host = createWkwebHost({ adapter, audit: [] });
  const r = await host.dispatch({ v: 1, id: 1, cap: 'wkweb', op: 'open', args: { url: page.url } });
  eq(r.ok, false, 'no gate → deny');
  eq(r.err.code, ERR_CODES.ERR_GATE_DENIED, 'gate missing code');
  eq(adapter.calls.total, 0, 'adapter untouched');
});

// =============================================================================================
// E. Stale refs, action rules, ref validation
// =============================================================================================

await test('E1 stale ref after state refresh → ERR_STALE_REF, adapter.click 0', async () => {
  const { host, adapter } = await setup('cdp');
  const stateRes = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'state', args: {} });
  eq(stateRes.result.generation, 2, 'generation 2');
  const before = adapter.calls.total;
  const r = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'click', args: { ref: 'e6g1' } });
  eq(r.ok, false, 'stale rejected');
  eq(r.err.code, ERR_CODES.ERR_STALE_REF, 'ERR_STALE_REF');
  eq(adapter.calls.click.length, 0, 'adapter click 0');
  eq(adapter.calls.total, before, 'adapter untouched');
  eq(host.generation, 2, 'generation unchanged');
});

await test('E2 stale ref after a successful click → ERR_STALE_REF (same tree index is not reused)', async () => {
  const { host, adapter } = await setup('cdp');
  const ok = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'click', args: { ref: 'e6g1' } });
  eq(ok.ok, true, 'first click ok');
  eq(ok.result.generation, 2, 'gen 2');
  const again = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'click', args: { ref: 'e6g1' } });
  eq(again.ok, false, 'old ref rejected');
  eq(again.err.code, ERR_CODES.ERR_STALE_REF, 'stale code');
  eq(adapter.calls.click.length, 1, 'no second click');
  const fresh = await host.dispatch({ v: 1, id: 4, cap: 'wkweb', op: 'click', args: { ref: 'e6g2' } });
  eq(fresh.ok, true, 'fresh gen-2 ref works');
});

await test('E3 unknown ref: out-of-range index, malformed, zero generation', async () => {
  const { host, adapter } = await setup('cdp');
  const before = adapter.calls.total;
  for (const ref of ['e999g1', 'not-a-ref', 'e0g1', 'e6g0', 'e6g999']) {
    const r = await host.dispatch({ v: 1, id: 7, cap: 'wkweb', op: 'click', args: { ref } });
    eq(r.ok, false, `ref ${ref} rejected`);
    assert([ERR_CODES.ERR_UNKNOWN_REF, ERR_CODES.ERR_STALE_REF].includes(r.err.code), `ref ${ref} code ${r.err.code}`);
  }
  const missing = await host.dispatch({ v: 1, id: 8, cap: 'wkweb', op: 'click', args: {} });
  eq(missing.err.code, ERR_CODES.ERR_ARGS, 'ref required');
  eq(adapter.calls.total, before, 'adapter untouched');
});

await test('E4 click/fill before any snapshot → ERR_NO_SNAPSHOT', async () => {
  const { host, adapter } = await setup('cdp', { open: false });
  const c = await host.dispatch({ v: 1, id: 1, cap: 'wkweb', op: 'click', args: { ref: 'e1g1' } });
  eq(c.err.code, ERR_CODES.ERR_NO_SNAPSHOT, 'click no snapshot');
  const f = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'fill', args: { ref: 'e1g1', value: 'x' } });
  eq(f.err.code, ERR_CODES.ERR_NO_SNAPSHOT, 'fill no snapshot');
  eq(adapter.calls.total, 0, 'adapter untouched');
});

await test('E5 action rules: click statictext / disabled button refused; fill button refused', async () => {
  const { host, adapter } = await setup('cdp');
  const before = adapter.calls.total;
  const clickStatic = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'click', args: { ref: 'e2g1' } });
  eq(clickStatic.err.code, ERR_CODES.ERR_ACTION_NOT_ALLOWED, 'statictext not clickable');
  const clickDisabled = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'click', args: { ref: 'e8g1' } });
  eq(clickDisabled.err.code, ERR_CODES.ERR_ACTION_NOT_ALLOWED, 'disabled button not clickable');
  const fillButton = await host.dispatch({ v: 1, id: 4, cap: 'wkweb', op: 'fill', args: { ref: 'e6g1', value: 'x' } });
  eq(fillButton.err.code, ERR_CODES.ERR_ACTION_NOT_ALLOWED, 'button not fillable');
  eq(adapter.calls.total, before, 'adapter untouched');
  eq(adapter.calls.click.length, 0, 'no click');
  eq(adapter.calls.fill.length, 0, 'no fill');
});

await test('E6 ref embeds generation so an old ref can never resolve to a different node', async () => {
  const { host, adapter } = await setup('cdp');
  const st = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'state', args: {} });
  eq(st.result.nodes[5].ref, 'e6g2', 'same index, new generation');
  const r = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'click', args: { ref: 'e6g1' } });
  eq(r.err.code, ERR_CODES.ERR_STALE_REF, 'generation mismatch detected from the ref');
  eq(adapter.calls.click.length, 0, 'no adapter click');
});

// =============================================================================================
// F. Secret boundary (vault only, 0 bytes in audit/response/errors)
// =============================================================================================

await test('F1 sensitive field with plaintext value → ERR_SECRET_FORBIDDEN, adapter.fill 0', async () => {
  const { host, adapter, audit } = await setup('cdp');
  const before = adapter.calls.total;
  const r = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'fill', args: { ref: 'e4g1', value: SECRET } });
  eq(r.ok, false, 'denied');
  eq(r.err.code, ERR_CODES.ERR_SECRET_FORBIDDEN, 'vault only');
  eq(adapter.calls.fill.length, 0, 'adapter fill 0');
  eq(adapter.calls.total, before, 'adapter untouched');
  excludes(JSON.stringify(r), SECRET, 'response');
  excludes(JSON.stringify(audit), SECRET, 'audit');
  eq(audit.at(-1).secret, false, 'audit secret flag false on refused plaintext');
});

await test('F2 sensitive field via vault handle → adapter gets secret; response/audit 0 bytes of secret', async () => {
  const vaultCalls = [];
  const vault = async (handle) => {
    vaultCalls.push(handle);
    if (handle === 'login_password') return SECRET;
    return undefined;
  };
  const { host, adapter, gate, audit } = await setup('cdp', { vault });
  const r = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'fill', args: { ref: 'e4g1', vault: 'login_password' } });
  eq(r.ok, true, 'ok');
  eq(r.result.filled, true, 'filled');
  eq(r.result.via, 'vault', 'via vault');
  eq(r.result.generation, 2, 'generation bumped');
  eq(adapter.calls.fill.length, 1, 'adapter fill once');
  eq(adapter.calls.fill[0].value, SECRET, 'adapter received the vault secret');
  eq(adapter.calls.fill[0].role, 'textbox', 'filled role');
  eq(vaultCalls, ['login_password'], 'vault resolved by handle');
  const gatePayload = gate.calls.at(-1);
  eq(gatePayload.vault, 'login_password', 'gate sees handle only');
  assert(!('value' in gatePayload), 'gate payload omits value');
  assert(!('value' in gatePayload.args), 'gate args omit value');
  eq(gatePayload.value_bytes, null, 'gate sees no secret byte length before resolution');
  excludes(JSON.stringify(gatePayload), SECRET, 'gate payload');
  excludes(JSON.stringify(r), SECRET, 'response');
  const auditJson = JSON.stringify(audit);
  excludes(auditJson, SECRET, 'audit');
  const entry = audit.at(-1);
  eq(entry.secret, true, 'audit secret true');
  eq(entry.value_bytes, Buffer.byteLength(SECRET), 'audit value_bytes is metadata only');
  eq(entry.ref, 'e4g1', 'audit ref');
  eq(entry.decision, 'allow', 'audit allow');
  assert(!JSON.stringify(audit).includes('login_password'), 'vault handle name is also kept out of audit');
});

await test('F3 vault handle missing / vault throws → ERR_VAULT_UNAVAILABLE, adapter.fill 0, no leak', async () => {
  const { host, adapter, audit } = await setup('cdp', { vault: async () => undefined });
  const before = adapter.calls.total;
  const missing = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'fill', args: { ref: 'e4g1', vault: 'nope' } });
  eq(missing.ok, false, 'missing handle');
  eq(missing.err.code, ERR_CODES.ERR_VAULT_UNAVAILABLE, 'vault unavailable');
  eq(adapter.calls.total, before, 'adapter untouched');

  const throwing = await setup('cdp', { vault: async () => { throw new Error(`vault boom ${SECRET}`); } });
  const r2 = await throwing.host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'fill', args: { ref: 'e4g1', vault: 'login_password' } });
  eq(r2.err.code, ERR_CODES.ERR_VAULT_UNAVAILABLE, 'throwing vault');
  eq(throwing.adapter.calls.fill.length, 0, 'adapter fill 0');
  excludes(JSON.stringify(r2), SECRET, 'response');
  excludes(JSON.stringify(throwing.audit), SECRET, 'audit');

  const noVault = await setup('cdp');
  const r3 = await noVault.host.dispatch({ v: 1, id: 4, cap: 'wkweb', op: 'fill', args: { ref: 'e4g1', vault: 'login_password' } });
  eq(r3.err.code, ERR_CODES.ERR_VAULT_UNAVAILABLE, 'no vault provider');
  eq(noVault.adapter.calls.fill.length, 0, 'adapter fill 0');
  excludes(JSON.stringify(audit), SECRET, 'first audit clean');
});

await test('F4 vault works with a plain object Map and value bytes limit enforced', async () => {
  const mapVault = new Map([['tok', TOKEN]]);
  const { host, adapter } = await setup('cdp', { vault: mapVault });
  const r = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'fill', args: { ref: 'e3g1', vault: 'tok' } });
  eq(r.ok, true, 'map vault ok');
  eq(adapter.calls.fill[0].value, TOKEN, 'token injected');
  excludes(JSON.stringify(await host.snapshot), TOKEN, 'snapshot clean');
  const tooLong = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'fill', args: { ref: 'e3g2', value: 'x'.repeat(8193) } });
  eq(tooLong.err.code, ERR_CODES.ERR_LIMIT, 'value too long');
});

await test('F5 fill arg validation: value+vault together / neither / bad vault handle', async () => {
  const { host, adapter } = await setup('cdp', { vault: { login_password: SECRET } });
  const before = adapter.calls.total;
  const both = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'fill', args: { ref: 'e4g1', value: 'x', vault: 'login_password' } });
  eq(both.err.code, ERR_CODES.ERR_ARGS, 'value and vault together');
  const neither = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'fill', args: { ref: 'e4g1' } });
  eq(neither.err.code, ERR_CODES.ERR_ARGS, 'neither value nor vault');
  const badHandle = await host.dispatch({ v: 1, id: 4, cap: 'wkweb', op: 'fill', args: { ref: 'e4g1', vault: '../etc/passwd' } });
  eq(badHandle.err.code, ERR_CODES.ERR_ARGS, 'bad vault handle');
  eq(adapter.calls.total, before, 'adapter untouched');
});

await test('F6 adapter error never echoes its message (which could contain a secret)', async () => {
  const { host, adapter, audit } = await setup('cdp', { vault: { login_password: SECRET } });
  adapter._throwFill = new Error(`backend failed for token ${SECRET}`);
  const r = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'fill', args: { ref: 'e4g1', vault: 'login_password' } });
  eq(r.ok, false, 'adapter error');
  eq(r.err.code, ERR_CODES.ERR_ADAPTER, 'adapter error code');
  eq(r.err.message, 'adapter_error', 'message hidden');
  excludes(JSON.stringify(r), SECRET, 'response');
  excludes(JSON.stringify(audit), SECRET, 'audit');
  excludes(JSON.stringify(r), 'backend failed', 'adapter message hidden');
  eq(host.generation, 1, 'generation not bumped on adapter failure');
});

// =============================================================================================
// G. open URL scheme guard
// =============================================================================================

await test('G1 dangerous / non-http schemes refused before gate and adapter (adapter calls 0)', async () => {
  const { host, adapter, gate } = await setup('cdp', { open: false });
  const bad = [
    'javascript:alert(1)', 'JAVASCRIPT:alert(1)', 'file:///etc/passwd', 'data:text/html,<h1>x</h1>',
    'vbscript:msgbox(1)', 'about:blank', 'blob:https://example.com/1', 'chrome://settings',
    'ftp://example.com/a', '//example.com/x', 'example.com', 'mailto:someone',
  ];
  for (const url of bad) {
    const r = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'open', args: { url } });
    eq(r.ok, false, `${url} refused`);
    eq(r.err.code, ERR_CODES.ERR_URL_SCHEME, `${url} code`);
  }
  eq(adapter.calls.total, 0, 'adapter never called');
  eq(gate.calls.length, 0, 'gate not reached for invalid scheme');
  eq(host.generation, 0, 'no snapshot');
});

await test('G2 URL credentials refused; empty/non-string/control-char/too-long URL refused', async () => {
  const { host, adapter } = await setup('cdp', { open: false });
  const credUrl = 'https://' + 'user' + ':' + 'pass' + '@' + 'example.com' + '/';
  const cred = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'open', args: { url: credUrl } });
  eq(cred.err.code, ERR_CODES.ERR_URL_CREDENTIALS, 'credentials refused');
  const empty = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'open', args: { url: '   ' } });
  eq(empty.err.code, ERR_CODES.ERR_ARGS, 'empty url');
  const nonStr = await host.dispatch({ v: 1, id: 4, cap: 'wkweb', op: 'open', args: { url: 123 } });
  eq(nonStr.err.code, ERR_CODES.ERR_ARGS, 'non-string url');
  const ctrl = await host.dispatch({ v: 1, id: 5, cap: 'wkweb', op: 'open', args: { url: 'https://example.com/\u0000' } });
  eq(ctrl.err.code, ERR_CODES.ERR_ARGS, 'control char');
  const long = await host.dispatch({ v: 1, id: 6, cap: 'wkweb', op: 'open', args: { url: `https://example.com/${'a'.repeat(4200)}` } });
  eq(long.err.code, ERR_CODES.ERR_LIMIT, 'too long');
  eq(adapter.calls.total, 0, 'adapter never called');
});

await test('G3 http:// is allowed alongside https://', async () => {
  const { host, adapter } = await setup('cdp', { open: false });
  const r = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'open', args: { url: 'http://localhost:8080/app' } });
  eq(r.ok, true, 'http allowed');
  eq(adapter.calls.open[0], 'http://localhost:8080/app', 'adapter got url');
  eq(r.result.url, 'http://localhost:8080/app', 'state url');
});

// =============================================================================================
// H. Audit log (single line per frame, structural metadata only)
// =============================================================================================

await test('H1 one audit line per frame, seq monotonic, fixed field order, decisions consistent', async () => {
  const { host, audit } = await setup('cdp', { open: false });
  const total = await (async () => {
    await host.handleLine(JSON.stringify({ v: 1, id: 1, cap: 'wkweb', op: 'open', args: { url: 'https://example.com/login' } }));
    await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'find', args: { text: '로그인' } });
    await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'state', args: {} });
    await host.dispatch({ v: 1, id: 4, cap: 'wkweb', op: 'click', args: { ref: 'e6g2' } });
    await host.dispatch({ v: 1, id: 5, cap: 'wkweb', op: 'find', args: {} });
    await host.handleLine('not json');
    await host.dispatch({ v: 1, id: 6, cap: 'wkweb', op: 'zoom', args: {} });
    return 7;
  })();
  eq(audit.length, total, 'one line per frame');
  eq(audit.map((e) => e.seq), [1, 2, 3, 4, 5, 6, 7], 'seq 1..N');
  for (const entry of audit) {
    eq(Object.keys(entry), AUDIT_FIELDS, 'audit field order');
    eq(entry.session, 'test-session', 'session');
  }
  eq(audit[0].decision, 'allow', 'open allow');
  eq(audit[0].arg_keys, ['url'], 'open arg keys');
  eq(audit[1].decision, 'allow', 'find allow');
  eq(audit[2].decision, 'allow', 'state allow');
  eq(audit[3].decision, 'allow', 'click allow');
  eq(audit[3].ref, 'e6g2', 'click ref');
  eq(audit[4].decision, 'allow', 'find all allow');
  eq(audit[5].decision, 'deny', 'parse deny');
  eq(audit[5].err, ERR_CODES.ERR_PARSE, 'parse err');
  eq(audit[5].op, null, 'parse op null');
  eq(audit[6].decision, 'deny', 'unknown op deny');
  eq(audit[6].err, ERR_CODES.ERR_UNSUPPORTED_CAP, 'unknown op err');
  assert(audit.every((e) => typeof e.ms === 'number' && e.ms >= 0), 'ms numeric');
  assert(audit.every((e) => typeof e.ts === 'string'), 'ts string');
});

await test('H2 audit never stores arg values, URLs with queries, or secrets', async () => {
  const { host, audit } = await setup('cdp', { vault: { login_password: SECRET } });
  await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'open', args: { url: 'https://example.com/login?token=SUPERSECRETQUERY' } });
  await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'find', args: { text: '이메일' } });
  await host.dispatch({ v: 1, id: 4, cap: 'wkweb', op: 'fill', args: { ref: 'e3g2', value: 'plain-value-never-audited' } });
  await host.dispatch({ v: 1, id: 5, cap: 'wkweb', op: 'fill', args: { ref: 'e4g3', vault: 'login_password' } });
  const json = JSON.stringify(audit);
  excludes(json, SECRET, 'audit secret');
  excludes(json, 'plain-value-never-audited', 'audit plain fill value');
  excludes(json, 'SUPERSECRETQUERY', 'audit url query');
  excludes(json, '이메일', 'audit find text');
  eq(audit[0].target, 'https://example.com', 'target is origin only');
});

// =============================================================================================
// I. Adapter contract (focus theft 0, human-tab isolation)
// =============================================================================================

await test('I1 validateAdapterContract accepts a valid adapter and lists violations', async () => {
  const good = makeAdapter('cdp', cdpPage());
  eq(validateAdapterContract(good), [], 'valid adapter');
  const noSnapshot = { kind: 'cdp', open: async () => {} };
  eq(validateAdapterContract(noSnapshot), ['snapshot_missing'], 'snapshot missing');
  const badKind = { ...good, kind: 'magic' };
  eq(validateAdapterContract(badKind), ['kind_invalid'], 'bad kind');
  const focusStealer = { ...good, stealsFocus: true };
  eq(validateAdapterContract(focusStealer), ['focus_steal_declared'], 'focus steal declared');
  const sharedTab = { ...good, tabIsolation: 'shared' };
  eq(validateAdapterContract(sharedTab), ['human_tab_shared'], 'shared human tab');
  eq(validateAdapterContract(null), ['adapter_not_object'], 'null adapter');
});

await test('I2 createWkwebHost refuses an adapter that steals focus or shares the human tab', async () => {
  const good = makeAdapter('cdp', cdpPage());
  const e1 = await throwsCode(() => createWkwebHost({ adapter: { ...good, stealsFocus: true }, gate: allowGate() }), 'ERR_ADAPTER', 'focus steal');
  includes(e1.message, 'focus_steal_declared', 'error names violation');
  const e2 = await throwsCode(() => createWkwebHost({ adapter: { ...good, tabIsolation: 'shared' }, gate: allowGate() }), 'ERR_ADAPTER', 'shared tab');
  includes(e2.message, 'human_tab_shared', 'error names shared tab');
  const e3 = await throwsCode(() => createWkwebHost({ adapter: { kind: 'cdp' }, gate: allowGate() }), 'ERR_ADAPTER', 'missing snapshot');
  includes(e3.message, 'snapshot_missing', 'error names missing snapshot');
});

// =============================================================================================
// J. Constants surface
// =============================================================================================

await test('J1 exported constants: protocol, verbs, field orders, roles, actions, error codes', async () => {
  eq(PROTOCOL.VERSION, 1, 'protocol version');
  eq(PROTOCOL.CAP, 'wkweb', 'cap');
  eq(PROTOCOL.CAP_ALIAS, 'web', 'alias');
  eq(VERBS, ['open', 'find', 'click', 'fill', 'state'], 'verbs');
  eq(REQUEST_FIELDS, ['v', 'id', 'cap', 'op', 'args'], 'request fields');
  eq(RESPONSE_FIELDS, ['v', 'id', 'ok', 'result', 'err'], 'response fields');
  eq(AUDIT_FIELDS[0], 'seq', 'audit starts with seq');
  assert(CANONICAL_ROLES.includes('textbox') && CANONICAL_ROLES.includes('button') && CANONICAL_ROLES.includes('document'), 'roles');
  eq(ACTION_VOCAB, ['click', 'fill'], 'actions');
  eq(STATE_FIELDS, ['disabled', 'hidden', 'focused', 'editable', 'readonly', 'required', 'checked', 'selected', 'expanded', 'sensitive', 'value'], 'state fields');
  for (const code of ['ERR_PARSE', 'ERR_FRAME', 'ERR_VERSION', 'ERR_UNSUPPORTED_CAP', 'ERR_STALE_REF', 'ERR_SECRET_FORBIDDEN', 'ERR_GATE_DENIED', 'ERR_URL_SCHEME']) {
    assert(ERR_CODES[code] === code, `error code ${code}`);
  }
  const canonical = projectCanonicalTree([{ role: 'button', name: '수동', state: {} }], { generation: 4 });
  eq(canonical.flat.map((n) => n.ref), ['e1g4'], 'canonical tree refs');
});

await test('K1 click/fill/open: a failed re-snapshot leaves no snapshot, so old refs cannot act twice', async () => {
  for (const [op, args] of [['click', { ref: 'e6g1' }], ['fill', { ref: 'e3g1', value: FILL_VALUE }], ['open', { url: 'https://example.com/next' }]]) {
    const { host, adapter } = await setup('cdp');
    const good = adapter.snapshot;
    adapter.snapshot = async () => { throw new Error('gone'); };
    const first = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op, args });
    eq(first.err.code, ERR_CODES.ERR_ADAPTER, `${op}: re-snapshot failed`);
    const before = adapter.calls.click.length + adapter.calls.fill.length;
    const retry = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'click', args: { ref: 'e6g1' } });
    eq(retry.err.code, ERR_CODES.ERR_NO_SNAPSHOT, `${op}: the old ref no longer resolves`);
    eq(adapter.calls.click.length + adapter.calls.fill.length, before, `${op}: nothing acted twice`);
    adapter.snapshot = good;
    const again = await host.dispatch({ v: 1, id: 4, cap: 'wkweb', op: 'state', args: {} });
    eq(again.result.generation, 2, `${op}: the next snapshot is a new generation`);
  }
});

await test('K2 snapshot url carries no query or fragment', async () => {
  const { host } = await setup('cdp', { open: false });
  const r = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'open', args: { url: `https://example.com/login?token=${TOKEN}#frag` } });
  eq(r.result.url, 'https://example.com/login', 'url without query and fragment');
  excludes(JSON.stringify(r), TOKEN, 'query token');
});

await test('K3 a vault secret filled into a plain field never comes back', async () => {
  const page = cdpPage();
  const adapter = makeAdapter('cdp', page);
  const fill = adapter.fill;
  adapter.fill = async (node, value) => {
    await fill(node, value);
    // the page really stores the value, and also shows it in a label and the title
    page.nodes[2].value = { value };
    page.nodes[1].name = { value: `welcome ${value}` };
  };
  const { host, audit } = await setup('cdp', { adapter, vault: { tok: SECRET } });
  const filled = await host.dispatch({ v: 1, id: 2, cap: 'wkweb', op: 'fill', args: { ref: 'e3g1', vault: 'tok' } });
  eq(filled.ok, true, 'filled');
  excludes(JSON.stringify(filled), SECRET, 'fill result');
  const later = await host.dispatch({ v: 1, id: 3, cap: 'wkweb', op: 'state', args: {} });
  excludes(JSON.stringify(later), SECRET, 'later state');
  const found = await host.dispatch({ v: 1, id: 4, cap: 'wkweb', op: 'find', args: { text: SECRET.slice(8, 20) } });
  eq(found.result.total, 0, 'no piece of the secret can be searched for');
  page.nodes[2].value = { value: SECRET.slice(0, 10) }; // a field that cuts what it is given
  const cut = await host.dispatch({ v: 1, id: 5, cap: 'wkweb', op: 'state', args: {} });
  excludes(JSON.stringify(cut), SECRET.slice(0, 10), 'cut value');
  excludes(JSON.stringify(audit), SECRET, 'audit');
});

// ---------------------------------------------------------------------------------------------

const report = {
  suite: 'wkweb',
  node: process.version,
  v8: process.versions.v8,
  tests: passed + failed,
  passed,
  failed,
  checks,
  failures,
  ranAt: new Date().toISOString(),
};
console.log(JSON.stringify(report));
process.exitCode = failed === 0 ? 0 : 1;
