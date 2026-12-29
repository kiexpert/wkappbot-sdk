#!/usr/bin/env node
// ui.render/v1 — declarative UI slot schema validator + preview renderers + slot patch.
// Zero external dependencies (Node 24+ / plain ES modules).
//
// The APK host (Kotlin Compose) stays FIXED. A guest JSON document replaces text, badges,
// cards and action buttons without an APK reinstall: reinstall 0.
// This prototype only validates / previews / patches documents; it does not render on device.

export const SCHEMA_ID = 'ui.render/v1';

/** Fixed slot vocabulary for v1 — no new slot type without a version bump. */
export const SLOT_TYPES = Object.freeze(['hint', 'badge_row', 'card', 'action_button']);

/** The only color surface: 5 semantic tone tokens. Raw hex / rgb() / CSS color is rejected. */
export const TONES = Object.freeze(['neutral', 'info', 'ok', 'warn', 'danger']);

/** Host action allowlist. An unknown action id is rejected (or clamped to noop with an option). */
export const ACTIONS = Object.freeze([
  'wkhush.send',
  'wkhush.stop',
  'wkhush.clear',
  'wkhush.copy',
  'wkhush.records',
  'wkhush.keyboard',
  'wkhush.review',
  'nav.back',
  'nav.home',
  'noop',
]);

export const LIMITS = Object.freeze({
  maxSlots: 64,
  maxBadges: 8,
  maxActions: 8,
  maxOps: 32,
  maxIdChars: 64,
  maxScreenChars: 48,
  maxRevision: 1000000000,
  text: Object.freeze({
    docTitle: Object.freeze({ min: 1, max: 40 }),
    hint: Object.freeze({ min: 1, max: 160 }),
    badge: Object.freeze({ min: 1, max: 48 }),
    cardTitle: Object.freeze({ min: 1, max: 80 }),
    cardBody: Object.freeze({ min: 1, max: 320, maxLines: 4 }),
    cardFooter: Object.freeze({ min: 1, max: 80 }),
    actionLabel: Object.freeze({ min: 1, max: 24 }),
  }),
  maxChars: 1024,
  maxTokens: 256,
  maxBytes: 8192,
});

const ID_RE = /^[a-z][a-z0-9]*([._-][a-z0-9]+)*$/;
const SCREEN_RE = /^[a-z][a-z0-9_]*$/;
const HTML_RE = /[<>]/;
const DANGEROUS_RE = /(?:javascript\s*:|vbscript\s*:|data\s*:\s*text\/html|\bon[a-z]{2,}\s*=)/i;
// Invisible characters stripped before the dangerous_text probe (zero-width, soft hyphen,
// Arabic letter mark, bidi controls, BOM).
const INVISIBLE_RE = /[\u00ad\u061c\u200b-\u200f\u202a-\u202e\u2060\u2066-\u2069\ufeff]/g;
/** Maximum number of unknown fields a document/patch may carry (forward-compatible ignore cap). */
export const MAX_UNKNOWN_KEYS = 32;

function isPlainObject(v) {
  return v !== null && typeof v === 'object' && !Array.isArray(v);
}

function pushErr(errors, code, path, message) {
  if (errors.some((e) => e.code === code && e.path === path)) return;
  errors.push({ code, path, message });
}

// O(1) warning de-duplication: a Set per warnings array (instead of warnings.some() O(N) per key).
const warnSeen = new WeakMap();
function pushWarn(warnings, code, path, message) {
  let seen = warnSeen.get(warnings);
  if (!seen) {
    seen = new Set();
    warnSeen.set(warnings, seen);
  }
  const key = `${code}\u0000${path}`;
  if (seen.has(key)) return;
  seen.add(key);
  warnings.push({ code, path, message });
}

