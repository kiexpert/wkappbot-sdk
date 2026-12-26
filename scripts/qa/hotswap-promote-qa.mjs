// Windows cases for the safe .new.exe promotion, driven through the launcher's MCP proxy.
// Run by .github/workflows/hotswap-promote-qa-1211b.yml from the repo root.  --selftest runs anywhere.
import fs from 'node:fs';
import path from 'node:path';
import { sleep, spawnNet, pidsOf, parseTasklist } from './win-proc.mjs';

const say = s => console.log(s);
export const count = (lines, re) => lines.filter(l => re.test(l)).length;

if (process.argv.includes('--selftest')) {
  const { default: assert } = await import('node:assert/strict');
  assert.equal(count(['[x] WARN wkappbot-core.new.exe is not a valid exe', 'ok'], /WARN .*not a valid exe/i), 1);
  assert.equal(count(['warn nothing'], /WARN .*not a valid exe/i), 0);   // failing control
  assert.deepEqual(parseTasklist('"wkappbot-core.exe","42","Console","1","1,000 K"\r\n'), [42]);
  assert.deepEqual(parseTasklist('INFO: No tasks are running which match the specified criteria.\r\n'), []);
  say('selftest PASS');
  process.exit(0);
}

const bin = path.resolve('bin');
const at = n => path.join(bin, n);
const has = n => fs.existsSync(at(n));
let fail = 0;
const p = spawnNet(at('wkappbot.exe'), ['mcp'], { stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
const log = [];
let pending = '';
p.stderr.setEncoding('utf8');
p.stderr.on('data', d => { const parts = (pending + d).split('\n'); pending = parts.pop(); log.push(...parts.map(l => l.trimEnd())); });
p.stdout.resume();
p.stdin.on('error', () => {});
p.on('error', e => { say(`cannot start wkappbot mcp: ${e.message}`); process.exit(1); });
p.stdin.write('{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"qa","version":"1"}}}\r\n');
await sleep(8000);
const cores = () => pidsOf('wkappbot-core').join(',');
say(`core pids at start: ${cores()}`);
// (c) corrupt .new.exe: no swap, one WARN, old core stays alive
const pid0 = cores();
fs.writeFileSync(at('wkappbot-core.new.exe'), Buffer.alloc(200000, 7));
for (let i = 0; i < 20 && count(log, /WARN .*not a valid exe/i) < 1; i++) await sleep(1000);
const warn = count(log, /WARN .*not a valid exe/i);
if (warn >= 1 && has('wkappbot-core.exe') && !has('wkappbot-core.exe.bak') && cores() === pid0) say(`CASE corrupt-new-exe-no-swap PASS (warn lines: ${warn})`);
else { say(`CASE corrupt-new-exe-no-swap FAIL warn=${warn} bak=${has('wkappbot-core.exe.bak')} pids=${cores()} was=${pid0}`); fail++; }
try { fs.rmSync(at('wkappbot-core.new.exe'), { force: true }); } catch { /* the next case reports it */ }
// (b) a complete exe written twice within 1 s: one swap
fs.copyFileSync(at('wkappbot-core.exe'), at('stage.tmp'));
fs.copyFileSync(at('stage.tmp'), at('wkappbot-core.new.exe'));
await sleep(400);
try { fs.copyFileSync(at('stage.tmp'), at('wkappbot-core.new.exe')); } catch (e) { say(`second write: ${e.message}`); }
await sleep(12000);
const promoted = count(log, /wkappbot-core.new.exe promoted/i);
say(`promoted lines: ${promoted}; swap lines: ${count(log, /HOT-SWAP/i)}`);
log.filter(l => /HOT-SWAP/i.test(l)).slice(0, 12).forEach(l => say(`  ${l}`));
if (promoted === 1) say('CASE double-write-one-swap PASS'); else { say(`CASE double-write-one-swap FAIL (${promoted})`); fail++; }
if (has('wkappbot-core.exe.bak') && !has('wkappbot-core.new.exe')) say('CASE valid-new-exe-promoted-with-bak PASS');
else { say(`CASE valid-new-exe-promoted-with-bak FAIL (bak=${has('wkappbot-core.exe.bak')} new=${has('wkappbot-core.new.exe')})`); fail++; }
if (has('wkappbot-core.exe')) say('CASE exe-still-present PASS'); else { say('CASE exe-still-present FAIL'); fail++; }
say(`core pids at end: ${cores()}`);
p.kill();
say(`FAILS=${fail}`);
process.exit(fail);
