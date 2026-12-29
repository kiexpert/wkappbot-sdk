// wkweb.mjs — wkweb: an a11y-first web/app interpretation layer (Node 24, zero external deps).
//
// Philosophy (never inverted):
//   The ONE semantic body is the canonical a11y node: { ref, role, name, state, actions, children }.
//   "Web" (Chrome DevTools Protocol Accessibility.getFullAXTree) and "Android app"
//   (AccessibilityNodeInfo) are merely two BACKEND ADAPTERS that are projected into the SAME
//   canonical a11y node. A caller never knows which backend sits below.
//
// Wire contract (reuses the wk_host/1 JSONL envelope, #1551):
//   request : {"v":1,"id":<id>,"cap":"wkweb"|"web","op":"open|find|click|fill|state","args":{...}}
//   response: {"v":1,"id":<id>,"ok":<bool>,"result":<any>,"err":null|{"code":"ERR_...","message":"..."}}
//
// Five verbs, one shape:
//   open  {url}                         -> navigate (http/https only), snapshot
//   state {}                            -> refresh snapshot from adapter, snapshot
//   find  {role?, name?, text?, regex?, limit?} -> search the current snapshot
//   click {ref}                         -> gate -> adapter.click -> snapshot (refs rotate)
//   fill  {ref, value|vault}            -> gate -> adapter.fill -> snapshot (refs rotate)
//
// Invariants enforced here:
//   - Harness pre-judgment: every verb is judged by the injected gate BEFORE any adapter call.
//     A deny (or a throwing gate) leaves the adapter call counter at 0.
//   - Default DENY when no gate is injected; a gate that throws fails closed.
//   - Stale refs: refs carry their snapshot generation (e\N g<generation>). Any ref from an older
//     snapshot is refused with ERR_STALE_REF before an adapter call, so a stale click can never
//     hit a different node that happens to sit at the same tree index.
//   - Secret boundary: password/card fields (state.sensitive) can only be filled through a vault
//     handle. Raw values on a sensitive node are refused (ERR_SECRET_FORBIDDEN). Secret values
//     never appear in a response, an error message, or the single audit JSONL line (0 bytes).
//   - Unknown fields (envelope, args, raw backend nodes) are IGNORED (forward-compatible).

import { performance } from 'node:perf_hooks';

export const PROTOCOL = Object.freeze({
  VERSION: 1,
  CAP: 'wkweb',
  CAP_ALIAS: 'web',
  AUDIT_FORMAT: 'wkweb.a11y.audit/1',
});

export const VERBS = Object.freeze(['open', 'find', 'click', 'fill', 'state']);
export const REQUEST_FIELDS = Object.freeze(['v', 'id', 'cap', 'op', 'args']);
export const RESPONSE_FIELDS = Object.freeze(['v', 'id', 'ok', 'result', 'err']);
export const AUDIT_FIELDS = Object.freeze([
  'seq', 'ts', 'session', 'v', 'id', 'op', 'decision', 'err', 'ref',
  'arg_keys', 'value_bytes', 'secret', 'target', 'bytes', 'ms',
]);

export const REDACTED = '[REDACTED]';

// Canonical role vocabulary. Anything a backend calls a role outside this set is projected to
// 'generic' (a stable, harmless role) rather than leaking backend-specific spelling.
export const CANONICAL_ROLES = Object.freeze([
  'document', 'generic', 'group', 'banner', 'navigation', 'main', 'form', 'region',
  'article', 'complementary', 'contentinfo', 'paragraph', 'heading', 'statictext',
  'button', 'link', 'textbox', 'searchbox', 'checkbox', 'radio', 'switch',
  'combobox', 'listbox', 'option', 'menuitem', 'tab', 'spinbutton',
  'img', 'list', 'listitem', 'table', 'row', 'cell', 'dialog', 'alert', 'status',
  'progressbar', 'slider', 'separator', 'toolbar',
]);

const CLICK_ROLES = new Set([
  'button', 'link', 'checkbox', 'radio', 'switch', 'combobox', 'option', 'menuitem', 'tab',
]);
const FILL_ROLES = new Set(['textbox', 'searchbox', 'spinbutton']);
export const ACTION_VOCAB = Object.freeze(['click', 'fill']);

export const STATE_FIELDS = Object.freeze([
  'disabled', 'hidden', 'focused', 'editable', 'readonly', 'required',
  'checked', 'selected', 'expanded', 'sensitive', 'value',
]);

export const ERR_CODES = Object.freeze({
  ERR_PARSE: 'ERR_PARSE',
  ERR_FRAME: 'ERR_FRAME',
  ERR_VERSION: 'ERR_VERSION',
  ERR_UNSUPPORTED_CAP: 'ERR_UNSUPPORTED_CAP',
  ERR_ARGS: 'ERR_ARGS',
  ERR_URL_SCHEME: 'ERR_URL_SCHEME',
  ERR_URL_CREDENTIALS: 'ERR_URL_CREDENTIALS',
  ERR_NO_SNAPSHOT: 'ERR_NO_SNAPSHOT',
  ERR_UNKNOWN_REF: 'ERR_UNKNOWN_REF',
  ERR_STALE_REF: 'ERR_STALE_REF',
  ERR_ACTION_NOT_ALLOWED: 'ERR_ACTION_NOT_ALLOWED',
  ERR_SECRET_FORBIDDEN: 'ERR_SECRET_FORBIDDEN',
  ERR_VAULT_UNAVAILABLE: 'ERR_VAULT_UNAVAILABLE',
  ERR_GATE_DENIED: 'ERR_GATE_DENIED',
  ERR_ADAPTER: 'ERR_ADAPTER',
  ERR_LIMIT: 'ERR_LIMIT',
  ERR_INTERNAL: 'ERR_INTERNAL',
});

