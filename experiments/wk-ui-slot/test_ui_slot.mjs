#!/usr/bin/env node
// Contract tests for ui.render/v1 — zero dependencies, Node 24+.
// Run: node test_ui_slot.mjs

import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import {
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
} from './ui_slot.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const sample = JSON.parse(readFileSync(join(here, 'samples', 'wkhush_home.json'), 'utf8'));

let tests = 0;
let passed = 0;
let failed = 0;
let checks = 0;
let checksPassed = 0;
const failures = [];

function assert(cond, msg) {
  checks += 1;
  if (cond) {
    checksPassed += 1;
    return;
  }
  throw new Error(msg || 'assertion failed');
}

function eq(actual, expected, msg) {
  assert(Object.is(actual, expected), `${msg || 'eq'}: expected ${JSON.stringify(expected)} got ${JSON.stringify(actual)}`);
}

function deepEq(actual, expected, msg) {
  const a = JSON.stringify(actual);
  const b = JSON.stringify(expected);
  assert(a === b, `${msg || 'deepEq'}\n  expected ${b}\n  actual   ${a}`);
}

function hasError(result, code) {
  return result.ok === false && result.errors.some((e) => e.code === code);
}

function hasWarning(result, code) {
  return result.warnings.some((w) => w.code === code);
}

function test(name, fn) {
  tests += 1;
  try {
    fn();
    passed += 1;
    console.log(`PASS ${name}`);
  } catch (e) {
    failed += 1;
    failures.push({ name, error: e.message });
    console.log(`FAIL ${name} — ${e.message}`);
  }
}

function mkDoc(slots, extra = {}) {
  return { schema: 'ui.render/v1', screen: 'test_screen', title: '테스트', revision: 1, slots, ...extra };
}
const hint = (over = {}) => ({ id: 'a.hint', type: 'hint', text: '보낼 말을 입력하세요', ...over });
const badgeRow = (over = {}) => ({
  id: 'a.badges',
  type: 'badge_row',
  badges: [{ text: '트랙 1' }, { text: '큐 0ms' }],
  ...over,
});
const card = (over = {}) => ({
  id: 'a.card',
  type: 'card',
  title: '최근 확정 문장',
  body: '확정된 문장이 여기에 표시돼요',
  ...over,
});
const button = (over = {}) => ({ id: 'a.btn', type: 'action_button', label: '보내기', action: 'wkhush.send', ...over });

const sampleText = renderText(sample);
const sampleAnsi = renderAnsi(sample);
const sampleValid = validateSlot(sample);

// ---------------------------------------------------------------- sample & rendering

test('01 sample wkhush_home.json validates ok (0 errors)', () => {
  assert(sampleValid.ok === true, `sample invalid: ${JSON.stringify(sampleValid.errors)}`);
  eq(sampleValid.errors.length, 0);
  assert(sampleValid.doc !== null);
  eq(sampleValid.stats.slots, 6);
});

test('02 sample covers all four fixed slot types', () => {
  const types = new Set(sampleValid.doc.slots.map((s) => s.type));
  for (const t of SLOT_TYPES) assert(types.has(t), `missing slot type ${t}`);
  eq(types.size, SLOT_TYPES.length);
});

test('03 sample reuses real 속삭속기 strings and allowlisted actions', () => {
  assert(sampleText.includes('힌트: 보낼 말을 입력하세요 (속삭임도 돼요 🤫)'), 'hint text not exact');
  assert(sampleText.includes('카드 · 최근 확정 문장: 확정된 문장이 여기에 표시돼요'), 'card text not exact');
  assert(sampleText.includes('버튼: 보내기 [wkhush.send]'), 'send button missing');
  assert(sampleText.includes('버튼: 중지 [wkhush.stop]'), 'stop button missing');
  assert(sampleText.includes('버튼: 속삭속기 기록 보기 [wkhush.records]'), 'records button missing');
  for (const s of sampleValid.doc.slots) {
    if (s.type === 'action_button') assert(ACTIONS.includes(s.action), `action ${s.action} not allowlisted`);
  }
});

test('04 sample badge row equals DictationStatusBadge.line wording', () => {
  // Matches DictationStatusBadgeTest.kt: "트랙 1 · 큐 0ms · 드롭 0 · 무음 0 · RTF 1.40 · 교정 1.2s"
  assert(sampleText.includes('배지: 트랙 1 · 큐 0ms · 드롭 0 · 무음 0 · RTF 1.40 · 교정 1.2s'), sampleText);
});

