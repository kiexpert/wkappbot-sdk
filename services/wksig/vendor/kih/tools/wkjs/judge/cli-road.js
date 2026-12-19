'use strict';
// tools/wkjs/judge/cli-road.js -- which ROAD judges a sector (owner note 2026-12-17): a sector dispatched through Agent.cmd that launches a real family CLI
// (claude, codex, gemini, agy) runs that CLI's own hooks, so the harness judges it natively, sector rules included. That is the preferred road, but ONLY on a
// device whose CLI is properly implemented: the probe passes when the binary is on PATH AND its hook wiring is verified in the CLI's config. Otherwise (phone
// AppBot, the dot app, a CLI without wiring) the precheck / post-hoc road is the fallback.
//   probeCli(family, { env, home, which }) -> { ok, family, binary, wired, reason }
//   chooseRoad({ family, env, home, which }) -> { road: 'native-hook' | 'precheck', probe }
const fs = require('fs');
const os = require('os');
const path = require('path');
const { wkLap } = require('../contract');

const CLI = {
  claude: { bin: 'claude', cfg: [['.claude', 'settings.json']], marker: /wkharness|wkjs[\\/]hub|wkharness-lite/i },
  codex: { bin: 'codex', cfg: [['.codex', 'config.toml'], ['.codex', 'hooks.json']], marker: /wkharness-lite|CodexHookAdapter|wkjs[\\/]hub|\[hooks\.state/i },
  gemini: { bin: 'gemini', cfg: [['.gemini', 'settings.json']], marker: /wkharness|wkjs[\\/]hub/i },
  agy: { bin: 'agy', cfg: [['.gemini', 'antigravity-cli', 'settings.json']], marker: /wkharness|wkjs[\\/]hub/i },
};

function onPath(bin, env) {
  wkLap('cli-probe: onPath');
  const dirs = String((env || process.env).PATH || '').split(path.delimiter).filter(Boolean);
  const exts = process.platform === 'win32' ? ['', '.exe', '.cmd', '.bat'] : [''];
  return dirs.some((d) => exts.some((x) => { try { return fs.statSync(path.join(d, bin + x)).isFile(); } catch (_) { return false; } }));
}

function probeCli(family, opts) {
  wkLap('cli-probe: probeCli');
  const o = opts || {};
  const spec = CLI[String(family || '').toLowerCase()];
  if (!spec) return { ok: false, family, binary: false, wired: false, reason: 'no CLI road for this family' };
  const home = o.home || os.homedir();
  const binary = typeof o.which === 'function' ? !!o.which(spec.bin) : onPath(spec.bin, o.env);
  let wired = false;
  for (const parts of spec.cfg) {
    try { if (spec.marker.test(fs.readFileSync(path.join(home, ...parts), 'utf8'))) { wired = true; break; } } catch (_) { /* a missing config is unwired */ }
  }
  const reason = !binary ? 'CLI binary not on PATH' : (!wired ? 'CLI hook wiring not verified in its config' : 'binary present and hook wiring verified');
  return { ok: binary && wired, family, binary, wired, reason };
}

function chooseRoad(a) {
  wkLap('cli-probe: chooseRoad');
  const probe = probeCli(a && a.family, a);
  return { road: probe.ok ? 'native-hook' : 'precheck', probe };
}

module.exports = { probeCli, chooseRoad, CLI };