const NAME_RE = /^[A-Za-z0-9][A-Za-z0-9._-]{0,47}$/;
const REF_RE = /^e([1-9][0-9]{0,5})g([1-9][0-9]{0,5})$/;
const VAULT_HANDLE_RE = /^[A-Za-z0-9._:-]{1,64}$/;
const SCHEME_RE = /^[A-Za-z][A-Za-z0-9+.-]*:/;
const GATE_CODE_RE = /^ERR_[A-Z0-9_]{1,48}$/;

const MAX_URL_BYTES = 4096;
const MAX_VALUE_BYTES = 8192;
const MAX_NAME_CHARS = 512;
const MAX_VALUE_CHARS = 4096;
const MAX_REGEX_CHARS = 256;
const DEFAULT_MAX_NODES = 500;
const DEFAULT_FIND_LIMIT = 50;
const MAX_FIND_LIMIT = 200;

// ---------------------------------------------------------------------------------------------
// Role vocabulary mapping (both backends converge on the same canonical role names).
// ---------------------------------------------------------------------------------------------

const ROLE_ALIASES = new Map([
  ['document', 'document'], ['rootwebarea', 'document'], ['webarea', 'document'], ['application', 'document'],
  ['generic', 'generic'], ['none', 'generic'], ['presentation', 'generic'], ['group', 'group'],
  ['banner', 'banner'], ['navigation', 'navigation'], ['main', 'main'], ['form', 'form'],
  ['region', 'region'], ['article', 'article'], ['complementary', 'complementary'],
  ['contentinfo', 'contentinfo'], ['paragraph', 'paragraph'], ['heading', 'heading'],
  ['statictext', 'statictext'], ['text', 'statictext'], ['textnode', 'statictext'],
  ['button', 'button'], ['pushbutton', 'button'], ['togglebutton', 'button'],
  ['link', 'link'],
  ['textbox', 'textbox'], ['textfield', 'textbox'], ['textarea', 'textbox'],
  ['searchbox', 'searchbox'], ['searchfield', 'searchbox'],
  ['checkbox', 'checkbox'], ['radio', 'radio'], ['radiobutton', 'radio'], ['switch', 'switch'],
  ['combobox', 'combobox'], ['popupbutton', 'combobox'],
  ['listbox', 'listbox'], ['option', 'option'], ['menuitem', 'menuitem'], ['tab', 'tab'],
  ['spinbutton', 'spinbutton'],
  ['img', 'img'], ['image', 'img'], ['list', 'list'], ['listitem', 'listitem'],
  ['table', 'table'], ['grid', 'table'], ['row', 'row'], ['cell', 'cell'], ['gridcell', 'cell'],
  ['columnheader', 'cell'], ['rowheader', 'cell'],
  ['dialog', 'dialog'], ['alertdialog', 'dialog'], ['alert', 'alert'],
  ['status', 'status'], ['log', 'status'], ['timer', 'status'], ['marquee', 'status'],
  ['progressbar', 'progressbar'], ['slider', 'slider'], ['separator', 'separator'],
  ['toolbar', 'toolbar'],
]);

const ANDROID_CLASS_ROLES = new Map([
  ['Button', 'button'], ['ImageButton', 'button'], ['MaterialButton', 'button'],
  ['EditText', 'textbox'], ['AppCompatEditText', 'textbox'], ['TextInputEditText', 'textbox'],
  ['TextView', 'statictext'], ['AppCompatTextView', 'statictext'], ['MaterialTextView', 'statictext'],
  ['CheckBox', 'checkbox'], ['MaterialCheckBox', 'checkbox'],
  ['RadioButton', 'radio'], ['MaterialRadioButton', 'radio'],
  ['Switch', 'switch'], ['SwitchCompat', 'switch'], ['SwitchMaterial', 'switch'], ['ToggleButton', 'switch'],
  ['ImageView', 'img'], ['AppCompatImageView', 'img'], ['Image', 'img'],
  ['SeekBar', 'slider'], ['ProgressBar', 'progressbar'], ['Spinner', 'combobox'],
  ['AutoCompleteTextView', 'combobox'], ['MultiAutoCompleteTextView', 'combobox'],
  ['ListView', 'list'], ['RecyclerView', 'list'], ['GridView', 'list'],
  ['WebView', 'document'],
]);

export function canonicalRole(rawRole) {
  if (typeof rawRole !== 'string') return 'generic';
  const key = rawRole.trim().toLowerCase().replace(/[\s_-]+/g, '');
  if (!key) return 'generic';
  return ROLE_ALIASES.get(key) ?? 'generic';
}

// ---------------------------------------------------------------------------------------------
// Canonical a11y node.
// ---------------------------------------------------------------------------------------------

const isPlainObject = (v) => v !== null && typeof v === 'object' && !Array.isArray(v);
const bool = (v) => v === true || v === 'true';
const cleanName = (v) => (typeof v === 'string' ? v.trim().slice(0, MAX_NAME_CHARS) : '');

function normalizeChecked(v) {
  if (v === true || v === 'true') return true;
  if (v === false || v === 'false') return false;
  if (v === 'mixed') return 'mixed';
  return null;
}