test('05 sample budget stats stay within limits', () => {
  assert(sampleValid.stats.chars <= LIMITS.maxChars, `chars ${sampleValid.stats.chars}`);
  assert(sampleValid.stats.tokens <= LIMITS.maxTokens, `tokens ${sampleValid.stats.tokens}`);
  assert(sampleValid.stats.bytes <= LIMITS.maxBytes, `bytes ${sampleValid.stats.bytes}`);
});

test('06 renderText renders the 4 types as plain accessibility lines', () => {
  const text = renderText(mkDoc([hint(), badgeRow(), card(), button()]));
  const lines = text.split('\n');
  eq(lines[0], '테스트 · test_screen (rev 1)');
  assert(lines.includes('힌트: 보낼 말을 입력하세요'), text);
  assert(lines.includes('배지: 트랙 1 · 큐 0ms'), text);
  assert(lines.includes('카드 · 최근 확정 문장: 확정된 문장이 여기에 표시돼요'), text);
  assert(lines.includes('버튼: 보내기 [wkhush.send]'), text);
  assert(!text.includes('\x1b['), 'renderText must not contain ANSI escapes');
});

test('07 renderText joins card body lines with " / " and keeps footer', () => {
  const text = renderText(mkDoc([card({ body: '첫 줄\n둘째 줄', footer: '바닥글' })]));
  assert(text.includes('카드 · 최근 확정 문장: 첫 줄 / 둘째 줄 — 바닥글'), text);
});

test('08 renderText marks a disabled button', () => {
  const text = renderText(mkDoc([button({ enabled: false })]));
  assert(text.includes('버튼: 보내기 [wkhush.send] (사용 안 함)'), text);
});

test('09 renderAnsi emits ANSI colors by default and no ESC with color:false', () => {
  assert(sampleAnsi.includes('\x1b['), 'expected ANSI escape codes');
  const plain = renderAnsi(sample, { color: false });
  assert(!plain.includes('\x1b['), 'color:false must not contain ESC');
  assert(plain.includes('보낼 말을 입력하세요 (속삭임도 돼요 🤫)'), plain);
});

