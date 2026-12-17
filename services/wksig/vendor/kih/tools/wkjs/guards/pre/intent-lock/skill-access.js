'use strict';
// tools/wkjs/guards/pre/intent-lock/skill-access.js -- every intelligence family reaches its skills under the intent lock.
// core.js FREE_RX is anchored at ^wkappbot, so shapes other families send were refused while locked (owner 2026-11-11,
// the customers' top complaint): a codex exec_command (the cmd key, or an argv array), an agy/gemini `bash -lc "..."`
// wrapper, `cd X && wkappbot ...`, a path-qualified wkappbot.exe/.cmd, and a cat of a family SKILL.md.
// commandFor(ti, fallback) turns a tool input into the plain command the lock already judges; isFamilySkillRead(cmd)
// frees a read of a family-native SKILL.md. Skill create and --tags edits keep their checks: they are decided on the
// SAME unwrapped text, so a wrapper never hides them. Pure, no I/O, zero npm dependencies, node >= 18.
const { wkLap } = require('../../../contract');

const SHELL_WRAP = /^\s*(?:(?:[^\s"']*[\\/])?(?:bash|sh|zsh|dash)(?:\.exe)?|(?:[^\s"']*[\\/])?(?:pwsh|powershell)(?:\.exe)?|cmd(?:\.exe)?)\s+((?:-\S+\s+)*?)(-lc|-c|-Command|-command|\/c|\/C)\s+([\s\S]+)$/;
const CD_LEAD = /^\s*cd\s+(?:"[^"]*"|'[^']*'|[^\s;&|]+)\s*(?:&&|;)\s*/;
const CHAIN = /[;&|`\n\r]|\$\(/;
const WK_PATH = /^(\s*)(?:"(?:[^"]*[\\/])?wkappbot(?:-core)?(?:\.(?:exe|cmd))?"|'(?:[^']*[\\/])?wkappbot(?:-core)?(?:\.(?:exe|cmd))?'|(?:[^\s"';&|]*[\\/])?wkappbot(?:-core)?(?:\.(?:exe|cmd))?(?=\s))/i;
const FAMILY_DIR = '(?:\\.codex|\\.claude|\\.agents|\\.gemini|\\.agy|\\.antigravity|\\.opencode|opencode|\\.cursor|\\.windsurf|\\.copilot)';
const FAMILY_SKILL_MD = new RegExp('(?:^|[\\\\/])' + FAMILY_DIR + '[\\\\/](?:[^\\s"\']*[\\\\/])?skills[\\\\/][^\\s"\']*SKILL\\.md$', 'i');
const READER = /^\s*(?:cat|type|bat|less|more|head|tail|sed\s+-n|Get-Content|gc)\b/i;

function unquote(s) {
  wkLap('skill-access: unquote');
  const t = String(s).trim();
  const m = /^(["'])([\s\S]*)\1$/.exec(t);
  return m ? m[2] : t;
}

// An argv array becomes one command line; a shell -c wrapper keeps only its script.
function fromArgv(a) {
  wkLap('skill-access: fromArgv');
  const v = a.map((x) => String(x));
  for (let i = 1; i < v.length - 1 && i <= 3; i++) {
    if (/^(?:-[a-z]*c|-lc|-Command|\/c)$/i.test(v[i]) && /(?:^|[\\/])(?:bash|sh|zsh|dash|pwsh|powershell|cmd)(?:\.exe)?$/i.test(v[0])) return v.slice(i + 1).join(' ');
  }
  return v.map((x) => (/\s/.test(x) ? '"' + x + '"' : x)).join(' ');
}

function rawOf(ti, fallback) {
  wkLap('skill-access: rawOf');
  const o = ti && typeof ti === 'object' ? ti : {};
  for (const k of ['command', 'cmd', 'script', 'shell_command', 'CommandLine', 'argv']) {
    const x = o[k];
    if (Array.isArray(x) && x.length > 0) return fromArgv(x);
    if (typeof x === 'string' && x.trim() !== '') return x;
  }
  return String(fallback || '');
}

// Unwrap shell wrappers and leading `cd X &&`, strip a path off wkappbot. A chain of further commands is NOT unwrapped.
function normalize(cmd) {
  wkLap('skill-access: normalize');
  let c = String(cmd || '');
  for (let i = 0; i < 4; i++) {
    const w = SHELL_WRAP.exec(c);
    if (w) { c = unquote(w[3]); continue; }
    const d = CD_LEAD.exec(c);
    if (d && !CHAIN.test(c.slice(d[0].length))) { c = c.slice(d[0].length); continue; }
    break;
  }
  const p = WK_PATH.exec(c);
  if (p) c = p[1] + 'wkappbot' + c.slice(p[0].length);
  return c;
}

// isFamilySkillRead: ONE reader command on ONE family-native SKILL.md path, nothing chained.
function isFamilySkillRead(cmd) {
  wkLap('skill-access: isFamilySkillRead');
  const c = normalize(cmd);
  if (!READER.test(c) || CHAIN.test(c)) return false;
  const parts = c.trim().split(/\s+/);
  const last = unquote(parts[parts.length - 1]).replace(/^~(?=[\\/])/, '');
  return FAMILY_SKILL_MD.test(last) && !/\.\./.test(last);
}

// commandFor: the plain command string the intent lock judges (ctx.command is only ti.command, which codex never sets).
function commandFor(ti, fallback) {
  wkLap('skill-access: commandFor');
  const raw = rawOf(ti, fallback);
  const n = normalize(raw).replace(/\s+2>\S+\s*$/, String());
  // Adopt the unwrapped form only when it is a wkappbot command or a SKILL.md read; anything else stays exactly as sent.
  if (/^\s*wkappbot\b/i.test(n) || isFamilySkillRead(n)) return CHAIN.test(n.replace(/"[^"]*"|'[^']*'/g, '')) ? 'CHAINED ' + n : n;
  return raw;
}

module.exports = { commandFor, isFamilySkillRead, normalize, rawOf };