function normalizeExpanded(v) {
  if (v === true || v === 'true') return true;
  if (v === false || v === 'false') return false;
  return null;
}

function deriveActions(role, state) {
  const actions = [];
  if (state.hidden) return actions;
  if (CLICK_ROLES.has(role) && !state.disabled) actions.push('click');
  if (state.editable) actions.push('fill');
  return actions;
}

export function normalizeA11yNode(raw, opts = {}) {
  const r = isPlainObject(raw) ? raw : {};
  const role = canonicalRole(r.role);
  const name = cleanName(r.name);
  const rs = isPlainObject(r.state) ? r.state : {};

  const disabled = bool(rs.disabled);
  const hidden = bool(rs.hidden);
  const focused = bool(rs.focused);
  const readonly = bool(rs.readonly);
  const required = bool(rs.required);
  const selected = bool(rs.selected);
  const sensitive = bool(rs.sensitive);
  const checked = normalizeChecked(rs.checked);
  const expanded = normalizeExpanded(rs.expanded);
  const editable = FILL_ROLES.has(role) && !readonly && !disabled && !hidden;

  let value = rs.value !== undefined ? rs.value : r.value;
  if (typeof value !== 'string') value = null;
  if (value === '') value = null;
  if (value !== null) value = value.slice(0, MAX_VALUE_CHARS);
  if (sensitive) value = value === null ? null : REDACTED;

  const state = {
    disabled, hidden, focused, editable, readonly, required,
    checked, selected, expanded, sensitive, value,
  };

  let actions = deriveActions(role, state);
  if (Array.isArray(r.actions)) {
    // Provided actions may restrict the derived set but can never add an impossible action.
    const provided = new Set(r.actions.filter((a) => typeof a === 'string').map((a) => a.toLowerCase()));
    actions = actions.filter((a) => provided.has(a));
  }

  const children = Array.isArray(r.children)
    ? r.children.map((c) => normalizeA11yNode(c)).filter(Boolean)
    : [];

  const ref = typeof r.ref === 'string' && r.ref.length > 0
    ? r.ref
    : (typeof opts.ref === 'string' && opts.ref.length > 0 ? opts.ref : null);

  return { ref, role, name, state, actions, children };
}

function axValue(v) {
  if (typeof v === 'string') return v;
  if (v && typeof v === 'object') {
    if (typeof v.value === 'string') return v.value;
    if (typeof v.value === 'number' || typeof v.value === 'boolean') return String(v.value);
  }
  return '';
}

function axProperties(node) {
  const out = {};
  if (Array.isArray(node.properties)) {
    for (const p of node.properties) {
      if (!p || typeof p.name !== 'string') continue;
      const val = p.value && typeof p.value === 'object' ? p.value.value : p.value;
      out[p.name] = val;
    }
  } else if (isPlainObject(node.properties)) {
    Object.assign(out, node.properties);
  }
  return out;
}

// Project a Chrome DevTools Protocol Accessibility.getFullAXTree node into the canonical a11y node.
// Returns null for ignored nodes (the tree builder lifts their children into place).
export function projectCdpAxNode(cdpNode, opts = {}) {
  if (!isPlainObject(cdpNode)) return null;
  if (cdpNode.ignored === true) return null;

  const rawRole = axValue(cdpNode.role);
  const role = canonicalRole(rawRole);
  const name = axValue(cdpNode.name) || (typeof cdpNode.name === 'string' ? cdpNode.name : '');
  const props = axProperties(cdpNode);
  const value = axValue(cdpNode.value);

  const sensitive = props.protected === true || props.sensitive === true || props.password === true
    || cdpNode.sensitive === true || cdpNode.inputType === 'password';

  const state = {
    disabled: bool(props.disabled) || cdpNode.disabled === true,
    hidden: bool(props.hidden) || cdpNode.hidden === true,
    focused: bool(props.focused) || cdpNode.focused === true,
    readonly: bool(props.readonly) || cdpNode.readonly === true,
    required: bool(props.required) || cdpNode.required === true,
    checked: normalizeChecked(props.checked !== undefined ? props.checked : cdpNode.checked),
    selected: bool(props.selected) || cdpNode.selected === true,
    expanded: normalizeExpanded(props.expanded !== undefined ? props.expanded : cdpNode.expanded),
    sensitive,
    value: value || null,
  };

  return normalizeA11yNode({ ref: cdpNode.ref, role, name, state, value: state.value }, opts);
}