test('10 renderAnsi draws hint, badge chips, card box and buttons', () => {
  const ansi = renderAnsi(sample);
  const plain = ansi.replace(/\x1b\[[0-9;]*m/g, '');
  assert(plain.includes('속삭속기 · wkhush_home (rev 7)'), plain);
  assert(plain.includes('힌트 보낼 말을 입력하세요 (속삭임도 돼요 🤫)'), plain);
  assert(plain.includes('● 트랙 1 · 큐 0ms · 드롭 0 · 무음 0 · RTF 1.40 · 교정 1.2s'), plain);
  assert(plain.includes('┌ 최근 확정 문장'), `card box: ${plain}`);
  assert(plain.includes('│ 확정된 문장이 여기에 표시돼요'), plain);
  assert(plain.includes('└'), plain);
  assert(plain.includes('[ 보내기 ] wkhush.send'), plain);
  assert(ansi.includes('\x1b[1m'), 'bold title / button expected');
});

test('11 renderAnsi and renderText refuse an invalid document', () => {
  const bad = mkDoc([hint({ text: '<script>alert(1)</script>' })]);
  for (const fn of [renderAnsi, renderText]) {
    let caught = null;
    try {
      fn(bad);
    } catch (e) {
      caught = e;
    }
    assert(caught && caught.code === 'ui_slot_invalid', 'expected ui_slot_invalid throw');
    assert(Array.isArray(caught.errors) && caught.errors.length > 0, 'expected error list on throw');
  }
});

// ---------------------------------------------------------------- forward compatibility

test('12 unknown top-level field is ignored (warning, not error)', () => {
  const r = validateSlot(mkDoc([hint()], { futureV2: { anything: [1, 2, 3] } }));
  assert(r.ok === true, JSON.stringify(r.errors));
  eq(r.doc.futureV2, undefined);
  assert(hasWarning(r, 'unknown_field'), 'expected unknown_field warning');
});

test('13 unknown slot field is ignored and stripped from the normalized doc', () => {
  const r = validateSlot(mkDoc([hint({ icon: '🎙', onTap: 'evil()' })]));
  assert(r.ok === true, JSON.stringify(r.errors));
  eq(r.doc.slots[0].icon, undefined);
  eq(r.doc.slots[0].onTap, undefined);
});

test('14 unknown badge field is ignored and stripped', () => {
  const r = validateSlot(mkDoc([badgeRow({ badges: [{ text: '트랙 1', color: '#ff0000' }] })]));
  assert(r.ok === true, JSON.stringify(r.errors));
  eq(r.doc.slots[0].badges[0].color, undefined);
  eq(r.doc.slots[0].badges[0].tone, 'neutral');
});

test('15 unknown slot type is rejected (fixed 4 types only)', () => {
  const r = validateSlot(mkDoc([{ id: 'a.html', type: 'html', text: 'x' }]));
  assert(hasError(r, 'unknown_type'), JSON.stringify(r.errors));
  eq(r.doc, null);
});

test('16 wrong or missing schema is rejected', () => {
  assert(hasError(validateSlot({ ...mkDoc([hint()]), schema: 'ui.render/v2' }), 'bad_schema'));
  const noSchema = mkDoc([hint()]);
  delete noSchema.schema;
  assert(hasError(validateSlot(noSchema), 'bad_schema'));
});

// ---------------------------------------------------------------- structure / ids / lengths

test('17 duplicate slot ids are rejected', () => {
  const r = validateSlot(mkDoc([hint(), hint()]));
  assert(hasError(r, 'duplicate_id'), JSON.stringify(r.errors));
});

test('18 bad slot id characters are rejected', () => {
  for (const id of ['Hack/../x', 'a b', '', '1abc', 'a..b']) {
    const r = validateSlot(mkDoc([hint({ id })]));
    assert(hasError(r, 'bad_id'), `id ${JSON.stringify(id)} should be bad_id`);
  }
});

test('19 over-long hint is rejected (length counted in code points)', () => {
  const ok = validateSlot(mkDoc([hint({ text: '🤫'.repeat(LIMITS.text.hint.max) })]));
  assert(ok.ok === true, `160 emoji should fit code-point cap: ${JSON.stringify(ok.errors)}`);
  const r = validateSlot(mkDoc([hint({ text: '🤫'.repeat(LIMITS.text.hint.max + 1) })]));
  assert(hasError(r, 'too_long'), JSON.stringify(r.errors));
});

test('20 over-long badge item is rejected', () => {
  const ok = validateSlot(mkDoc([badgeRow({ badges: [{ text: '가'.repeat(LIMITS.text.badge.max) }] })]));
  assert(ok.ok === true);
  const r = validateSlot(mkDoc([badgeRow({ badges: [{ text: '가'.repeat(LIMITS.text.badge.max + 1) }] })]));
  assert(hasError(r, 'too_long'), JSON.stringify(r.errors));
});

test('21 too many badges in a row are rejected', () => {
  const badges = Array.from({ length: LIMITS.maxBadges + 1 }, (_, i) => ({ text: `배지 ${i}` }));
  const r = validateSlot(mkDoc([badgeRow({ badges })]));
  assert(hasError(r, 'too_many'), JSON.stringify(r.errors));
});

test('22 control characters are rejected', () => {
  for (const text of ['a\u0000b', '\u001b[31mred', 'tab\there', 'bell\u0007']) {
    const r = validateSlot(mkDoc([hint({ text })]));
    assert(hasError(r, 'control_char'), `text ${JSON.stringify(text)} should be control_char`);
  }
});

test('23 bidi override and zero-width override characters are rejected', () => {
  for (const text of ['abc\u202Edef', 'abc\u2066def', '\uFEFFabc', 'a\u2028b']) {
    const r = validateSlot(mkDoc([hint({ text })]));
    assert(
      hasError(r, 'bidi_char') || hasError(r, 'control_char'),
      `text ${JSON.stringify(text)} should be rejected`,
    );
  }
});

test('24 HTML / script / URL injection is rejected', () => {
  assert(hasError(validateSlot(mkDoc([hint({ text: '<script>alert(1)</script>' })])), 'html_char'), 'html_char');
  assert(hasError(validateSlot(mkDoc([hint({ text: 'javascript:alert(1)' })])), 'dangerous_text'), 'javascript:');
  assert(hasError(validateSlot(mkDoc([hint({ text: 'x onerror=evil' })])), 'dangerous_text'), 'event handler');
  assert(hasError(validateSlot(mkDoc([hint({ text: 'data:text/html,<b>x' })])), 'dangerous_text'), 'data: text/html');
});

test('25 card newlines are allowed up to maxLines and excess lines rejected', () => {
  const two = validateSlot(mkDoc([card({ body: '첫 줄\n둘째 줄' })]));
  assert(two.ok === true, JSON.stringify(two.errors));
  const five = validateSlot(mkDoc([card({ body: '1\n2\n3\n4\n5' })]));
  assert(hasError(five, 'too_many_lines'), JSON.stringify(five.errors));
  const six = validateSlot(mkDoc([card({ body: '1\n2\n3\n4\n5', maxLines: 6 })]));
  assert(six.ok === true, JSON.stringify(six.errors));
  const badMax = validateSlot(mkDoc([card({ maxLines: 9 })]));
  assert(hasError(badMax, 'bad_int'), JSON.stringify(badMax.errors));
});

test('26 raw color / CSS values are rejected; only the 5 tone tokens are colors', () => {
  for (const tone of ['#ff0000', 'rgb(0,0,0)', 'url(javascript:1)', 'red']) {
    const r = validateSlot(mkDoc([hint({ tone })]));
    assert(hasError(r, 'bad_color'), `tone ${tone} should be bad_color`);
  }
  for (const tone of TONES) {
    const r = validateSlot(mkDoc([hint({ tone })]));
    assert(r.ok === true, `tone ${tone} should pass`);
    eq(r.doc.slots[0].tone, tone);
  }
});

// ---------------------------------------------------------------- action_button allowlist

test('27 every allowlisted action passes validation', () => {
  for (const action of ACTIONS) {
    const r = validateSlot(mkDoc([button({ action })]));
    assert(r.ok === true, `action ${action}: ${JSON.stringify(r.errors)}`);
    eq(r.doc.slots[0].action, action);
  }
});

test('28 unknown action id is rejected by default', () => {
  const r = validateSlot(mkDoc([button({ action: 'wkhush.formatDisk' })]));
  assert(hasError(r, 'unknown_action'), JSON.stringify(r.errors));
  eq(r.doc, null);
});

test('29 clampUnknownAction clamps an unknown action to noop and disables it', () => {
  const r = validateSlot(mkDoc([button({ action: 'evil.run' })]), { clampUnknownAction: true });
  assert(r.ok === true, JSON.stringify(r.errors));
  eq(r.doc.slots[0].action, 'noop');
  eq(r.doc.slots[0].enabled, false);
  assert(hasWarning(r, 'unknown_action_clamped'), JSON.stringify(r.warnings));
});

test('30 over-long action label is rejected', () => {
  const r = validateSlot(mkDoc([button({ label: '가'.repeat(LIMITS.text.actionLabel.max + 1) })]));
  assert(hasError(r, 'too_long'), JSON.stringify(r.errors));
});

test('31 missing required fields are rejected', () => {
  assert(hasError(validateSlot(mkDoc([{ id: 'a.h', type: 'hint' }])), 'bad_type'), 'hint text missing');
  assert(hasError(validateSlot(mkDoc([{ id: 'a.b', type: 'action_button', label: '보내기' }])), 'missing_field'), 'action missing');
  assert(hasError(validateSlot(mkDoc([{ id: 'a.c', type: 'card', footer: 'x' }])), 'missing_field'), 'card title/body missing');
});

test('32 wrong field types and out-of-range ints are rejected', () => {
  assert(hasError(validateSlot(mkDoc([hint({ text: 123 })])), 'bad_type'), 'number text');
  assert(hasError(validateSlot(mkDoc([button({ enabled: 'yes' })])), 'bad_type'), 'string enabled');
  assert(hasError(validateSlot({ ...mkDoc([hint()]), revision: '7' }), 'bad_revision'), 'string revision');
  assert(hasError(validateSlot({ ...mkDoc([hint()]), revision: -1 }), 'bad_revision'), 'negative revision');
  assert(hasError(validateSlot({ ...mkDoc([hint()]), revision: 1.5 }), 'bad_revision'), 'float revision');
  assert(hasError(validateSlot({ ...mkDoc([hint()]), slots: {} }), 'bad_type'), 'object slots');
});

test('33 too many slots are rejected', () => {
  const slots = Array.from({ length: LIMITS.maxSlots + 1 }, (_, i) => hint({ id: `h.${i}`, text: '가' }));
  const r = validateSlot(mkDoc(slots));
  assert(hasError(r, 'too_many_slots'), JSON.stringify(r.errors));
});

test('34 too many action_button slots are rejected', () => {
  const slots = Array.from({ length: LIMITS.maxActions + 1 }, (_, i) => button({ id: `b.${i}` }));
  const r = validateSlot(mkDoc(slots));
  assert(hasError(r, 'too_many_actions'), JSON.stringify(r.errors));
});

// ---------------------------------------------------------------- token / char / byte budgets

test('35 total char budget is enforced', () => {
  const slots = Array.from({ length: 8 }, (_, i) => hint({ id: `h.${i}`, text: '가'.repeat(150) }));
  const r = validateSlot(mkDoc(slots)); // 1200 chars > 1024
  assert(hasError(r, 'too_many_chars'), JSON.stringify(r.errors));
});

test('36 total token budget is enforced', () => {
  const words = Array.from({ length: 80 }, () => '가').join(' '); // 159 chars, 80 tokens
  const slots = Array.from({ length: 4 }, (_, i) => hint({ id: `h.${i}`, text: words })); // 320 tokens
  const r = validateSlot(mkDoc(slots));
  assert(hasError(r, 'too_many_tokens'), JSON.stringify(r.errors));
});

test('37 canonical JSON byte budget is enforced', () => {
  const slots = Array.from({ length: 64 }, (_, i) =>
    card({
      id: `c.${String(i).padStart(2, '0')}`,
      title: '🤫'.repeat(4),
      body: '🤫'.repeat(8),
      footer: '🤫'.repeat(4),
    }),
  );
  const r = validateSlot(mkDoc(slots, { title: 'ㅁ' }));
  assert(hasError(r, 'too_many_bytes'), `expected too_many_bytes, got ${JSON.stringify(r.errors.map((e) => e.code))}`);
});

test('38 non-object documents are rejected without throwing', () => {
  for (const v of [null, undefined, [], 'x', 7, true]) {
    const r = validateSlot(v);
    assert(r.ok === false, `should reject ${JSON.stringify(v)}`);
    assert(Array.isArray(r.errors) && r.errors.length > 0);
    eq(r.doc, null);
  }
});

// ---------------------------------------------------------------- applyPatch (slot-ID unit)

const v0 = sampleValid.doc;

test('39 applyPatch replace updates one slot and keeps untouched references identical', () => {
  const patch = {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 8,
    ops: [
      {
        op: 'replace',
        id: 'wkhush.badge',
        slot: {
          id: 'wkhush.badge',
          type: 'badge_row',
          badges: [
            { text: '트랙 2', tone: 'neutral' },
            { text: '큐 281ms', tone: 'warn' },
          ],
        },
      },
    ],
  };
  const r = applyPatch(v0, patch);
  assert(r.ok === true, JSON.stringify(r.errors));
  eq(r.revision, 8);
  deepEq(r.changed, ['wkhush.badge']);
  eq(r.doc.revision, 8);
  eq(r.doc.slots[1] !== v0.slots[1], true, 'replaced slot must be a new object');
  assert(r.doc.slots[0] === v0.slots[0], 'slot 0 reference must be reused');
  assert(r.doc.slots[2] === v0.slots[2], 'slot 2 reference must be reused');
  assert(r.doc.slots[3] === v0.slots[3], 'slot 3 reference must be reused');
  assert(r.doc.slots[4] === v0.slots[4], 'slot 4 reference must be reused');
  assert(r.doc.slots[5] === v0.slots[5], 'slot 5 reference must be reused');
  assert(renderText(r.doc).includes('배지: 트랙 2 · 큐 281ms'), 'renderText shows patched badge');
});

test('40 applyPatch update merges fields only on the target slot', () => {
  const r = applyPatch(v0, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 9,
    ops: [{ op: 'update', id: 'wkhush.action.send', fields: { label: '멈춤', enabled: false } }],
  });
  assert(r.ok === true, JSON.stringify(r.errors));
  deepEq(r.changed, ['wkhush.action.send']);
  const s = r.doc.slots.find((x) => x.id === 'wkhush.action.send');
  eq(s.label, '멈춤');
  eq(s.enabled, false);
  eq(s.action, 'wkhush.send');
  eq(s.tone, 'info');
  for (let i = 0; i < v0.slots.length; i += 1) {
    if (v0.slots[i].id !== 'wkhush.action.send') assert(r.doc.slots[i] === v0.slots[i], `slot ${i} must keep reference`);
  }
});

