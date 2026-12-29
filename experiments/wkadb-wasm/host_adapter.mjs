// host_adapter.mjs — JS model of the thin Kotlin/Shizuku host adapter for wkadb.wasm (wk_host/0).
// This is the "1-line per capability" host side, modeled here so the prototype tests can prove that
// the security invariants are ENFORCED BY THE HOST and not trusted to the guest (agy cross-review #1-#5):
//   - owner switch + generation are host-owned (default OFF); the guest only receives facts
//   - Shizuku shell must be uid 2000 (root backend refused)
//   - display flags are re-derived/masked by the host (TRUSTED yes; SECURE/ALWAYS_UNLOCKED/... never)
//   - displayId must be > 0 and in the host's own active-display map (never display 0 / main)
//   - the guest returns a structured intent; the host itself builds every argv / AIDL command
//   - loopback: literal 127.0.0.1 only, port from the host's own NSD record (no DNS, no user host/port)
//   - every capability dispatch is audited by the host (append-only JSONL, pre + post)

export const FLAGS = Object.freeze({
  PUBLIC: 1 << 0, PRESENTATION: 1 << 1, SECURE: 1 << 2, OWN_CONTENT_ONLY: 1 << 3, AUTO_MIRROR: 1 << 4,
  SUPPORTS_TOUCH: 1 << 6, ROTATES_WITH_CONTENT: 1 << 7, DESTROY_CONTENT_ON_REMOVAL: 1 << 8,
  SHOULD_SHOW_SYSTEM_DECORATIONS: 1 << 9, TRUSTED: 1 << 10, OWN_DISPLAY_GROUP: 1 << 11,
  ALWAYS_UNLOCKED: 1 << 12, TOUCH_FEEDBACK_DISABLED: 1 << 13, OWN_FOCUS: 1 << 14,
});
export const FORBIDDEN_FLAGS = FLAGS.PRESENTATION | FLAGS.SECURE | FLAGS.AUTO_MIRROR |
  FLAGS.SHOULD_SHOW_SYSTEM_DECORATIONS | FLAGS.ALWAYS_UNLOCKED;
export const SAFE_MASK = FLAGS.PUBLIC | FLAGS.SUPPORTS_TOUCH | FLAGS.OWN_CONTENT_ONLY |
  FLAGS.ROTATES_WITH_CONTENT | FLAGS.DESTROY_CONTENT_ON_REMOVAL | FLAGS.TRUSTED |
  FLAGS.OWN_DISPLAY_GROUP | FLAGS.TOUCH_FEEDBACK_DISABLED | FLAGS.OWN_FOCUS;

/** Host canonical flags for an SDK — never taken from the guest. */
export function hostCanonicalFlags(sdkInt) {
  if (sdkInt < 33) return null;
  const base = FLAGS.PUBLIC | FLAGS.SUPPORTS_TOUCH | FLAGS.OWN_CONTENT_ONLY | FLAGS.ROTATES_WITH_CONTENT |
    FLAGS.DESTROY_CONTENT_ON_REMOVAL | FLAGS.TRUSTED | FLAGS.OWN_DISPLAY_GROUP | FLAGS.TOUCH_FEEDBACK_DISABLED;
  return sdkInt >= 34 ? (base | FLAGS.OWN_FOCUS) : base;
}

/** Host-side gate for a guest createDisplay intent. `host` = {enabled, generation, expectedGeneration, uid, sdk, activeDisplays:Set<number>}. */
export function hostGateCreate(plan, host) {
  if (!host.enabled) return { ok: false, error: 'host_owner_off' };
  if (host.uid !== 2000) return { ok: false, error: 'host_shell_uid_required' };
  if (host.expectedGeneration !== undefined && host.generation !== host.expectedGeneration) return { ok: false, error: 'host_generation_stale' };
  const canon = hostCanonicalFlags(host.sdk ?? plan.sdk);
  if (canon === null) return { ok: false, error: 'host_unsupported_sdk' };
  if ((plan.flags & ~SAFE_MASK) !== 0 || (plan.flags & FORBIDDEN_FLAGS) !== 0) return { ok: false, error: 'host_flag_mask_violation' };
  if ((plan.flags & FLAGS.TRUSTED) === 0) return { ok: false, error: 'host_trusted_required' };
  if (plan.flags !== canon) return { ok: false, error: 'host_flag_mismatch' };
  if (!(plan.width >= 480 && plan.width <= 2560 && plan.height >= 480 && plan.height <= 2560 && plan.dpi >= 120 && plan.dpi <= 640 && plan.ttlSec >= 30 && plan.ttlSec <= 900))
    return { ok: false, error: 'host_range_violation' };
  if (host.activeDisplays && host.activeDisplays.size >= 1) return { ok: false, error: 'host_display_limit' };
  return { ok: true, op: 'createDisplay', width: plan.width, height: plan.height, dpi: plan.dpi, flags: canon, ttlSec: plan.ttlSec };
}