// Project an Android AccessibilityNodeInfo (JSON model) into the canonical a11y node.
export function projectAndroidNode(androidNode, opts = {}) {
  if (!isPlainObject(androidNode)) return null;
  if (androidNode.isImportantForAccessibility === false) return null;

  const className = typeof androidNode.className === 'string' ? androidNode.className : '';
  const shortClass = className.split('.').pop() || '';

  let role = ANDROID_CLASS_ROLES.get(shortClass) ?? 'generic';
  if (androidNode.isHeading === true) role = 'heading';
  // A clickable TextView is Android's usual "link" (clickable text), matching CDP role "link".
  if (role === 'statictext' && androidNode.isClickable === true) role = 'link';

  const contentDescription = cleanName(androidNode.contentDescription);
  const text = typeof androidNode.text === 'string' ? androidNode.text : '';
  const hint = typeof androidNode.hintText === 'string'
    ? androidNode.hintText
    : (typeof androidNode.hint === 'string' ? androidNode.hint : '');

  const isTextEntry = FILL_ROLES.has(role) || role === 'combobox';
  const name = isTextEntry
    ? (contentDescription || cleanName(hint))
    : (contentDescription || cleanName(text) || cleanName(hint));
  const value = isTextEntry ? (text !== '' ? text : null) : null;

  const sensitive = androidNode.isPassword === true || androidNode.sensitive === true
    || androidNode.inputType === 'password';

  const readonly = androidNode.isReadOnly === true || androidNode.readonly === true
    || (isTextEntry && androidNode.isEditable === false && androidNode.isEnabled !== false);

  const checked = (androidNode.isCheckable === true || role === 'checkbox' || role === 'radio' || role === 'switch')
    ? androidNode.isChecked === true
    : null;

  const state = {
    disabled: androidNode.isEnabled === false,
    hidden: androidNode.isVisibleToUser === false || androidNode.visibleToUser === false,
    focused: androidNode.isFocused === true,
    readonly,
    required: androidNode.isRequired === true,
    checked,
    selected: androidNode.isSelected === true,
    expanded: typeof androidNode.isExpanded === 'boolean' ? androidNode.isExpanded : null,
    sensitive,
    value,
  };

  const children = Array.isArray(androidNode.children)
    ? androidNode.children.map((c) => projectAndroidNode(c)).filter(Boolean)
    : [];

  return normalizeA11yNode({ ref: androidNode.ref, role, name, state, value, children }, opts);
}

// ---------------------------------------------------------------------------------------------
// Tree projection + ref assignment.
// Refs embed the snapshot generation: e<preorder index>g<generation>. A caller that kept a ref
// from an older snapshot is detected by the generation inside the ref itself.
// ---------------------------------------------------------------------------------------------

function finalizeTree(canonRoots, generation, maxNodes) {
  const flat = [];
  const byRef = new Map();
  let counter = 0;
  let truncated = false;

  function walk(node, depth) {
    if (counter >= maxNodes) {
      truncated = true;
      return null;
    }
    counter += 1;
    const ref = `e${counter}g${generation}`;
    const out = {
      ref,
      role: node.role,
      name: node.name,
      state: node.state,
      actions: node.actions,
      children: [],
    };
    byRef.set(ref, out);
    flat.push({ ref, role: out.role, name: out.name, state: out.state, actions: out.actions, depth });
    for (const child of node.children) {
      const built = walk(child, depth + 1);
      if (built) out.children.push(built);
    }
    return out;
  }

  const roots = [];
  for (const r of canonRoots) {
    const built = walk(r, 0);
    if (built) roots.push(built);
  }
  return { roots, flat, byRef, truncated };
}

export function projectCdpAxTree(nodes, opts = {}) {
  const generation = Number.isInteger(opts.generation) && opts.generation > 0 ? opts.generation : 1;
  const maxNodes = Number.isInteger(opts.maxNodes) && opts.maxNodes > 0 ? opts.maxNodes : DEFAULT_MAX_NODES;
  if (!Array.isArray(nodes)) return finalizeTree([], generation, maxNodes);

  const byId = new Map();
  const referencedAsChild = new Set();
  for (const n of nodes) {
    if (isPlainObject(n) && n.nodeId !== undefined && n.nodeId !== null) byId.set(String(n.nodeId), n);
    if (isPlainObject(n) && Array.isArray(n.childIds)) {
      for (const cid of n.childIds) referencedAsChild.add(String(cid));
    }
  }
  const visited = new Set();

  const build = (raw) => {
    if (!isPlainObject(raw)) return [];
    if (raw.nodeId !== undefined && raw.nodeId !== null) {
      const key = String(raw.nodeId);
      if (visited.has(key)) return [];
      visited.add(key);
    }
    const childIds = Array.isArray(raw.childIds) ? raw.childIds : [];
    const kidsRaw = [];
    for (const cid of childIds) {
      const c = byId.get(String(cid));
      if (c) kidsRaw.push(c);
    }

    if (raw.ignored === true) {
      const lifted = [];
      for (const c of kidsRaw) lifted.push(...build(c));
      return lifted;
    }
    const projected = projectCdpAxNode(raw);
    if (!projected) {
      const lifted = [];
      for (const c of kidsRaw) lifted.push(...build(c));
      return lifted;
    }
    const children = [];
    for (const c of kidsRaw) children.push(...build(c));
    projected.children = children;
    return [projected];
  };

  const roots = [];
  for (const n of nodes) {
    if (!isPlainObject(n)) continue;
    const pid = n.parentId !== undefined && n.parentId !== null ? String(n.parentId) : null;
    const hasParent = pid !== null && byId.has(pid);
    const isChild = n.nodeId !== undefined && n.nodeId !== null && referencedAsChild.has(String(n.nodeId));
    // A node listed in someone's childIds is never a root, even when parentId is omitted.
    if (!hasParent && !isChild) roots.push(...build(n));
  }
  if (roots.length === 0) {
    for (const n of nodes) {
      const built = build(n);
      if (built.length) {
        roots.push(...built);
        break;
      }
    }
  }
  return finalizeTree(roots, generation, maxNodes);
}

export function projectAndroidTree(roots, opts = {}) {
  const generation = Number.isInteger(opts.generation) && opts.generation > 0 ? opts.generation : 1;
  const maxNodes = Number.isInteger(opts.maxNodes) && opts.maxNodes > 0 ? opts.maxNodes : DEFAULT_MAX_NODES;
  const list = Array.isArray(roots) ? roots : (roots ? [roots] : []);
  const canon = list.map((n) => projectAndroidNode(n)).filter(Boolean);
  return finalizeTree(canon, generation, maxNodes);
}