function checkUnknown(obj, allowed, path, warnings, state, errors) {
  for (const key of Object.keys(obj)) {
    if (allowed.includes(key)) continue;
    if (state) {
      if (state.overflow) return;
      if (state.unknownCount >= MAX_UNKNOWN_KEYS) {
        state.overflow = true;
        if (errors) pushErr(errors, 'too_many_unknown_fields', '$', `more than ${MAX_UNKNOWN_KEYS} unknown fields`);
        return;
      }
      state.unknownCount += 1;
    }
    const p = path ? `${path}.${key}` : key;
    pushWarn(warnings, 'unknown_field', p, `unknown field '${key}' ignored (v1 forward-compatible)`);
  }
}

/** Count Unicode code points (an emoji such as 🤫 is 1, not 2 UTF-16 units). */
function cpLen(s) {
  return [...s].length;
}

function checkText(value, path, limit, opts, errors) {
  if (typeof value !== 'string') {
    pushErr(errors, 'bad_type', path, 'must be a string');
    return null;
  }
  const cps = [...value];
  if (cps.length < limit.min) pushErr(errors, 'too_short', path, `length ${cps.length} < min ${limit.min}`);
  if (cps.length > limit.max) pushErr(errors, 'too_long', path, `length ${cps.length} > max ${limit.max}`);

  if (HTML_RE.test(value)) pushErr(errors, 'html_char', path, 'must not contain < or >');
  // Normalize whitespace / line breaks / invisible characters before the dangerous pattern check
  // so split keywords (java\u200bscript:, java\nscript:, data:text/\nhtml) are still caught.
  const noInvisible = value.replace(INVISIBLE_RE, '');
  const probes = [
    value,
    noInvisible,
    noInvisible.replace(/\s+/gu, ''),
    noInvisible.replace(/\s+/gu, ' '),
  ];
  if (probes.some((p) => DANGEROUS_RE.test(p))) {
    pushErr(errors, 'dangerous_text', path, 'must not contain script / URL / event-handler text');
  }

  const allowNewlines = opts && opts.allowNewlines === true;
  const maxLines = opts && opts.maxLines !== undefined ? opts.maxLines : 1;
  let control = false;
  let bidi = false;
  let loneSurrogate = false;
  let lines = 1;
  for (const ch of cps) {
    const c = ch.codePointAt(0);
    if (c === 0x0a) {
      if (allowNewlines) {
        lines += 1;
        continue;
      }
      control = true;
      continue;
    }
    // A valid surrogate pair iterates as one code point > 0xFFFF; a lone one stays in D800..DFFF.
    if (c >= 0xd800 && c <= 0xdfff) {
      loneSurrogate = true;
      continue;
    }
    if (c < 0x20 || c === 0x7f || (c >= 0x80 && c <= 0x9f) || c === 0x2028 || c === 0x2029) control = true;
    else if (
      (c >= 0x202a && c <= 0x202e) ||
      (c >= 0x2066 && c <= 0x2069) ||
      c === 0x200e ||
      c === 0x200f ||
      c === 0xfeff ||
      (c >= 0x200b && c <= 0x200d) ||
      c === 0x2060 ||
      c === 0x00ad ||
      c === 0x061c
    ) bidi = true;
  }
  if (control) pushErr(errors, 'control_char', path, 'control characters are rejected');
  if (bidi) pushErr(errors, 'bidi_char', path, 'bidi / zero-width override characters are rejected');
  if (loneSurrogate) pushErr(errors, 'lone_surrogate', path, 'lone UTF-16 surrogates are rejected');
  if (lines > maxLines) pushErr(errors, 'too_many_lines', path, `${lines} lines > max ${maxLines}`);
  return value;
}

function checkTone(value, path, errors) {
  if (value === undefined) return 'neutral';
  if (typeof value !== 'string' || !TONES.includes(value)) {
    pushErr(errors, 'bad_color', path, `tone must be one of ${TONES.join('|')} (raw color / CSS is rejected)`);
    return 'neutral';
  }
  return value;
}

function checkId(value, path, errors) {
  if (typeof value !== 'string' || value.length < 1 || value.length > LIMITS.maxIdChars || !ID_RE.test(value)) {
    pushErr(errors, 'bad_id', path, `id must match ${ID_RE} (1..${LIMITS.maxIdChars} chars)`);
    return typeof value === 'string' ? value : '';
  }
  return value;
}