test('41 applyPatch insert after puts a new slot in place', () => {
  const r = applyPatch(v0, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 10,
    ops: [
      {
        op: 'insert',
        after: 'wkhush.hint',
        slot: { id: 'wkhush.extra_hint', type: 'hint', text: '추가 힌트' },
      },
    ],
  });
  assert(r.ok === true, JSON.stringify(r.errors));
  eq(r.doc.slots.length, v0.slots.length + 1);
  eq(r.doc.slots[1].id, 'wkhush.extra_hint');
  assert(r.doc.slots[0] === v0.slots[0], 'slot 0 reference reused');
  assert(r.doc.slots[2] === v0.slots[1], 'old slot 1 reference reused');
});

test('42 applyPatch insert before puts a new slot before the anchor', () => {
  const r = applyPatch(v0, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 11,
    ops: [
      {
        op: 'insert',
        before: 'wkhush.last_final',
        slot: { id: 'wkhush.banner', type: 'card', body: '준비 됐어요' },
      },
    ],
  });
  assert(r.ok === true, JSON.stringify(r.errors));
  eq(r.doc.slots[2].id, 'wkhush.banner');
  assert(r.doc.slots[3] === v0.slots[2], 'anchor slot reference reused');
});

test('43 applyPatch remove drops one slot and keeps the rest', () => {
  const r = applyPatch(v0, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 12,
    ops: [{ op: 'remove', id: 'wkhush.action.stop' }],
  });
  assert(r.ok === true, JSON.stringify(r.errors));
  eq(r.doc.slots.length, v0.slots.length - 1);
  assert(!r.doc.slots.some((s) => s.id === 'wkhush.action.stop'), 'removed slot still present');
  deepEq(r.changed, ['wkhush.action.stop']);
  assert(r.doc.slots[0] === v0.slots[0], 'slot 0 reference reused');
});