export function projectCanonicalTree(roots, opts = {}) {
  const generation = Number.isInteger(opts.generation) && opts.generation > 0 ? opts.generation : 1;
  const maxNodes = Number.isInteger(opts.maxNodes) && opts.maxNodes > 0 ? opts.maxNodes : DEFAULT_MAX_NODES;
  const list = Array.isArray(roots) ? roots : (roots ? [roots] : []);
  const canon = list.map((n) => normalizeA11yNode(n)).filter(Boolean);
  return finalizeTree(canon, generation, maxNodes);
}

// ---------------------------------------------------------------------------------------------
// Adapter contract + host.
// ---------------------------------------------------------------------------------------------

export function validateAdapterContract(adapter) {
  const errors = [];
  if (!isPlainObject(adapter)) return ['adapter_not_object'];
  if (!['cdp', 'android', 'canonical'].includes(adapter.kind)) errors.push('kind_invalid');
  if (typeof adapter.snapshot !== 'function') errors.push('snapshot_missing');
  if (typeof adapter.open !== 'function') errors.push('open_missing');
  // Security declarations an adapter must never carry (focus theft / sharing the human's tab).
  if (adapter.stealsFocus === true) errors.push('focus_steal_declared');
  if (adapter.tabIsolation === 'shared') errors.push('human_tab_shared');
  return errors;
}

class WkwebError extends Error {
  constructor(code, message, extra) {
    super(message ?? code);
    this.name = 'WkwebError';
    this.code = Object.prototype.hasOwnProperty.call(ERR_CODES, code)
      ? code
      : (typeof code === 'string' && GATE_CODE_RE.test(code) ? code : ERR_CODES.ERR_INTERNAL);
    this.extra = extra && typeof extra === 'object' ? extra : null;
  }

  toErr() {
    return this.extra
      ? { code: this.code, message: this.message ?? this.code, ...this.extra }
      : { code: this.code, message: this.message ?? this.code };
  }
}

const validId = (id) => (Number.isInteger(id) && id >= 0)
  || (typeof id === 'string' && id.length >= 1 && id.length <= 64);

const PUBLIC_NODE_FIELDS = ['ref', 'role', 'name', 'state', 'actions'];
function flatNode(node) {
  return {
    ref: node.ref,
    role: node.role,
    name: node.name,
    state: node.state,
    actions: node.actions,
  };
}

function validateOpenUrl(input) {
  if (typeof input !== 'string') throw new WkwebError('ERR_ARGS', 'url_required');
  const url = input.trim();
  if (url.length === 0) throw new WkwebError('ERR_ARGS', 'url_required');
  if (Buffer.byteLength(url, 'utf8') > MAX_URL_BYTES) throw new WkwebError('ERR_LIMIT', 'url_too_long');
  if (/[\u0000-\u001f\u007f]/.test(url)) throw new WkwebError('ERR_ARGS', 'url_control_char');
  if (!SCHEME_RE.test(url)) throw new WkwebError('ERR_URL_SCHEME', 'scheme_required');
  let parsed;
  try {
    parsed = new URL(url);
  } catch {
    throw new WkwebError('ERR_ARGS', 'invalid_url');
  }
  const proto = parsed.protocol.toLowerCase();
  if (proto !== 'http:' && proto !== 'https:') throw new WkwebError('ERR_URL_SCHEME', 'scheme_not_allowed');
  if (parsed.username || parsed.password) throw new WkwebError('ERR_URL_CREDENTIALS', 'url_credentials_forbidden');
  return { url, origin: parsed.origin };
}

function makeAuditSink(audit) {
  if (typeof audit === 'function') return audit;
  if (Array.isArray(audit)) return (entry) => { audit.push(entry); };
  if (audit && typeof audit.write === 'function') return (entry) => audit.write(entry);
  if (audit && typeof audit.log === 'function') return (entry) => audit.log(entry);
  return () => {};
}