function normalizeSlot(slot, base, warnings, errors, clampUnknownAction, state) {
  if (!isPlainObject(slot)) {
    pushErr(errors, 'bad_type', base, 'slot must be an object');
    return null;
  }
  const id = checkId(slot.id, `${base}.id`, errors);
  const type = slot.type;
  if (typeof type !== 'string' || !SLOT_TYPES.includes(type)) {
    pushErr(errors, 'unknown_type', `${base}.type`, `type must be one of ${SLOT_TYPES.join('|')}`);
    return null;
  }

  if (type === 'hint') {
    checkUnknown(slot, ['id', 'type', 'text', 'tone'], base, warnings, state, errors);
    const text = checkText(slot.text, `${base}.text`, LIMITS.text.hint, {}, errors);
    const tone = checkTone(slot.tone, `${base}.tone`, errors);
    return { id, type, text, tone };
  }

  if (type === 'badge_row') {
    checkUnknown(slot, ['id', 'type', 'badges'], base, warnings, state, errors);
    const raw = slot.badges;
    const badges = [];
    if (!Array.isArray(raw)) {
      pushErr(errors, 'bad_type', `${base}.badges`, 'badges must be an array');
    } else {
      if (raw.length < 1) pushErr(errors, 'too_short', `${base}.badges`, 'needs at least 1 badge');
      if (raw.length > LIMITS.maxBadges) pushErr(errors, 'too_many', `${base}.badges`, `max ${LIMITS.maxBadges} badges`);
      raw.slice(0, LIMITS.maxBadges).forEach((b, i) => {
        const bp = `${base}.badges[${i}]`;
        if (!isPlainObject(b)) {
          pushErr(errors, 'bad_type', bp, 'badge must be an object');
          return;
        }
        checkUnknown(b, ['text', 'tone'], bp, warnings, state, errors);
        const text = checkText(b.text, `${bp}.text`, LIMITS.text.badge, {}, errors);
        const tone = checkTone(b.tone, `${bp}.tone`, errors);
        badges.push({ text, tone });
      });
    }
    return { id, type, badges };
  }

  if (type === 'card') {
    checkUnknown(slot, ['id', 'type', 'title', 'body', 'footer', 'tone', 'maxLines'], base, warnings, state, errors);
    let maxLines = LIMITS.text.cardBody.maxLines;
    let maxLinesValid = false;
    if (slot.maxLines !== undefined) {
      if (!Number.isInteger(slot.maxLines) || slot.maxLines < 1 || slot.maxLines > 6) {
        pushErr(errors, 'bad_int', `${base}.maxLines`, 'maxLines must be an integer 1..6');
      } else {
        maxLines = slot.maxLines;
        maxLinesValid = true;
      }
    }
    const title = slot.title !== undefined
      ? checkText(slot.title, `${base}.title`, LIMITS.text.cardTitle, {}, errors)
      : undefined;
    const body = slot.body !== undefined
      ? checkText(slot.body, `${base}.body`, LIMITS.text.cardBody, { allowNewlines: true, maxLines }, errors)
      : undefined;
    const footer = slot.footer !== undefined
      ? checkText(slot.footer, `${base}.footer`, LIMITS.text.cardFooter, {}, errors)
      : undefined;
    const tone = checkTone(slot.tone, `${base}.tone`, errors);
    if (title === undefined && body === undefined) {
      pushErr(errors, 'missing_field', base, 'card needs title or body');
    }
    const out = { id, type };
    if (title !== undefined) out.title = title;
    if (body !== undefined) out.body = body;
    if (footer !== undefined) out.footer = footer;
    out.tone = tone;
    if (maxLinesValid) out.maxLines = slot.maxLines;
    return out;
  }

  // action_button
  checkUnknown(slot, ['id', 'type', 'label', 'action', 'enabled', 'tone'], base, warnings, state, errors);
  const label = checkText(slot.label, `${base}.label`, LIMITS.text.actionLabel, {}, errors);
  let action = slot.action;
  let clamped = false;
  if (typeof action !== 'string' || action.length === 0) {
    pushErr(errors, 'missing_field', `${base}.action`, 'action is required');
    action = 'noop';
  } else if (!ACTIONS.includes(action)) {
    if (clampUnknownAction) {
      pushWarn(warnings, 'unknown_action_clamped', `${base}.action`, `unknown action '${action}' clamped to 'noop' (disabled)`);
      action = 'noop';
      clamped = true;
    } else {
      pushErr(errors, 'unknown_action', `${base}.action`, `action must be in the allowlist (${ACTIONS.join('|')})`);
    }
  }
  let enabled = true;
  if (slot.enabled !== undefined) {
    if (typeof slot.enabled !== 'boolean') pushErr(errors, 'bad_type', `${base}.enabled`, 'enabled must be a boolean');
    else enabled = slot.enabled;
  }
  if (clamped) enabled = false;
  const tone = checkTone(slot.tone, `${base}.tone`, errors);
  return { id, type, label, action, enabled, tone };
}