test('44 applyPatch rejects a stale or non-increasing revision', () => {
  const base = { schema: SCHEMA_ID, screen: 'wkhush_home', ops: [{ op: 'remove', id: 'wkhush.action.stop' }] };
  for (const revision of [7, 6, '8', undefined]) {
    const r = applyPatch(v0, { ...base, revision });
    assert(r.ok === false, `revision ${revision} should fail`);
    assert(r.doc === null);
    deepEq(r.changed, []);
  }
  assert(hasError(applyPatch(v0, { ...base, revision: 7 }), 'stale_revision'));
});

test('45 applyPatch rejects a screen mismatch', () => {
  const r = applyPatch(v0, {
    schema: SCHEMA_ID,
    screen: 'other_screen',
    revision: 8,
    ops: [{ op: 'remove', id: 'wkhush.action.stop' }],
  });
  assert(hasError(r, 'screen_mismatch'), JSON.stringify(r.errors));
  eq(r.doc, null);
});

test('46 applyPatch is atomic: one bad op rejects the whole patch', () => {
  const r = applyPatch(v0, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 8,
    ops: [
      { op: 'update', id: 'wkhush.action.send', fields: { label: '보냄' } },
      { op: 'replace', id: 'wkhush.action.stop', slot: { id: 'wkhush.action.stop', type: 'action_button', label: '중지', action: 'evil.exec' } },
    ],
  });
  assert(r.ok === false);
  assert(hasError(r, 'unknown_action'), JSON.stringify(r.errors));
  eq(r.doc, null);
  deepEq(r.changed, []);
  eq(v0.revision, 7, 'previous doc must be untouched');
  eq(v0.slots[3].label, '보내기', 'no partial update applied');
});