export function createWkwebHost(options = {}) {
  const { adapter, gate, vault, session = 'wkweb', maxNodes = DEFAULT_MAX_NODES } = options;
  const adapterErrors = validateAdapterContract(adapter);
  if (adapterErrors.length > 0) {
    throw new WkwebError('ERR_ADAPTER', `adapter_contract:${adapterErrors.join(',')}`);
  }
  const auditSink = makeAuditSink(options.audit);

  const state = {
    generation: 0,
    url: null,
    title: '',
    roots: [],
    flat: [],
    byRef: new Map(),
    truncated: false,
    hasSnapshot: false,
  };
  let seq = 0;

  // Values resolved from the vault. A page may keep and show one (a plain field, a "show password" switch), so every
  // later snapshot is masked before it is stored: results and find never see them.
  const secrets = new Set();
  const maskText = (text) => [...secrets].reduce((out, s) => out.split(s).join(REDACTED), text);
  const maskValue = (value) => {
    if (typeof value !== 'string') return value;
    // a field with a length limit keeps only the start of what it was given
    if (value.length >= 4 && [...secrets].some((s) => s.startsWith(value))) return REDACTED;
    return maskText(value);
  };
  const maskNode = (node) => {
    node.name = maskText(node.name);
    node.state.value = maskValue(node.state.value);
  };

  /** Called before the adapter acts: if the re-snapshot then fails, no old ref can resolve and act a second time. */
  function dropSnapshot() {
    state.hasSnapshot = false;
    state.roots = [];
    state.flat = [];
    state.byRef = new Map();
  }

  /** The page address without query, fragment or user info (SPEC 5.2). */
  function publicUrl(url) {
    if (typeof url !== 'string') return url;
    try {
      const parsed = new URL(url);
      if (parsed.origin !== 'null') return maskText(parsed.origin + parsed.pathname);
    } catch { /* not a full URL */ }
    return maskText(url.split(/[?#]/)[0]);
  }

  const snapshotPayload = () => ({
    generation: state.generation,
    url: publicUrl(state.url),
    title: maskText(state.title),
    count: state.flat.length,
    truncated: state.truncated,
    nodes: state.flat.map((n) => ({
      ref: n.ref,
      role: n.role,
      name: n.name,
      state: n.state,
      actions: n.actions,
      depth: n.depth,
    })),
  });

  async function callAdapter(fn) {
    try {
      return await fn();
    } catch {
      // Adapter messages are never forwarded: they could echo a filled value or a secret.
      throw new WkwebError('ERR_ADAPTER', 'adapter_error');
    }
  }

  async function checkGate(payload) {
    if (typeof gate !== 'function') {
      throw new WkwebError('ERR_GATE_DENIED', 'gate_missing');
    }
    let verdict;
    try {
      verdict = await gate(payload);
    } catch {
      throw new WkwebError('ERR_GATE_DENIED', 'gate_error');
    }
    const allow = verdict === true || (verdict && verdict.allow === true);
    if (allow) return;
    const code = verdict && typeof verdict.code === 'string' && GATE_CODE_RE.test(verdict.code)
      ? verdict.code
      : 'ERR_GATE_DENIED';
    const message = verdict && typeof verdict.message === 'string'
      ? verdict.message.slice(0, 120)
      : 'gate_denied';
    throw new WkwebError(code, message);
  }

  function adapterContext(op) {
    return Object.freeze({ session, op, generation: state.generation });
  }

  async function refreshSnapshot({ urlFallback, op }) {
    if (typeof adapter.snapshot !== 'function') {
      throw new WkwebError('ERR_ADAPTER', 'adapter_capability_unavailable');
    }
    const ctx = adapterContext(op);
    const snap = await callAdapter(() => adapter.snapshot(ctx));
    if (!isPlainObject(snap)) throw new WkwebError('ERR_ADAPTER', 'adapter_bad_snapshot');
    const rawNodes = snap.nodes ?? snap.tree ?? snap.roots ?? [];
    const nextGen = state.generation + 1;
    let projected;
    if (adapter.kind === 'cdp') projected = projectCdpAxTree(rawNodes, { generation: nextGen, maxNodes });
    else if (adapter.kind === 'android') projected = projectAndroidTree(rawNodes, { generation: nextGen, maxNodes });
    else if (adapter.kind === 'canonical') projected = projectCanonicalTree(rawNodes, { generation: nextGen, maxNodes });
    else throw new WkwebError('ERR_ADAPTER', 'adapter_kind_invalid');

    projected.flat.forEach(maskNode);
    state.generation = nextGen;
    state.url = typeof snap.url === 'string' ? snap.url : (urlFallback ?? state.url);
    state.title = typeof snap.title === 'string' ? snap.title : state.title;
    state.roots = projected.roots;
    state.flat = projected.flat;
    state.byRef = projected.byRef;
    state.truncated = projected.truncated;
    state.hasSnapshot = true;
    return snapshotPayload();
  }

  function resolveNode(ref) {
    if (!state.hasSnapshot) throw new WkwebError('ERR_NO_SNAPSHOT', 'no_snapshot');
    const m = REF_RE.exec(ref);
    if (!m) throw new WkwebError('ERR_UNKNOWN_REF', 'unknown_ref');
    const generation = Number(m[2]);
    if (generation !== state.generation) throw new WkwebError('ERR_STALE_REF', 'stale_ref');
    const node = state.byRef.get(ref);
    if (!node) throw new WkwebError('ERR_UNKNOWN_REF', 'unknown_ref');
    return node;
  }

  async function resolveVaultSecret(handle) {
    let value;
    try {
      if (typeof vault === 'function') value = await vault(handle);
      else if (vault instanceof Map && vault.has(handle)) value = vault.get(handle);
      else if (vault && typeof vault.get === 'function') value = await vault.get(handle);
      else if (vault && typeof vault.resolve === 'function') value = await vault.resolve(handle);
      else if (isPlainObject(vault) && Object.prototype.hasOwnProperty.call(vault, handle)) value = vault[handle];
    } catch {
      throw new WkwebError('ERR_VAULT_UNAVAILABLE', 'vault_denied');
    }
    if (typeof value !== 'string' || value.length === 0) {
      throw new WkwebError('ERR_VAULT_UNAVAILABLE', 'vault_unavailable');
    }
    if (Buffer.byteLength(value, 'utf8') > MAX_VALUE_BYTES) {
      throw new WkwebError('ERR_LIMIT', 'value_too_long');
    }
    return value;
  }

  async function doOpen(args, audit) {
    const { url, origin } = validateOpenUrl(args.url);
    audit.target = origin;
    await checkGate({ op: 'open', cap: PROTOCOL.CAP, url, target: origin, args: { url } });
    if (typeof adapter.open !== 'function') throw new WkwebError('ERR_ADAPTER', 'adapter_capability_unavailable');
    const ctx = adapterContext('open');
    dropSnapshot();
    await callAdapter(() => adapter.open(url, ctx));
    return refreshSnapshot({ urlFallback: url, op: 'open' });
  }

  async function doState(args, audit) {
    await checkGate({ op: 'state', cap: PROTOCOL.CAP, args: {} });
    return refreshSnapshot({ op: 'state' });
  }

  function parseFindArgs(args) {
    const out = { includeHidden: false, caseSensitive: false, limit: DEFAULT_FIND_LIMIT };
    for (const key of ['role', 'name', 'text', 'regex']) {
      if (args[key] !== undefined) {
        if (typeof args[key] !== 'string') throw new WkwebError('ERR_ARGS', `invalid_${key}`);
        if (args[key].length > MAX_REGEX_CHARS * 4) throw new WkwebError('ERR_LIMIT', `${key}_too_long`);
      }
    }
    if (args.includeHidden !== undefined) {
      if (typeof args.includeHidden !== 'boolean') throw new WkwebError('ERR_ARGS', 'invalid_includeHidden');
      out.includeHidden = args.includeHidden;
    }
    if (args.caseSensitive !== undefined) {
      if (typeof args.caseSensitive !== 'boolean') throw new WkwebError('ERR_ARGS', 'invalid_caseSensitive');
      out.caseSensitive = args.caseSensitive;
    }
    if (args.limit !== undefined) {
      if (!Number.isInteger(args.limit) || args.limit < 1 || args.limit > MAX_FIND_LIMIT) {
        throw new WkwebError('ERR_ARGS', 'invalid_limit');
      }
      out.limit = args.limit;
    }
    if (args.role !== undefined) out.role = canonicalRole(args.role);
    if (args.name !== undefined) out.name = args.name;
    if (args.text !== undefined) out.text = args.text;
    if (args.regex !== undefined) {
      if (args.regex.length === 0 || args.regex.length > MAX_REGEX_CHARS) {
        throw new WkwebError('ERR_ARGS', 'invalid_regex');
      }
      try {
        out.regex = new RegExp(args.regex, out.caseSensitive ? '' : 'i');
      } catch {
        throw new WkwebError('ERR_ARGS', 'invalid_regex');
      }
    }
    return out;
  }

  async function doFind(args) {
    const q = parseFindArgs(args);
    await checkGate({
      op: 'find',
      cap: PROTOCOL.CAP,
      args: {
        role: q.role ?? null,
        name: q.name ?? null,
        text: q.text ?? null,
        regex: args.regex ?? null,
        limit: q.limit,
      },
    });
    if (!state.hasSnapshot) throw new WkwebError('ERR_NO_SNAPSHOT', 'no_snapshot');

    const lower = (s) => (q.caseSensitive ? s : s.toLowerCase());
    const nq = q.name !== undefined ? lower(q.name) : null;
    const tq = q.text !== undefined ? lower(q.text) : null;

    const matched = [];
    for (const node of state.flat) {
      if (!q.includeHidden && node.state.hidden) continue;
      if (q.role !== undefined && node.role !== q.role) continue;
      const name = lower(node.name ?? '');
      if (nq !== null && !name.includes(nq)) continue;
      const hayValue = node.state.sensitive ? '' : lower(node.state.value ?? '');
      if (tq !== null && !name.includes(tq) && !hayValue.includes(tq)) continue;
      if (q.regex && !q.regex.test(node.name ?? '') && !q.regex.test(node.state.sensitive ? '' : (node.state.value ?? ''))) continue;
      matched.push(flatNode(node));
    }
    const total = matched.length;
    const matches = matched.slice(0, q.limit);
    return { generation: state.generation, total, count: matches.length, matches };
  }

  async function doClick(args, audit) {
    if (typeof args.ref !== 'string' || args.ref.length === 0) throw new WkwebError('ERR_ARGS', 'ref_required');
    audit.ref = args.ref;
    const node = resolveNode(args.ref);
    if (!node.actions.includes('click')) throw new WkwebError('ERR_ACTION_NOT_ALLOWED', 'click_not_allowed');
    await checkGate({ op: 'click', cap: PROTOCOL.CAP, ref: args.ref, node: flatNode(node), args: { ref: args.ref } });
    if (typeof adapter.click !== 'function') throw new WkwebError('ERR_ADAPTER', 'adapter_capability_unavailable');
    const ctx = adapterContext('click');
    dropSnapshot();
    await callAdapter(() => adapter.click(flatNode(node), ctx));
    const snap = await refreshSnapshot({ op: 'click' });
    return { clicked: true, ref: args.ref, ...snap };
  }

  async function doFill(args, audit) {
    if (typeof args.ref !== 'string' || args.ref.length === 0) throw new WkwebError('ERR_ARGS', 'ref_required');
    audit.ref = args.ref;
    const hasValue = args.value !== undefined;
    const hasVault = args.vault !== undefined;
    if (hasValue && typeof args.value !== 'string') throw new WkwebError('ERR_ARGS', 'invalid_value');
    if (hasVault && (typeof args.vault !== 'string' || !VAULT_HANDLE_RE.test(args.vault))) {
      throw new WkwebError('ERR_ARGS', 'invalid_vault_handle');
    }
    if (hasValue === hasVault) throw new WkwebError('ERR_ARGS', 'value_or_vault_required');
    if (hasValue) {
      if (Buffer.byteLength(args.value, 'utf8') > MAX_VALUE_BYTES) throw new WkwebError('ERR_LIMIT', 'value_too_long');
      audit.value_bytes = Buffer.byteLength(args.value, 'utf8');
    }

    const node = resolveNode(args.ref);
    if (!node.actions.includes('fill')) throw new WkwebError('ERR_ACTION_NOT_ALLOWED', 'fill_not_allowed');
    if (node.state.sensitive && hasValue) {
      throw new WkwebError('ERR_SECRET_FORBIDDEN', 'sensitive_value_requires_vault');
    }

    await checkGate({
      op: 'fill',
      cap: PROTOCOL.CAP,
      ref: args.ref,
      node: flatNode(node),
      vault: hasVault ? args.vault : null,
      value_bytes: hasValue ? audit.value_bytes : null,
      args: hasVault ? { ref: args.ref, vault: args.vault } : { ref: args.ref, value_bytes: audit.value_bytes },
    });
    if (typeof adapter.fill !== 'function') throw new WkwebError('ERR_ADAPTER', 'adapter_capability_unavailable');

    let value;
    if (hasVault) {
      audit.secret = true;
      value = await resolveVaultSecret(args.vault);
      secrets.add(value);
      audit.value_bytes = Buffer.byteLength(value, 'utf8');
    } else {
      value = args.value;
    }

    const ctx = adapterContext('fill');
    dropSnapshot();
    await callAdapter(() => adapter.fill(flatNode(node), value, ctx));
    const snap = await refreshSnapshot({ op: 'fill' });
    return { filled: true, ref: args.ref, via: hasVault ? 'vault' : 'value', ...snap };
  }

  async function executeOp(op, args, audit) {
    switch (op) {
      case 'open': return doOpen(args, audit);
      case 'state': return doState(args, audit);
      case 'find': return doFind(args);
      case 'click': return doClick(args, audit);
      case 'fill': return doFill(args, audit);
      default: throw new WkwebError('ERR_UNSUPPORTED_CAP', 'unknown_operation', { scope: 'op' });
    }
  }

  async function dispatch(input) {
    const started = performance.now();
    const audit = {
      op: null, v: null, id: null, ref: null, arg_keys: [],
      value_bytes: null, secret: false, target: null,
    };
    let id = null;
    let result = null;
    let err = null;

    try {
      let frame = input;
      if (typeof input === 'string') {
        try {
          frame = JSON.parse(input);
        } catch {
          throw new WkwebError('ERR_PARSE', 'parse_error');
        }
      }
      if (!isPlainObject(frame)) throw new WkwebError('ERR_FRAME', 'frame_not_object');
      if (!validId(frame.id)) throw new WkwebError('ERR_FRAME', 'invalid_id');
      id = frame.id;
      audit.id = id;
      if (Number.isInteger(frame.v)) audit.v = frame.v;
      if (!Number.isInteger(frame.v) || frame.v < 1) throw new WkwebError('ERR_FRAME', 'invalid_version');
      if (frame.v !== PROTOCOL.VERSION) {
        throw new WkwebError('ERR_VERSION', 'unsupported_version', { supported_versions: [PROTOCOL.VERSION] });
      }
      if (typeof frame.cap !== 'string' || !NAME_RE.test(frame.cap)) throw new WkwebError('ERR_FRAME', 'invalid_cap');
      if (frame.cap !== PROTOCOL.CAP && frame.cap !== PROTOCOL.CAP_ALIAS) {
        throw new WkwebError('ERR_UNSUPPORTED_CAP', 'unknown_capability', { scope: 'cap' });
      }
      if (typeof frame.op !== 'string' || !NAME_RE.test(frame.op)) throw new WkwebError('ERR_FRAME', 'invalid_op');
      audit.op = frame.op;
      if (!VERBS.includes(frame.op)) {
        throw new WkwebError('ERR_UNSUPPORTED_CAP', 'unknown_operation', { scope: 'op' });
      }
      const args = frame.args === undefined ? {} : frame.args;
      if (!isPlainObject(args)) throw new WkwebError('ERR_FRAME', 'args_not_object');
      audit.arg_keys = Object.keys(args).sort();

      result = await executeOp(frame.op, args, audit);
    } catch (e) {
      if (e instanceof WkwebError) err = e.toErr();
      else err = { code: ERR_CODES.ERR_INTERNAL, message: 'internal_error' };
    }

    const ok = err === null;
    const response = { v: PROTOCOL.VERSION, id, ok, result: ok ? result : null, err };
    const bytes = ok ? Buffer.byteLength(JSON.stringify(result), 'utf8') : 0;
    const entry = {
      seq: ++seq,
      ts: new Date().toISOString(),
      session,
      v: audit.v,
      id: audit.id,
      op: audit.op,
      decision: ok ? 'allow' : 'deny',
      err: err ? err.code : null,
      ref: audit.ref,
      arg_keys: audit.arg_keys,
      value_bytes: audit.value_bytes,
      secret: audit.secret,
      target: audit.target,
      bytes,
      ms: Math.round((performance.now() - started) * 1000) / 1000,
    };
    try {
      auditSink(entry);
    } catch {
      /* an audit sink failure never changes the response */
    }
    return response;
  }

  async function handleLine(line) {
    return JSON.stringify(await dispatch(line));
  }

  return {
    dispatch,
    handleLine,
    get generation() { return state.generation; },
    get snapshot() { return snapshotPayload(); },
  };
}