function computeStats(doc) {
  let chars = 0;
  let tokens = 0;
  const add = (s) => {
    if (typeof s !== 'string') return;
    chars += cpLen(s);
    tokens += s.split(/\s+/u).filter(Boolean).length;
  };
  add(doc.title);
  for (const s of doc.slots) {
    if (s.type === 'hint') add(s.text);
    else if (s.type === 'badge_row') for (const b of s.badges) add(b.text);
    else if (s.type === 'card') {
      add(s.title);
      add(s.body);
      add(s.footer);
    } else if (s.type === 'action_button') add(s.label);
  }
  const bytes = new TextEncoder().encode(JSON.stringify(doc)).length;
  return { slots: doc.slots.length, chars, tokens, bytes };
}

function checkBudget(stats, errors) {
  if (stats.chars > LIMITS.maxChars) pushErr(errors, 'too_many_chars', '$', `total chars ${stats.chars} > ${LIMITS.maxChars}`);
  if (stats.tokens > LIMITS.maxTokens) pushErr(errors, 'too_many_tokens', '$', `total tokens ${stats.tokens} > ${LIMITS.maxTokens}`);
  if (stats.bytes > LIMITS.maxBytes) pushErr(errors, 'too_many_bytes', '$', `canonical JSON ${stats.bytes} B > ${LIMITS.maxBytes} B`);
}

/**
 * Validate an `ui.render/v1` document.
 *
 * @param {unknown} doc
 * @param {{clampUnknownAction?: boolean}} [options] clamp an unknown action id to `noop`
 *   (disabled, warning `unknown_action_clamped`) instead of rejecting it.
 * @returns {{ok: boolean, errors: Array<{code:string,path:string,message:string}>,
 *            warnings: Array<{code:string,path:string,message:string}>,
 *            doc: object|null, stats: {slots:number,chars:number,tokens:number,bytes:number}}}
 *   `doc` is the normalized document (unknown fields stripped) when ok, otherwise null.
 */