test('47 applyPatch update forbids changing slot type or id', () => {
  const typeChange = applyPatch(v0, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 8,
    ops: [{ op: 'update', id: 'wkhush.hint', fields: { type: 'card' } }],
  });
  assert(hasError(typeChange, 'type_change_forbidden'), JSON.stringify(typeChange.errors));
  const idChange = applyPatch(v0, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 8,
    ops: [{ op: 'update', id: 'wkhush.hint', fields: { id: 'other.id' } }],
  });
  assert(hasError(idChange, 'id_change_forbidden'), JSON.stringify(idChange.errors));
});

test('48 applyPatch insert rejects a duplicate slot id', () => {
  const r = applyPatch(v0, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 8,
    ops: [{ op: 'insert', slot: { id: 'wkhush.hint', type: 'hint', text: '중복' } }],
  });
  assert(hasError(r, 'duplicate_id'), JSON.stringify(r.errors));
});

test('49 applyPatch rejects missing target slots and unknown ops', () => {
  const missing = applyPatch(v0, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 8,
    ops: [{ op: 'remove', id: 'nope.missing' }],
  });
  assert(hasError(missing, 'missing_slot'), JSON.stringify(missing.errors));
  const unknown = applyPatch(v0, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 8,
    ops: [{ op: 'eval', script: 'alert(1)' }],
  });
  assert(hasError(unknown, 'unknown_op'), JSON.stringify(unknown.errors));
});

