// test.mjs — wk_host/0 contract tests for wkadb_policy.wasm (Node 24).
// usage: node test.mjs [path/to/wkadb_policy.wasm]
import { readFileSync, writeFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { hostCanonicalFlags, hostGateCreate, hostGateLaunch, hostBuildLaunchArgv, hostGateInput, hostGateLoopback, HostAudit } from './host_adapter.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const wasmPath = process.argv[2] || path.join(here, 'wkadb_policy.wasm');
const bytes = readFileSync(wasmPath);
const sha256 = createHash('sha256').update(bytes).digest('hex');

let pass = 0, fail = 0;
const failures = [];
function check(name, cond, detail) {
  if (cond) { pass++; }
  else { fail++; failures.push(`${name}${detail !== undefined ? ' :: ' + JSON.stringify(detail) : ''}`); console.log('FAIL', name, detail ?? ''); }
}
function eq(name, a, b) { check(name, JSON.stringify(a) === JSON.stringify(b), { got: a, want: b }); }

const mod = await new WebAssembly.Module(bytes);
const imports = WebAssembly.Module.imports(mod);
const exportsList = WebAssembly.Module.exports(mod).map(e => e.name);
check('wasm.validate', WebAssembly.validate(bytes));
eq('wasm.imports == 0 (no ambient capability)', imports, []);
for (const e of ['memory', 'wk_abi_version', 'wk_inbuf', 'wk_inbuf_cap', 'wk_outbuf', 'wk_outbuf_cap', 'wk_call'])
  check('wasm.exports has ' + e, exportsList.includes(e));
const inst = new WebAssembly.Instance(mod, {});
const ex = inst.exports;
const enc = new TextEncoder(), dec = new TextDecoder();
const inPtr = ex.wk_inbuf(), inCap = ex.wk_inbuf_cap(), outPtr = ex.wk_outbuf(), outCap = ex.wk_outbuf_cap();
const OPS = {
  STATUS: 1, CREATE_REQUEST: 2, CREATE: 3, LAUNCH: 4, INPUT_ARGV: 5, DISPLAY_FLAGS: 6,
  IS_LOOPBACK: 7, LOOPBACK_ENDPOINT: 8, LOOKS_FINANCIAL: 9, MAY_ENABLE: 10, MAY_DISABLE: 11,
  STATE: 12, LAUNCH_AFTER_FOCUS: 13, REBOOT_STATUS: 14, BOOT_CHANGED: 15, ADB_HEADER: 16,
  PHONE_FOCUS_STOLEN: 17, RESOLVE_LAUNCH_DISPLAY: 18,
};
function kv(obj) {
  return Object.entries(obj).filter(([, v]) => v !== undefined && v !== null)
    .map(([k, v]) => `${k}=${typeof v === 'boolean' ? (v ? 1 : 0) : v}`).join('\n');
}
function call(op, obj) {
  const data = enc.encode(kv(obj || {}));
  if (data.length > inCap) throw new Error('request too large');
  new Uint8Array(ex.memory.buffer, inPtr, inCap).set(data);
  const n = ex.wk_call(op, data.length);
  if (n < 0 || n > outCap) throw new Error('bad response length ' + n);
  return JSON.parse(dec.decode(new Uint8Array(ex.memory.buffer, outPtr, n)));
}

// ---- 0. ABI constants ------------------------------------------------------------
eq('abi.version', ex.wk_abi_version(), 0);
eq('const.forbiddenFlags', ex.wk_forbidden_flags(), 4630);
eq('const.baseFlags', ex.wk_base_flags(), 11721);
eq('const.maxDisplays', ex.wk_max_displays(), 1);
eq('const.shellUid', ex.wk_shell_uid(), 2000);
eq('const.minSdk', ex.wk_min_sdk(), 33);

const OPT_IN = 'AppBot 홈 > 고급 설정 > 개발툴 > wkadb';
const READY = { enabled: 1, sdk: 34, installed: 1, running: 1, perm: 1, rebootExpired: 0, shellUid: 2000, trusted: 1, screenLocked: 0, active: 0, play: 0 };
const flagsNames = (sdk) => call(OPS.DISPLAY_FLAGS, { sdk }).flagNames;

// ---- 1. default OFF -----------------------------------------------------------------
{
  const s = call(OPS.STATUS, { enabled: 0, sdk: 34 });
  eq('defaultOff.status.ok', s.ok, true);
  eq('defaultOff.feature', s.feature, 'wkadb');
  eq('defaultOff.enabled', s.enabled, false);
  eq('defaultOff.state', s.state, 'disabled');
  eq('defaultOff.reason', s.reason, 'owner_opt_in_off');
  eq('defaultOff.optInPath', s.optInPath, OPT_IN);
  eq('defaultOff.ownerSwitch.where', s.ownerSwitch.where, OPT_IN);
  eq('defaultOff.ownerSwitch.writableByTools', s.ownerSwitch.writableByTools, false);
  check('defaultOff.status hides runtime facts', s.displays === undefined && s.shizuku === undefined);

  eq('defaultOff.create refused', call(OPS.CREATE, { ...READY, enabled: 0 }).error, 'owner_opt_in_off');
  eq('defaultOff.create emits no command', call(OPS.CREATE, { ...READY, enabled: 0 }).capability, undefined);
  eq('defaultOff.launch refused', call(OPS.LAUNCH, { enabled: 0, displayId: 42, active: '42', pkg: 'com.android.settings' }).error, 'owner_opt_in_off');
  eq('defaultOff.input refused', call(OPS.INPUT_ARGV, { enabled: 0, displayId: 42, active: '42', verb: 'tap', x: 1, y: 2 }).error, 'owner_opt_in_off');
  eq('defaultOff.state', call(OPS.STATE, { enabled: 0, installed: 1, running: 1, perm: 1 }).state, 'disabled');
}
// owner-only switch
{
  eq('actor.OWNER mayEnable', call(OPS.MAY_ENABLE, { actor: 0 }).allowed, true);
  for (const [name, id] of [['MCP_TOOL', 1], ['INTENT', 2], ['NOTIFICATION', 3]])
    eq('actor.' + name + ' mayEnable=false', call(OPS.MAY_ENABLE, { actor: id }).allowed, false);
  eq('actor.OWNER mayDisable', call(OPS.MAY_DISABLE, { actor: 0 }).allowed, true);
  eq('actor.NOTIFICATION mayDisable', call(OPS.MAY_DISABLE, { actor: 3 }).allowed, true);
  eq('actor.MCP_TOOL mayDisable=false', call(OPS.MAY_DISABLE, { actor: 1 }).allowed, false);
  eq('actor.INTENT mayDisable=false', call(OPS.MAY_DISABLE, { actor: 2 }).allowed, false);
}

// ---- 2. create args: defaults / range / type / unknown key -------------------------
{
  eq('createArgs.defaults', call(OPS.CREATE_REQUEST, { args: '' }), { ok: true, width: 1080, height: 1920, dpi: 420, ttlSec: 300 });
  eq('createArgs.min', call(OPS.CREATE_REQUEST, { args: 'width=480,height=480,dpi=120,ttlSec=30' }), { ok: true, width: 480, height: 480, dpi: 120, ttlSec: 30 });
  eq('createArgs.max', call(OPS.CREATE_REQUEST, { args: 'width=2560,height=2560,dpi=640,ttlSec=900' }), { ok: true, width: 2560, height: 2560, dpi: 640, ttlSec: 900 });
  const bad = (args, code) => eq('createArgs.' + args + ' -> ' + code, call(OPS.CREATE_REQUEST, { args }).error, code);
  bad('width=479', 'invalid_size'); bad('height=2561', 'invalid_size');
  bad('dpi=119', 'invalid_dpi'); bad('dpi=641', 'invalid_dpi');
  bad('ttlSec=29', 'invalid_ttl'); bad('ttlSec=901', 'invalid_ttl');
  bad('width=abc', 'invalid_size'); bad('ttlSec=300.5', 'invalid_ttl');
  bad('displayId=0', 'invalid_arguments'); bad('extra=true', 'invalid_arguments');
}

// ---- 3. display flags ---------------------------------------------------------------
{
  eq('flags.sdk32 refused', call(OPS.DISPLAY_FLAGS, { sdk: 32 }).error, 'unsupported_sdk');
  const f33 = call(OPS.DISPLAY_FLAGS, { sdk: 33 });
  eq('flags.sdk33.value', f33.flags, 11721);
  eq('flags.sdk33.forbiddenBits', f33.forbiddenBits, 0);
  eq('flags.sdk33.ownFocus', f33.ownFocus, false);
  eq('flags.sdk33.trusted', f33.trusted, true);
  eq('flags.sdk33.names', f33.flagNames, ['PUBLIC','SUPPORTS_TOUCH','OWN_CONTENT_ONLY','ROTATES_WITH_CONTENT','DESTROY_CONTENT_ON_REMOVAL','TRUSTED','OWN_DISPLAY_GROUP','TOUCH_FEEDBACK_DISABLED']);
  for (const sdk of [34, 35]) {
    const f = call(OPS.DISPLAY_FLAGS, { sdk });
    eq(`flags.sdk${sdk}.value`, f.flags, 28105);
    eq(`flags.sdk${sdk}.forbiddenBits`, f.forbiddenBits, 0);
    eq(`flags.sdk${sdk}.ownFocus`, f.ownFocus, true);
    check(`flags.sdk${sdk}.names has OWN_FOCUS`, f.flagNames.includes('OWN_FOCUS'));
  }
  for (const bad of ['ALWAYS_UNLOCKED','SECURE','PRESENTATION','AUTO_MIRROR']) {
    check('flags.sdk34 no ' + bad, !flagsNames(34).includes(bad));
  }
  // raw bit properties
  check('flags33 has TRUSTED bit', (f33.flags & (1 << 10)) !== 0);
  check('flags33 has DESTROY_CONTENT_ON_REMOVAL', (f33.flags & (1 << 8)) !== 0);
  check('flags33 has no ALWAYS_UNLOCKED', (f33.flags & (1 << 12)) === 0);
  check('flags33 has no SECURE', (f33.flags & (1 << 2)) === 0);
}

// ---- 4. create preflight + VirtualDisplay command generation -----------------------
{
  const c = call(OPS.CREATE, { ...READY, args: '' });
  eq('create.ok', c.ok, true);
  eq('create.capability', c.capability, 'WkShell');
  eq('create.op', c.op, 'createDisplay');
  eq('create.width', c.width, 1080); eq('create.height', c.height, 1920);
  eq('create.dpi', c.dpi, 420); eq('create.ttlSec', c.ttlSec, 300);
  eq('create.flags', c.flags, 28105);
  eq('create.forbiddenBitsClear', c.forbiddenBitsClear, true);
  eq('create.trusted', c.trusted, true);
  eq('create.maxDisplays', c.maxDisplays, 1);
  eq('create.flagNames has TRUSTED', c.flagNames.includes('TRUSTED'), true);
  eq('create.flagNames has OWN_FOCUS', c.flagNames.includes('OWN_FOCUS'), true);

  const ref = (over, code) => eq('createRefusal.' + code, call(OPS.CREATE, { ...READY, ...over }).error, code);
  ref({ play: 1 }, 'unsupported');
  ref({ sdk: 32 }, 'unsupported_sdk');
  ref({ fgPkg: 'com.kakaobank.channel' }, 'financial_app_foreground');
  ref({ screenLocked: 1 }, 'screen_locked');
  ref({ installed: 0 }, 'shizuku_not_installed');
  ref({ running: 0 }, 'shizuku_not_running');
  ref({ perm: 0 }, 'shizuku_permission_required');
  ref({ rebootExpired: 1 }, 'reboot_expired');
  ref({ active: 1 }, 'display_limit_reached');
  ref({ shellUid: -1 }, 'shell_service_disconnected');
  ref({ shellUid: 0 }, 'shell_uid_required');
  ref({ trusted: 0 }, 'trusted_display_permission_denied');
  ref({ enabled: 0 }, 'owner_opt_in_off');
}

// ---- 5. financial app heuristic ----------------------------------------------------
{
  const blocked = ['com.ki\u0077oom.hero4','com.kakaobank.channel','com.kbstar.kbbank','com.shinhan.sbanking',
    'com.wooribank.smart.npib','com.hanabank.ebk.channel.android.hananbank','com.truefriend.neoswisch','viva.republica.toss'];
  for (const p of blocked) eq('financial.pkg ' + p, call(OPS.LOOKS_FINANCIAL, { pkg: p }).financial, true);
  eq('financial.label 국민은행', call(OPS.LOOKS_FINANCIAL, { pkg: 'com.example.app', label: '국민은행' }).financial, true);
  eq('financial.label 미래에셋증권', call(OPS.LOOKS_FINANCIAL, { pkg: 'com.example.app', label: '미래에셋증권' }).financial, true);
  eq('financial.label KB Card', call(OPS.LOOKS_FINANCIAL, { pkg: 'com.example.app', label: 'KB Card' }).financial, true);
  eq('financial.pkg org.example.finance', call(OPS.LOOKS_FINANCIAL, { pkg: 'org.example.finance' }).financial, true);
  for (const p of ['com.android.settings','com.pickle.client','com.kakao.talk','com.android.chrome'])
    eq('notFinancial ' + p, call(OPS.LOOKS_FINANCIAL, { pkg: p }).financial, false);

  eq('launch.finance refused', call(OPS.LAUNCH, { enabled: 1, displayId: 42, active: '42', pkg: 'com.kakaobank.channel' }).error, 'sensitive_app_refused');
  eq('launch.normal allowed', call(OPS.LAUNCH, { enabled: 1, displayId: 42, active: '42', pkg: 'com.android.settings' }).ok, true);

  // sensitive status
  const fin = call(OPS.STATUS, { enabled: 1, sdk: 34, installed: 1, running: 1, permission: 'granted', shellUid: 2000, fgPkg: 'com.kakaobank.channel', virtualPkgs: 'com.android.settings' });
  eq('sensitive.financialWarning', fin.sensitive.financialWarning, 'financial_app_foreground');
  eq('sensitive.advice', fin.sensitive.advice, '금융 앱을 쓰기 전에 wkadb 스위치를 한 번 눌러 끄세요.');
  eq('sensitive.virtualDisplayHasFinance', fin.sensitive.virtualDisplayHasFinance, false);
  const virt = call(OPS.STATUS, { enabled: 1, sdk: 34, installed: 1, running: 1, permission: 'granted', shellUid: 2000, fgPkg: 'com.android.settings', virtualPkgs: 'com.android.settings,viva.republica.toss' });
  eq('sensitive.virtualFinance', virt.sensitive.virtualDisplayHasFinance, true);
  eq('sensitive.noWarning', virt.sensitive.financialWarning, null);
  const clean = call(OPS.STATUS, { enabled: 1, sdk: 34, installed: 1, running: 1, permission: 'granted', shellUid: 2000, fgPkg: 'com.android.settings' });
  eq('sensitive.cleanNullWarning', clean.sensitive.financialWarning, null);
  eq('sensitive.detection', clean.sensitive.detection, 'heuristic_package_list');
}

// ---- 6. loopback only ----------------------------------------------------------------
{
  for (const h of ['127.0.0.1', '::1', 'localhost', 'LOCALHOST'])
    eq('loopback.allow ' + h, call(OPS.IS_LOOPBACK, { host: h }).allowed, true);
  for (const h of ['', '127.0.0.2', '0.0.0.0', '::', '192.168.0.5', '10.0.0.1', 'localhost.evil.com',
    '127.0.0.1 ', ' 127.0.0.1', '127.0.0.1:5555', 'example.com', '::ffff:127.0.0.1']) {
    eq('loopback.deny "' + h + '"', call(OPS.IS_LOOPBACK, { host: h }).allowed, false);
  }
  eq('loopback.absentHost', call(OPS.IS_LOOPBACK, {}).allowed, false);
  eq('loopback.endpoint 5555', call(OPS.LOOPBACK_ENDPOINT, { port: 5555 }).endpoint, '127.0.0.1:5555');
  eq('loopback.endpoint 0', call(OPS.LOOPBACK_ENDPOINT, { port: 0 }).endpoint, null);
  eq('loopback.endpoint 70000', call(OPS.LOOPBACK_ENDPOINT, { port: 70000 }).endpoint, null);
}

// ---- 7. launch: active wkadb display only, never display 0 ---------------------------
{
  const base = { enabled: 1, displayId: 42, active: '42', pkg: 'com.android.settings', component: 'com.android.settings/.Settings', screenLocked: 0, play: 0 };
  const l = call(OPS.LAUNCH, base);
  eq('launch.ok', l.ok, true);
  eq('launch.capability', l.capability, 'WkShell');
  eq('launch.op', l.op, 'launch');
  eq('launch.structuredIntent', l.structuredIntent, true);
  eq('launch.displayId', l.displayId, 42);
  eq('launch.packageName', l.packageName, 'com.android.settings');
  eq('launch.component', l.component, 'com.android.settings/.Settings');
  eq('launch.explicitComponentOnly', l.explicitComponentOnly, true);
  eq('launch.noMainDisplayFallback', l.noMainDisplayFallback, true);
  check('launch.guest returns no raw argv (cross-review #1)', l.argv === undefined);

  eq('launch.play refused', call(OPS.LAUNCH, { ...base, play: 1 }).error, 'unsupported');
  eq('launch.display0 refused (no fallback)', call(OPS.LAUNCH, { ...base, displayId: 0, active: '0,42' }).error, 'unknown_display');
  eq('launch.unknownDisplay refused', call(OPS.LAUNCH, { ...base, displayId: 7 }).error, 'unknown_display');
  eq('launch.nullPkg refused', call(OPS.LAUNCH, { ...base, pkg: undefined }).error, 'invalid_package');
  eq('launch.badPkg refused', call(OPS.LAUNCH, { ...base, pkg: 'invalid' }).error, 'invalid_package');
  eq('launch.injectionPkg refused', call(OPS.LAUNCH, { ...base, pkg: 'com.bad; rm -rf /' }).error, 'invalid_package');
  eq('launch.badComponent refused', call(OPS.LAUNCH, { ...base, component: 'com.other/.X' }).error, 'invalid_component');
  eq('launch.flagInjection refused', call(OPS.LAUNCH, { ...base, component: 'com.android.settings/--es' }).error, 'invalid_component');
  eq('launch.locked refused', call(OPS.LAUNCH, { ...base, screenLocked: 1 }).error, 'screen_locked');

  eq('resolve.display0 null', call(OPS.RESOLVE_LAUNCH_DISPLAY, { requested: 0, active: '0,42' }).displayId, null);
  eq('resolve.unknown null', call(OPS.RESOLVE_LAUNCH_DISPLAY, { requested: 7, active: '42' }).displayId, null);
  eq('resolve.negative null', call(OPS.RESOLVE_LAUNCH_DISPLAY, { requested: -1, active: '42' }).displayId, null);
  eq('resolve.active', call(OPS.RESOLVE_LAUNCH_DISPLAY, { requested: 42, active: '42' }).displayId, 42);

  // host invariants (cross-review #1/#2): host re-checks and builds argv itself
  const hostOk = { enabled: true, generation: 5, expectedGeneration: 5, uid: 2000, sdk: 34, activeDisplays: new Set([42]) };
  const g = hostGateLaunch(l, hostOk);
  eq('hostGate.launch.ok', g.ok, true);
  eq('hostCanonical.launch.argv', hostBuildLaunchArgv(g), ['am','start','--display','42','--user','current','-a','android.intent.action.MAIN','-c','android.intent.category.LAUNCHER','-n','com.android.settings/.Settings']);
  eq('hostGate.launch.ownerOff', hostGateLaunch(l, { ...hostOk, enabled: false }).error, 'host_owner_off');
  eq('hostGate.launch.uidRootRefused', hostGateLaunch(l, { ...hostOk, uid: 0 }).error, 'host_shell_uid_required');
  eq('hostGate.launch.staleGrant', hostGateLaunch(l, { ...hostOk, generation: 6 }).error, 'host_generation_stale');
  eq('hostGate.launch.display0Refused', hostGateLaunch({ ...l, displayId: 0 }, { ...hostOk, activeDisplays: new Set([0, 42]) }).error, 'host_display_refused');
  eq('hostGate.launch.implicitIntentRefused', hostGateLaunch({ ...l, explicitComponentOnly: false }, hostOk).error, 'host_implicit_intent_refused');
  eq('hostGate.launch.componentMismatch', hostGateLaunch({ ...l, component: 'com.other/.X' }, hostOk).error, 'host_component_mismatch');
}
// input gesture intent + host argv
{
  const hostOk = { enabled: true, uid: 2000, activeDisplays: new Set([42]) };
  const t = call(OPS.INPUT_ARGV, { enabled: 1, displayId: 42, active: '42', verb: 'tap', x: 100, y: 200 });
  eq('input.tap intent', t, { ok: true, capability: 'WkShell', op: 'input', structuredIntent: true, displayId: 42, gesture: 'tap', args: [100, 200] });
  check('input.guest returns no raw argv', t.argv === undefined);
  eq('hostCanonical.tap.argv', hostGateInput(t, hostOk).argv, ['input','-d','42','tap','100','200']);
  eq('input.display0 refused', call(OPS.INPUT_ARGV, { enabled: 1, displayId: 0, active: '0,42', verb: 'tap', x: 1, y: 2 }).error, 'unknown_display');
  eq('input.swipe intent', call(OPS.INPUT_ARGV, { enabled: 1, displayId: 42, active: '42', verb: 'swipe', x1: 10, y1: 20, x2: 30, y2: 40, duration: 250 }).args, [10, 20, 30, 40, 250]);
  eq('hostCanonical.swipe.argv', hostGateInput(call(OPS.INPUT_ARGV, { enabled: 1, displayId: 42, active: '42', verb: 'swipe', x1: 10, y1: 20, x2: 30, y2: 40, duration: 250 }), hostOk).argv,
    ['input','-d','42','swipe','10','20','30','40','250']);
  eq('input.keyevent intent', call(OPS.INPUT_ARGV, { enabled: 1, displayId: 42, active: '42', verb: 'keyevent', keycode: 4 }).args, [4]);
  eq('hostCanonical.keyevent.argv', hostGateInput(call(OPS.INPUT_ARGV, { enabled: 1, displayId: 42, active: '42', verb: 'keyevent', keycode: 4 }), hostOk).argv, ['input','-d','42','keyevent','4']);
  eq('hostGate.input.display0Refused', hostGateInput(t, { ...hostOk, activeDisplays: new Set([0, 42]) }).ok, true);
  eq('hostGate.input.uidRootRefused', hostGateInput(t, { ...hostOk, uid: 0 }).error, 'host_shell_uid_required');
  eq('input.badVerb refused', call(OPS.INPUT_ARGV, { enabled: 1, displayId: 42, active: '42', verb: 'text', x: 1, y: 2 }).error, 'invalid_arguments');
  eq('input.negCoord refused', call(OPS.INPUT_ARGV, { enabled: 1, displayId: 42, active: '42', verb: 'tap', x: -1, y: 2 }).error, 'invalid_arguments');
}

// ---- 8. phone focus guard ------------------------------------------------------------
{
  eq('focus.stolen', call(OPS.PHONE_FOCUS_STOLEN, { before: 'com.pickle.client', after: 'com.android.settings' }).stolen, true);
  eq('focus.same', call(OPS.PHONE_FOCUS_STOLEN, { before: 'com.pickle.client', after: 'com.pickle.client' }).stolen, false);
  const f = call(OPS.LAUNCH_AFTER_FOCUS, { before: 'com.pickle.client', after: 'com.android.settings', enabled: 1, sameGrant: 1 });
  eq('focus.afterChange refused', f.error, 'phone_focus_stolen');
  eq('focus.afterChange before', f.before, 'com.pickle.client');
  eq('focus.afterChange after', f.after, 'com.android.settings');
  eq('focus.afterSame ok', call(OPS.LAUNCH_AFTER_FOCUS, { before: 'com.pickle.client', after: 'com.pickle.client', enabled: 1, sameGrant: 1 }).ok, true);
  eq('focus.afterDisabled refused', call(OPS.LAUNCH_AFTER_FOCUS, { before: 'com.pickle.client', after: 'com.pickle.client', enabled: 0, sameGrant: 1 }).error, 'owner_opt_in_off');
  eq('focus.afterGrantChanged refused', call(OPS.LAUNCH_AFTER_FOCUS, { before: 'com.pickle.client', after: 'com.pickle.client', enabled: 1, sameGrant: 0 }).error, 'owner_opt_in_off');
}

// ---- 9. reboot expiry + recovery guidance --------------------------------------------
{
  eq('boot.changed', call(OPS.BOOT_CHANGED, { savedBootCount: 10, currentBootCount: 11 }).changed, true);
  eq('boot.same', call(OPS.BOOT_CHANGED, { savedBootCount: 11, currentBootCount: 11 }).changed, false);
  const ok = call(OPS.REBOOT_STATUS, { wasEnabledBeforeReboot: 0, bootChanged: 1, provider: 'shizuku', providerRunning: 0 });
  eq('reboot.notExpiredWhenWasOff', ok.expired, false);
  eq('reboot.healthy', call(OPS.REBOOT_STATUS, { wasEnabledBeforeReboot: 1, bootChanged: 0, provider: 'shizuku', providerRunning: 1 }).expired, false);
  const ex = call(OPS.REBOOT_STATUS, { wasEnabledBeforeReboot: 1, bootChanged: 1, provider: 'shizuku', providerRunning: 0 });
  eq('reboot.expired', ex.expired, true);
  eq('reboot.reason', ex.reason, 'shizuku_not_running');
  check('reboot.recovery has Shizuku', ex.recovery.includes('Shizuku 앱 열기'));
  check('reboot.recovery has no re-pairing', ex.recovery.includes('다시 페어링할 필요 없음'));
  const adb = call(OPS.REBOOT_STATUS, { wasEnabledBeforeReboot: 1, bootChanged: 1, provider: 'adb', providerRunning: 0 });
  eq('reboot.adb.reason', adb.reason, 'port_changed');
  check('reboot.adb.recovery', adb.recovery.includes('무선 디버깅'));
  const sj = call(OPS.STATUS, { enabled: 1, sdk: 34, installed: 1, running: 0, permission: 'granted', shellUid: 2000, wasEnabledBeforeReboot: 1, bootChanged: 1, providerRunning: 0 });
  eq('status.rebootExpired.state', sj.state, 'reboot_expired');
  eq('status.rebootExpired.flag', sj.reboot.expired, true);
  eq('status.rebootExpired.reason', sj.reboot.reason, 'shizuku_not_running');
}

// ---- 10. state model + enabled status JSON -------------------------------------------
{
  eq('state.missing', call(OPS.STATE, { enabled: 1, installed: 0, running: 0, perm: 0 }).state, 'shizuku_missing');
  eq('state.stopped', call(OPS.STATE, { enabled: 1, installed: 1, running: 0, perm: 1 }).state, 'shizuku_stopped');
  eq('state.permission', call(OPS.STATE, { enabled: 1, installed: 1, running: 1, perm: 0 }).state, 'permission_required');
  eq('state.ready', call(OPS.STATE, { enabled: 1, installed: 1, running: 1, perm: 1 }).state, 'ready');
  eq('state.rebootExpired', call(OPS.STATE, { enabled: 1, installed: 1, running: 1, perm: 1, rebootExpired: 1 }).state, 'reboot_expired');

  const s = call(OPS.STATUS, { enabled: 1, sdk: 34, installed: 1, running: 1, permission: 'granted', shellUid: 2000,
    trustedDisplayPermission: 'granted', fgPkg: 'com.android.settings', virtualPkgs: 'com.android.settings' });
  eq('status.enabled.state', s.state, 'ready');
  eq('status.provider', s.provider, 'shizuku');
  eq('status.sdkInt', s.sdkInt, 34);
  eq('status.shell.uid', s.shell.uid, 2000);
  eq('status.shizuku.permission', s.shizuku.permission, 'granted');
  eq('status.reboot.expired', s.reboot.expired, false);
  eq('status.reboot.reason', s.reboot.reason, null);
  eq('status.sensitive.foregroundOnPhone', s.sensitive.foregroundOnPhone, 'com.android.settings');
  eq('status.limits.maxDisplays', s.limits.maxDisplays, 1);
  eq('status.limits.maxTtlSec', s.limits.maxTtlSec, 900);
  eq('status.limits.width', s.limits.width, '480..2560');
  eq('status.limits.dpi', s.limits.dpi, '120..640');
  eq('status.lastCloseReason', s.lastCloseReason, null);
}

// ---- 11. ADB wire header parsing (Phase 2 parser in guest) ---------------------------
{
  function header(cmd, arg0, arg1, len, magicXor = true) {
    const b = Buffer.alloc(24);
    b.writeUInt32LE(cmd >>> 0, 0); b.writeUInt32LE(arg0 >>> 0, 4); b.writeUInt32LE(arg1 >>> 0, 8);
    b.writeUInt32LE(len >>> 0, 12); b.writeUInt32LE(0, 16);
    b.writeUInt32LE((magicXor ? (cmd ^ 0xffffffff) : cmd) >>> 0, 20);
    return b.toString('hex');
  }
  const CNXN = 0x4e584e43, OPEN = 0x4e45504f;
  const c = call(OPS.ADB_HEADER, { hex: header(CNXN, 0x01000000, 4096, 0) });
  eq('adb.cnxn.ok', c.ok, true);
  eq('adb.cnxn.cmd', c.cmd, 'CNXN');
  eq('adb.cnxn.arg0', c.arg0, 0x01000000);
  eq('adb.cnxn.arg1', c.arg1, 4096);
  eq('adb.cnxn.magicOk', c.magicOk, true);
  eq('adb.badMagic', call(OPS.ADB_HEADER, { hex: header(CNXN, 1, 2, 0, false) }).error, 'adb_bad_magic');
  eq('adb.unknownCmd', call(OPS.ADB_HEADER, { hex: header(0x11223344, 0, 0, 0) }).error, 'adb_unknown_command');
  eq('adb.oversize', call(OPS.ADB_HEADER, { hex: header(OPEN, 0, 0, 2000000) }).error, 'adb_oversize');
  eq('adb.short', call(OPS.ADB_HEADER, { hex: '0011' }).error, 'adb_short_header');
  eq('adb.badHex', call(OPS.ADB_HEADER, { hex: 'zz'.repeat(24) }).error, 'adb_bad_hex');
}

// ---- 12. host-side invariants (agy cross-review #1-#5) -------------------------------
{
  const plan = call(OPS.CREATE, { ...READY, args: '' });
  const hostOk = { enabled: true, generation: 3, expectedGeneration: 3, uid: 2000, sdk: 34, activeDisplays: new Set() };
  eq('hostCanonical.mask', hostCanonicalFlags(34), 28105);
  eq('hostCanonical.sdk33', hostCanonicalFlags(33), 11721);
  eq('hostCanonical.sdk32', hostCanonicalFlags(32), null);
  const gc = hostGateCreate(plan, hostOk);
  eq('hostGate.create.ok', gc.ok, true);
  eq('hostGate.create.flags', gc.flags, 28105);
  eq('hostGate.create.ownerOff', hostGateCreate(plan, { ...hostOk, enabled: false }).error, 'host_owner_off');
  eq('hostGate.create.uidRootRefused', hostGateCreate(plan, { ...hostOk, uid: 0 }).error, 'host_shell_uid_required');
  eq('hostGate.create.staleGrant', hostGateCreate(plan, { ...hostOk, generation: 4 }).error, 'host_generation_stale');
  eq('hostGate.create.secureBitInjected', hostGateCreate({ ...plan, flags: 28105 | (1 << 2) }, hostOk).error, 'host_flag_mask_violation');
  eq('hostGate.create.alwaysUnlockedInjected', hostGateCreate({ ...plan, flags: 28105 | (1 << 12) }, hostOk).error, 'host_flag_mask_violation');
  eq('hostGate.create.missingTrusted', hostGateCreate({ ...plan, flags: 28105 & ~(1 << 10) }, hostOk).error, 'host_trusted_required');
  eq('hostGate.create.sdkFlagMismatch', hostGateCreate({ ...plan, flags: 11721 }, hostOk).error, 'host_flag_mismatch');
  eq('hostGate.create.sdk32Refused', hostGateCreate(plan, { ...hostOk, sdk: 32 }).error, 'host_unsupported_sdk');
  eq('hostGate.create.displayLimit', hostGateCreate(plan, { ...hostOk, activeDisplays: new Set([42]) }).error, 'host_display_limit');
  eq('hostGate.create.rangeTamper', hostGateCreate({ ...plan, width: 9999 }, hostOk).error, 'host_range_violation');

  // loopback (phase 2): host only accepts literal 127.0.0.1 + its own NSD-discovered port
  eq('hostGate.loopback.ok', hostGateLoopback('127.0.0.1', 37123, 37123).ok, true);
  eq('hostGate.loopback.endpoint', hostGateLoopback('127.0.0.1', 37123, 37123).endpoint, '127.0.0.1:37123');
  eq('hostGate.loopback.hostnameRefused', hostGateLoopback('localhost', 37123, 37123).error, 'host_loopback_literal_required');
  eq('hostGate.loopback.127002Refused', hostGateLoopback('127.0.0.2', 37123, 37123).error, 'host_loopback_literal_required');
  eq('hostGate.loopback.mappedV6Refused', hostGateLoopback('::ffff:127.0.0.1', 37123, 37123).error, 'host_loopback_literal_required');
  eq('hostGate.loopback.foreignPortRefused', hostGateLoopback('127.0.0.1', 5555, 37123).error, 'host_port_not_own_service');
  eq('hostGate.loopback.badPort', hostGateLoopback('127.0.0.1', 0, 0).error, 'host_bad_port');

  // audit: host-written append-only JSONL, monotonic seq, structured fields, injection-safe
  const audit = new HostAudit();
  const a1 = JSON.parse(audit.emit({ ts: 1000, sha256, cap: 'WkShell', op: 'createDisplay', target: '1080x1920@420', phase: 'pre', decision: 'allow' }));
  const a2 = JSON.parse(audit.emit({ ts: 1001, sha256, cap: 'WkShell', op: 'createDisplay', target: 'displayId=42', phase: 'post', decision: 'allow', ms: 12 }));
  const a3 = JSON.parse(audit.emit({ ts: 1002, sha256, cap: 'WkShell', op: 'launch', target: 'com.android.settings\n{\"forged\":true}', phase: 'pre', decision: 'deny', err: 'owner_opt_in_off' }));
  eq('audit.seq1', a1.seq, 1); eq('audit.seq2', a2.seq, 2); eq('audit.seq3', a3.seq, 3);
  eq('audit.sha256', a1.sha256, sha256);
  eq('audit.module', a1.module, 'wkadb');
  eq('audit.phasePost', a2.phase, 'post');
  eq('audit.denyErr', a3.err, 'owner_opt_in_off');
  check('audit.injectionStaysOneLine', a3.target.includes('\n') && !audit.lines[2].includes('\n'));
  check('audit.noSecretFields', !('args' in a1) && !('content' in a1));
}

const report = {
  wasm: path.basename(wasmPath), bytes: bytes.length, sha256,
  node: process.version, v8: process.versions.v8,
  pass, fail, failures, ranAt: new Date().toISOString(),
};
writeFileSync(path.join(here, 'test_report.json'), JSON.stringify(report, null, 2));
console.log(JSON.stringify(report));
process.exitCode = fail === 0 ? 0 : 1;