/** Host-side gate for a guest launch intent. */
export function hostGateLaunch(plan, host) {
  if (!host.enabled) return { ok: false, error: 'host_owner_off' };
  if (host.uid !== 2000) return { ok: false, error: 'host_shell_uid_required' };
  if (host.expectedGeneration !== undefined && host.generation !== host.expectedGeneration) return { ok: false, error: 'host_generation_stale' };
  if (!Number.isInteger(plan.displayId) || plan.displayId <= 0 || !host.activeDisplays?.has(plan.displayId)) return { ok: false, error: 'host_display_refused' };
  if (plan.explicitComponentOnly !== true) return { ok: false, error: 'host_implicit_intent_refused' };
  if (typeof plan.component !== 'string' || !plan.component.startsWith(plan.packageName + '/')) return { ok: false, error: 'host_component_mismatch' };
  const activity = plan.component.slice(plan.packageName.length + 1);
  if (!/^[A-Za-z0-9_.$]+$/.test(activity)) return { ok: false, error: 'host_bad_component' };
  return { ok: true, op: 'launch', displayId: plan.displayId, packageName: plan.packageName, component: plan.component };
}

/** Host builds the final argv itself from the validated structured intent. No shell, no guest strings. */
export function hostBuildLaunchArgv(gate) {
  return ['am', 'start', '--display', String(gate.displayId), '--user', 'current',
    '-a', 'android.intent.action.MAIN', '-c', 'android.intent.category.LAUNCHER', '-n', gate.component];
}

/** Host-side gate + canonical argv for a guest input intent. */
export function hostGateInput(plan, host) {
  if (!host.enabled) return { ok: false, error: 'host_owner_off' };
  if (host.uid !== 2000) return { ok: false, error: 'host_shell_uid_required' };
  if (!Number.isInteger(plan.displayId) || plan.displayId <= 0 || !host.activeDisplays?.has(plan.displayId)) return { ok: false, error: 'host_display_refused' };
  const d = String(plan.displayId);
  if (plan.gesture === 'tap' && plan.args?.length === 2 && plan.args.every(v => Number.isInteger(v) && v >= 0 && v <= 4096))
    return { ok: true, argv: ['input', '-d', d, 'tap', ...plan.args.map(String)] };
  if (plan.gesture === 'swipe' && plan.args?.length === 5 && plan.args.slice(0, 4).every(v => Number.isInteger(v) && v >= 0 && v <= 4096) && plan.args[4] >= 1 && plan.args[4] <= 10000)
    return { ok: true, argv: ['input', '-d', d, 'swipe', ...plan.args.map(String)] };
  if (plan.gesture === 'keyevent' && plan.args?.length === 1 && plan.args[0] >= 1 && plan.args[0] <= 400)
    return { ok: true, argv: ['input', '-d', d, 'keyevent', String(plan.args[0])] };
  return { ok: false, error: 'host_bad_gesture' };
}

/** Host-side loopback gate (phase 2 wireless ADB only): literal IPv4 loopback, host-discovered port, no DNS. */
export function hostGateLoopback(hostLiteral, port, hostDiscoveredPort) {
  if (hostLiteral !== '127.0.0.1') return { ok: false, error: 'host_loopback_literal_required' };
  if (!Number.isInteger(port) || port < 1 || port > 65535) return { ok: false, error: 'host_bad_port' };
  if (port !== hostDiscoveredPort) return { ok: false, error: 'host_port_not_own_service' };
  return { ok: true, endpoint: `127.0.0.1:${port}` };
}

/** Host single audit log (append-only JSONL, host-written, pre+post). Never logs secrets/screen content. */
export class HostAudit {
  constructor() { this.seq = 0; this.lines = []; }
  emit(entry) {
    this.seq += 1;
    const safe = {
      seq: this.seq, ts: entry.ts ?? null, module: 'wkadb', sha256: entry.sha256, session: entry.session ?? 's1',
      cap: entry.cap, op: entry.op, target: entry.target ?? null, phase: entry.phase ?? 'post',
      decision: entry.decision, err: entry.err ?? null, bytes: entry.bytes ?? 0, ms: entry.ms ?? 0,
    };
    const line = JSON.stringify(safe);
    this.lines.push(line);
    return line;
  }
}