test('50 applyPatch ignores unknown fields in a patched slot (forward-compatible)', () => {
  const r = applyPatch(v0, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 8,
    ops: [{ op: 'replace', id: 'wkhush.hint', slot: { id: 'wkhush.hint', type: 'hint', text: '새 힌트', futureIcon: '🎙' } }],
  });
  assert(r.ok === true, JSON.stringify(r.errors));
  eq(r.doc.slots[0].text, '새 힌트');
  eq(r.doc.slots[0].futureIcon, undefined);
  assert(hasWarning(r, 'unknown_field'), JSON.stringify(r.warnings));
});

test('51 applyPatch accepts a validateSlot() result as prev and enforces budgets', () => {
  const ok = applyPatch(sampleValid, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 8,
    ops: [{ op: 'update', id: 'wkhush.action.send', fields: { enabled: false } }],
  });
  assert(ok.ok === true, JSON.stringify(ok.errors));

  const words = Array.from({ length: 80 }, () => '가').join(' '); // 159 chars, 80 tokens
  const r = applyPatch(v0, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 8,
    ops: [
      { op: 'insert', slot: { id: 'wkhush.big1', type: 'hint', text: words } },
      { op: 'insert', slot: { id: 'wkhush.big2', type: 'hint', text: words } },
    ],
  }); // sample (~31 tokens) + 160 = ~191 <= 256 → ok
  assert(r.ok === true, `expected budget still ok: ${JSON.stringify(r.errors)}`);
  const over = applyPatch(r.doc, {
    schema: SCHEMA_ID,
    screen: 'wkhush_home',
    revision: 9,
    ops: [{ op: 'insert', slot: { id: 'wkhush.big3', type: 'hint', text: words } }],
  }); // 271 tokens > 256 → rejected
  assert(hasError(over, 'too_many_tokens'), JSON.stringify(over.errors));
});

test('52 applyPatch rejects an invalid previous document', () => {
  const badPrev = { schema: 'ui.render/v1', screen: 'x', slots: [{ id: 'bad', type: 'html' }] };
  const r = applyPatch(badPrev, {
    schema: SCHEMA_ID,
    screen: 'x',
    revision: 1,
    ops: [{ op: 'remove', id: 'bad' }],
  });
  assert(hasError(r, 'invalid_prev'), JSON.stringify(r.errors));
  eq(r.doc, null);
});

test('53 repeated patches preserve all untouched slot references (no full rebuild)', () => {
  let cur = v0;
  const touched = new Set();
  const patches = [
    { revision: 8, ops: [{ op: 'update', id: 'wkhush.action.send', fields: { enabled: false } }] },
    { revision: 9, ops: [{ op: 'update', id: 'wkhush.badge', fields: { badges: [{ text: '트랙 1', tone: 'ok' }] } }] },
    { revision: 10, ops: [{ op: 'remove', id: 'wkhush.action.stop' }] },
  ];
  for (const p of patches) {
    const r = applyPatch(cur, { schema: SCHEMA_ID, screen: 'wkhush_home', ...p });
    assert(r.ok === true, JSON.stringify(r.errors));
    for (const id of r.changed) touched.add(id);
    for (const s of r.doc.slots) {
      if (!r.changed.includes(s.id)) {
        const beforeSlot = cur.slots.find((x) => x.id === s.id);
        assert(s === beforeSlot, `untouched slot ${s.id} must keep its reference`);
      }
    }
    cur = r.doc;
  }
  deepEq([...touched].sort(), ['wkhush.action.send', 'wkhush.action.stop', 'wkhush.badge']);
  eq(cur.revision, 10);
  eq(cur.slots.length, 5);
});

// ---------------------------------------------------------------- redteam regression (2026-12-29)

test('54 F-03 unknown fields are capped at MAX_UNKNOWN_KEYS (32 ok, 33 rejected)', () => {
  const doc32 = mkDoc([hint()]);
  for (let i = 0; i < MAX_UNKNOWN_KEYS; i += 1) doc32[`x${i}`] = i;
  const ok = validateSlot(doc32);
  assert(ok.ok === true, JSON.stringify(ok.errors));
  eq(ok.warnings.length, MAX_UNKNOWN_KEYS);
  const doc33 = mkDoc([hint()]);
  for (let i = 0; i < MAX_UNKNOWN_KEYS + 1; i += 1) doc33[`x${i}`] = i;
  const r = validateSlot(doc33);
  assert(hasError(r, 'too_many_unknown_fields'), JSON.stringify(r.errors));
  assert(r.warnings.length <= MAX_UNKNOWN_KEYS, `warnings capped: ${r.warnings.length}`);
  assert(r.ok === false && r.doc === null, 'rejected');
});