export function validateSlot(doc, options = {}) {
  const errors = [];
  const warnings = [];
  const unknownState = { unknownCount: 0, overflow: false };
  const clampUnknownAction = options.clampUnknownAction === true;
  if (!isPlainObject(doc)) {
    pushErr(errors, 'bad_type', '$', 'document must be a JSON object');
    return { ok: false, errors, warnings, doc: null, stats: { slots: 0, chars: 0, tokens: 0, bytes: 0 } };
  }

  checkUnknown(doc, ['schema', 'screen', 'title', 'revision', 'slots'], '', warnings, unknownState, errors);

  if (doc.schema !== SCHEMA_ID) pushErr(errors, 'bad_schema', '$.schema', `schema must be "${SCHEMA_ID}"`);

  let screen = '';
  if (
    typeof doc.screen !== 'string' ||
    doc.screen.length < 1 ||
    doc.screen.length > LIMITS.maxScreenChars ||
    !SCREEN_RE.test(doc.screen)
  ) {
    pushErr(errors, 'bad_screen', '$.screen', `screen must match ${SCREEN_RE} (1..${LIMITS.maxScreenChars} chars)`);
    screen = typeof doc.screen === 'string' ? doc.screen : '';
  } else {
    screen = doc.screen;
  }

  let title;
  if (doc.title !== undefined) title = checkText(doc.title, '$.title', LIMITS.text.docTitle, {}, errors);

  let revision = 0;
  if (doc.revision !== undefined) {
    if (!Number.isInteger(doc.revision) || doc.revision < 0 || doc.revision > LIMITS.maxRevision) {
      pushErr(errors, 'bad_revision', '$.revision', `revision must be an integer 0..${LIMITS.maxRevision}`);
    } else {
      revision = doc.revision;
    }
  }

  const slots = [];
  const seen = new Set();
  let actionCount = 0;
  if (!Array.isArray(doc.slots)) {
    pushErr(errors, 'bad_type', '$.slots', 'slots must be an array');
  } else {
    if (doc.slots.length > LIMITS.maxSlots) {
      pushErr(errors, 'too_many_slots', '$.slots', `max ${LIMITS.maxSlots} slots`);
    }
    doc.slots.slice(0, LIMITS.maxSlots).forEach((raw, i) => {
      const base = `$.slots[${i}]`;
      const slot = normalizeSlot(raw, base, warnings, errors, clampUnknownAction, unknownState);
      if (!slot) return;
      if (seen.has(slot.id)) pushErr(errors, 'duplicate_id', `${base}.id`, `duplicate slot id '${slot.id}'`);
      seen.add(slot.id);
      if (slot.type === 'action_button') actionCount += 1;
      slots.push(slot);
    });
    if (actionCount > LIMITS.maxActions) {
      pushErr(errors, 'too_many_actions', '$.slots', `max ${LIMITS.maxActions} action_button slots`);
    }
  }

  const normalized = { schema: SCHEMA_ID, screen };
  if (title !== undefined) normalized.title = title;
  normalized.revision = revision;
  normalized.slots = slots;

  const stats = computeStats(normalized);
  checkBudget(stats, errors);
  const ok = errors.length === 0;
  return { ok, errors, warnings, doc: ok ? normalized : null, stats };
}

function invalidError(errors) {
  const e = new Error(`ui.render/v1 validation failed: ${errors.map((x) => `${x.code}@${x.path}`).join(', ')}`);
  e.code = 'ui_slot_invalid';
  e.errors = errors;
  return e;
}

const ANSI = Object.freeze({
  reset: '\x1b[0m',
  bold: '\x1b[1m',
  dim: '\x1b[2m',
  italic: '\x1b[3m',
});
const TONE_SGR = Object.freeze({
  neutral: '\x1b[37m',
  info: '\x1b[36m',
  ok: '\x1b[32m',
  warn: '\x1b[33m',
  danger: '\x1b[31m',
});

/**
 * Plain-text accessibility / log fallback. No ANSI escapes. Throws `ui_slot_invalid` on bad input.
 * Badge rows join with " · " so the line equals DictationStatusBadge.line() output.
 */
export function renderText(doc) {
  const v = validateSlot(doc);
  if (!v.ok) throw invalidError(v.errors);
  const d = v.doc;
  const out = [];
  out.push(`${d.title !== undefined ? `${d.title} · ` : ''}${d.screen} (rev ${d.revision})`);
  for (const s of d.slots) {
    if (s.type === 'hint') {
      out.push(`힌트: ${s.text}`);
    } else if (s.type === 'badge_row') {
      out.push(`배지: ${s.badges.map((b) => b.text).join(' · ')}`);
    } else if (s.type === 'card') {
      let line = '카드';
      if (s.title !== undefined) line += ` · ${s.title}`;
      if (s.body !== undefined) line += `: ${s.body.replace(/\n/g, ' / ')}`;
      if (s.footer !== undefined) line += s.body !== undefined ? ` — ${s.footer}` : `: ${s.footer}`;
      out.push(line);
    } else if (s.type === 'action_button') {
      out.push(`버튼: ${s.label} [${s.action}]${s.enabled ? '' : ' (사용 안 함)'}`);
    }
  }
  return out.join('\n');
}

/**
 * Terminal / CLI preview with ANSI SGR colors. `{color:false}` emits plain text.
 * Throws `ui_slot_invalid` on bad input. Never passes raw input text through unvalidated.
 */
export function renderAnsi(doc, options = {}) {
  const color = options.color !== false;
  const v = validateSlot(doc);
  if (!v.ok) throw invalidError(v.errors);
  const d = v.doc;
  const paint = (s, code) => (color ? `${code}${s}${ANSI.reset}` : s);
  const out = [];

  let head = d.title !== undefined
    ? `${paint(d.title, ANSI.bold)}${paint(` · ${d.screen}`, ANSI.dim)}`
    : paint(d.screen, ANSI.bold);
  head += ` ${paint(`(rev ${d.revision})`, ANSI.dim)}`;
  out.push(head);

  for (const s of d.slots) {
    if (s.type === 'hint') {
      const code = ANSI.italic + TONE_SGR[s.tone];
      out.push(`  ${paint('힌트', ANSI.dim)} ${paint(s.text, code)}`);
    } else if (s.type === 'badge_row') {
      const parts = s.badges.map((b) => paint(b.text, TONE_SGR[b.tone]));
      out.push(`  ${paint('●', ANSI.dim)} ${parts.join(paint(' · ', ANSI.dim))}`);
    } else if (s.type === 'card') {
      out.push(`  ${paint('┌', ANSI.dim)}${s.title !== undefined ? ` ${paint(s.title, ANSI.bold)}` : ''}`);
      if (s.body !== undefined) {
        for (const ln of s.body.split('\n')) out.push(`  ${paint('│', ANSI.dim)} ${ln}`);
      }
      out.push(`  ${paint('└', ANSI.dim)}${s.footer !== undefined ? ` ${s.footer}` : ''}`);
    } else if (s.type === 'action_button') {
      const label = `[ ${s.label} ]`;
      const button = s.enabled
        ? paint(label, ANSI.bold + TONE_SGR[s.tone])
        : paint(label, ANSI.dim);
      out.push(`  ${button} ${paint(s.action, ANSI.dim)}${s.enabled ? '' : paint(' (사용 안 함)', ANSI.dim)}`);
    }
  }
  return out.join('\n');
}

function sameJson(a, b) {
  return JSON.stringify(a) === JSON.stringify(b);
}

function rejected(errors, warnings) {
  return { ok: false, errors, warnings, doc: null, changed: [], revision: null };
}

/**
 * Apply a slot-ID patch to the previous validated document.
 *
 * Patch shape:
 *   { schema: 'ui.render/v1', screen: <same as prev>, revision: <prev.revision + 1 or more>,
 *     ops: [ {op:'replace', id, slot}, {op:'update', id, fields},
 *            {op:'insert', slot, after?|before?}, {op:'remove', id} ] }
 *
 * - Atomic: any invalid op rejects the whole patch (`ok:false`, `doc:null`).
 * - Slot-ID unit: untouched slot objects keep the exact same object reference (no full rebuild).
 * - Result: { ok, errors, warnings, doc, changed: string[], revision, stats }
 *
 * @param {object} prev validated (normalized) ui.render/v1 document
 * @param {object} patch
 */