test('55 F-03 applyPatch also enforces the unknown-field cap', () => {
  const base = validateSlot(mkDoc([hint()])).doc;
  const patch = {
    schema: 'ui.render/v1',
    screen: 'test_screen',
    revision: 2,
    ops: [{ op: 'update', id: 'a.hint', fields: { text: '수정' } }],
  };
  for (let i = 0; i < MAX_UNKNOWN_KEYS + 1; i += 1) patch[`p${i}`] = i;
  const r = applyPatch(base, patch);
  assert(hasError(r, 'too_many_unknown_fields'), JSON.stringify(r.errors));
});

test('56 F-03 large unknown-key input is rejected in linear time with bounded warnings', () => {
  const doc = mkDoc([hint()]);
  for (let i = 0; i < 4000; i += 1) doc[`noise${i}`] = i;
  const t0 = performance.now();
  const r = validateSlot(doc);
  const ms = performance.now() - t0;
  assert(hasError(r, 'too_many_unknown_fields'), JSON.stringify(r.errors));
  assert(r.warnings.length <= MAX_UNKNOWN_KEYS, `warnings bounded: ${r.warnings.length}`);
  assert(ms < 250, `4,000 unknown keys took ${ms.toFixed(1)} ms`);
});

test('57 F-04 zero-width / invisible characters are rejected (U+200B..U+200D, U+2060, U+00AD, U+061C)', () => {
  for (const ch of ['\u200b', '\u200c', '\u200d', '\u2060', '\u00ad', '\u061c']) {
    const r = validateSlot(mkDoc([hint({ text: `a${ch}b` })]));
    assert(
      hasError(r, 'bidi_char'),
      `U+${ch.codePointAt(0).toString(16)} should be bidi_char: ${JSON.stringify(r.errors)}`,
    );
  }
  // a single-code-point emoji (no ZWJ sequence) is still accepted
  const ok = validateSlot(mkDoc([hint({ text: '보낼 말을 입력하세요 (속삭임도 돼요 🤫)' })]));
  assert(ok.ok === true, JSON.stringify(ok.errors));
});

test('58 F-04 whitespace / zero-width split dangerous keywords are rejected', () => {
  const cases = [
    hint({ text: 'java\u200bscript:alert(1)' }),
    hint({ text: 'onerror\u200b=alert(1)' }),
    card({ body: 'java\nscript:alert(1)' }),
    card({ body: 'data:text/\nhtml,body' }),
  ];
  for (const slot of cases) {
    const r = validateSlot(mkDoc([slot]));
    assert(
      hasError(r, 'dangerous_text'),
      `expected dangerous_text for ${JSON.stringify(slot)}: ${JSON.stringify(r.errors)}`,
    );
  }
});

test('59 F-05 lone UTF-16 surrogates are rejected', () => {
  const cases = [
    hint({ text: 'a\ud800b' }),
    hint({ text: 'tail\udc00' }),
    card({ body: 'x\ud800' }),
    badgeRow({ badges: [{ text: '\ud800' }] }),
    button({ label: 'go\udfff' }),
  ];
  for (const slot of cases) {
    const r = validateSlot(mkDoc([slot]));
    assert(
      hasError(r, 'lone_surrogate'),
      `expected lone_surrogate for ${JSON.stringify(slot)}: ${JSON.stringify(r.errors)}`,
    );
  }
  // a valid surrogate pair (🤫) is one code point and stays accepted
  const ok = validateSlot(mkDoc([hint({ text: '속삭임 🤫' })]));
  assert(ok.ok === true, JSON.stringify(ok.errors));
});

// ---------------------------------------------------------------- summary

console.log('');
console.log(JSON.stringify({ node: process.version, tests, passed, failed, checks, checksPassed }));
console.log(`UI-SLOT CONTRACT TESTS: ${passed}/${tests} PASS (assertions ${checksPassed}/${checks})`);
if (failed > 0) {
  for (const f of failures) console.error(`  FAILED: ${f.name}: ${f.error}`);
  process.exit(1);
}