export function applyPatch(prev, patch) {
  const errors = [];
  const warnings = [];
  const unknownState = { unknownCount: 0, overflow: false };

  // Accept a validateSlot() result or its `doc`.
  const prevDoc = isPlainObject(prev) && prev.doc !== undefined && prev.slots === undefined ? prev.doc : prev;
  const base = validateSlot(prevDoc);
  if (!base.ok) {
    pushErr(errors, 'invalid_prev', '$prev', `previous document is invalid (${base.errors.map((e) => e.code).join(', ')})`);
    return rejected(errors, warnings);
  }
  const pd = base.doc;

  if (!isPlainObject(patch)) {
    pushErr(errors, 'bad_type', '$', 'patch must be a JSON object');
    return rejected(errors, warnings);
  }
  checkUnknown(patch, ['schema', 'screen', 'revision', 'ops'], '', warnings, unknownState, errors);
  if (patch.schema !== SCHEMA_ID) pushErr(errors, 'bad_schema', '$.schema', `schema must be "${SCHEMA_ID}"`);
  if (patch.screen !== pd.screen) pushErr(errors, 'screen_mismatch', '$.screen', `patch screen must match '${pd.screen}'`);

  let nextRevision = pd.revision + 1;
  if (!Number.isInteger(patch.revision) || patch.revision < 0 || patch.revision > LIMITS.maxRevision) {
    pushErr(errors, 'bad_revision', '$.revision', `revision must be an integer 0..${LIMITS.maxRevision}`);
  } else if (patch.revision <= pd.revision) {
    pushErr(errors, 'stale_revision', '$.revision', `revision ${patch.revision} must be greater than ${pd.revision}`);
  } else {
    nextRevision = patch.revision;
  }

  if (!Array.isArray(patch.ops) || patch.ops.length === 0) {
    pushErr(errors, 'bad_type', '$.ops', 'ops must be a non-empty array');
  } else if (patch.ops.length > LIMITS.maxOps) {
    pushErr(errors, 'too_many_ops', '$.ops', `max ${LIMITS.maxOps} ops`);
  }
  if (errors.length) return rejected(errors, warnings);

  // Reuse the caller's own slot references for slots that validate to the same content.
  const slots = pd.slots.map((ns, i) => {
    const orig = Array.isArray(prevDoc.slots) ? prevDoc.slots[i] : undefined;
    return orig !== undefined && sameJson(orig, ns) ? orig : ns;
  });
  const seenIds = new Set(slots.map((s) => s.id));
  const changed = [];
  const markChanged = (id) => {
    if (!changed.includes(id)) changed.push(id);
  };

  for (let i = 0; i < patch.ops.length; i += 1) {
    const op = patch.ops[i];
    const basePath = `$.ops[${i}]`;
    if (!isPlainObject(op)) {
      pushErr(errors, 'bad_type', basePath, 'op must be an object');
      continue;
    }
    const kind = op.op;

    if (kind === 'replace') {
      checkUnknown(op, ['op', 'id', 'slot'], basePath, warnings, unknownState, errors);
      const idx = typeof op.id === 'string' ? slots.findIndex((s) => s.id === op.id) : -1;
      if (idx < 0) {
        pushErr(errors, 'missing_slot', `${basePath}.id`, `slot '${String(op.id)}' not found`);
        continue;
      }
      if (!isPlainObject(op.slot)) {
        pushErr(errors, 'bad_type', `${basePath}.slot`, 'slot must be an object');
        continue;
      }
      if (op.slot.id !== op.id) {
        pushErr(errors, 'id_mismatch', `${basePath}.slot.id`, `slot.id must equal '${op.id}'`);
        continue;
      }
      const before = errors.length;
      const normalized = normalizeSlot(op.slot, `${basePath}.slot`, warnings, errors, false, unknownState);
      if (errors.length > before || !normalized) continue;
      slots[idx] = normalized;
      markChanged(normalized.id);
    } else if (kind === 'update') {
      checkUnknown(op, ['op', 'id', 'fields'], basePath, warnings, unknownState, errors);
      const idx = typeof op.id === 'string' ? slots.findIndex((s) => s.id === op.id) : -1;
      if (idx < 0) {
        pushErr(errors, 'missing_slot', `${basePath}.id`, `slot '${String(op.id)}' not found`);
        continue;
      }
      if (!isPlainObject(op.fields)) {
        pushErr(errors, 'bad_type', `${basePath}.fields`, 'fields must be an object');
        continue;
      }
      const existing = slots[idx];
      if (op.fields.type !== undefined && op.fields.type !== existing.type) {
        pushErr(errors, 'type_change_forbidden', `${basePath}.fields.type`, 'update cannot change a slot type (use replace)');
        continue;
      }
      if (op.fields.id !== undefined && op.fields.id !== existing.id) {
        pushErr(errors, 'id_change_forbidden', `${basePath}.fields.id`, 'update cannot change a slot id');
        continue;
      }
      const merged = { ...existing, ...op.fields, id: existing.id, type: existing.type };
      const before = errors.length;
      const normalized = normalizeSlot(merged, `${basePath}.fields`, warnings, errors, false, unknownState);
      if (errors.length > before || !normalized) continue;
      slots[idx] = normalized;
      markChanged(normalized.id);
    } else if (kind === 'insert') {
      checkUnknown(op, ['op', 'slot', 'after', 'before'], basePath, warnings, unknownState, errors);
      if (!isPlainObject(op.slot)) {
        pushErr(errors, 'bad_type', `${basePath}.slot`, 'slot must be an object');
        continue;
      }
      const before = errors.length;
      const normalized = normalizeSlot(op.slot, `${basePath}.slot`, warnings, errors, false, unknownState);
      if (errors.length > before || !normalized) continue;
      if (seenIds.has(normalized.id)) {
        pushErr(errors, 'duplicate_id', `${basePath}.slot.id`, `duplicate slot id '${normalized.id}'`);
        continue;
      }
      if (op.after !== undefined && op.before !== undefined) {
        pushErr(errors, 'bad_patch', basePath, 'after and before are mutually exclusive');
        continue;
      }
      let at = slots.length;
      if (op.after !== undefined) {
        const ai = slots.findIndex((s) => s.id === op.after);
        if (ai < 0) {
          pushErr(errors, 'missing_slot', `${basePath}.after`, `slot '${String(op.after)}' not found`);
          continue;
        }
        at = ai + 1;
      } else if (op.before !== undefined) {
        const bi = slots.findIndex((s) => s.id === op.before);
        if (bi < 0) {
          pushErr(errors, 'missing_slot', `${basePath}.before`, `slot '${String(op.before)}' not found`);
          continue;
        }
        at = bi;
      }
      slots.splice(at, 0, normalized);
      seenIds.add(normalized.id);
      markChanged(normalized.id);
    } else if (kind === 'remove') {
      checkUnknown(op, ['op', 'id'], basePath, warnings, unknownState, errors);
      const idx = typeof op.id === 'string' ? slots.findIndex((s) => s.id === op.id) : -1;
      if (idx < 0) {
        pushErr(errors, 'missing_slot', `${basePath}.id`, `slot '${String(op.id)}' not found`);
        continue;
      }
      const [removed] = slots.splice(idx, 1);
      seenIds.delete(removed.id);
      markChanged(removed.id);
    } else {
      pushErr(errors, 'unknown_op', `${basePath}.op`, 'op must be replace|update|insert|remove');
    }
  }

  if (errors.length) return rejected(errors, warnings);

  if (slots.length > LIMITS.maxSlots) pushErr(errors, 'too_many_slots', '$.slots', `max ${LIMITS.maxSlots} slots`);
  const actionCount = slots.filter((s) => s.type === 'action_button').length;
  if (actionCount > LIMITS.maxActions) {
    pushErr(errors, 'too_many_actions', '$.slots', `max ${LIMITS.maxActions} action_button slots`);
  }
  if (errors.length) return rejected(errors, warnings);

  const candidate = { schema: SCHEMA_ID, screen: pd.screen };
  if (pd.title !== undefined) candidate.title = pd.title;
  candidate.revision = nextRevision;
  candidate.slots = slots;

  const stats = computeStats(candidate);
  checkBudget(stats, errors);
  if (errors.length) return rejected(errors, warnings);

  return { ok: true, errors: [], warnings, doc: candidate, changed, revision: nextRevision, stats };
}

export default {
  SCHEMA_ID,
  SLOT_TYPES,
  TONES,
  ACTIONS,
  LIMITS,
  MAX_UNKNOWN_KEYS,
  validateSlot,
  applyPatch,
  renderAnsi,
  renderText,
};
