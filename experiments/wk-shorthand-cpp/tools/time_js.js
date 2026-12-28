'use strict';
/* Time the JS reference (WKCore from wk-core.js) on the same 6x6 parity set.
 * Usage: node time_js.js <wk-core.js> <raw-dir> <out.json>
 */
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const corePath = process.argv[2];
const rawDir = process.argv[3];
const outPath = process.argv[4];
vm.runInThisContext(fs.readFileSync(corePath, 'utf8'), { filename: 'wk-core.js' });
const C = globalThis.WKCore;

const CFG = {
  baseline_echo_off: { mode: 'baseline', echoShadow: false },
  baseline_echo_on: { mode: 'baseline', echoShadow: true, echoWinMax: 0.22, echoWaveThr: 0.90 },
  lattice2_echo_off: { mode: 'lattice', nWords: 2, echoShadow: false },
  lattice3_echo_off: { mode: 'lattice', nWords: 3, echoShadow: false },
  lattice5_echo_off: { mode: 'lattice', nWords: 5, echoShadow: false },
  lattice5_echo_on: { mode: 'lattice', nWords: 5, echoShadow: true, echoWinMax: 0.22, echoWaveThr: 0.90 },
};
const SAMPLES = ['train_clean', 'train_tau140', 'vowel_a170', 'train_long70', 'real_clip_0', 'real_clip_1'];

function loadRaw(file) {
  const b = fs.readFileSync(path.join(rawDir, file));
  return new Int16Array(b.buffer.slice(b.byteOffset, b.byteOffset + b.byteLength));
}

let totalMs = 0, totalAudio = 0;
const runs = [];
for (const name of SAMPLES) {
  const pcm = loadRaw(name + '.raw');
  for (const cname of Object.keys(CFG)) {
    let bestMs = null, acc = 0;
    const nHops = Math.floor(pcm.length / 160);
    for (let rep = 0; rep < 3; rep++) {
      const runner = new C.LatticeRunner(CFG[cname]);
      const t0 = process.hrtime.bigint();
      for (let h = 0; h < nHops; h++) runner.step(pcm, h * 160);
      const ms = Number(process.hrtime.bigint() - t0) / 1e6;
      runner.finalize();
      acc = runner.met.accepted;
      if (bestMs === null || ms < bestMs) bestMs = ms;
    }
    const ms = bestMs;
    totalMs += ms;
    totalAudio += pcm.length / 16000;
    runs.push({ sample: name, config: cname, compute_ms: +ms.toFixed(3),
      rtf: +(ms / 1000 / (pcm.length / 16000)).toFixed(6), accepted: acc });
    console.log(`JS ${name.padEnd(13)} ${cname.padEnd(19)} acc=${String(acc).padStart(4)} compute=${ms.toFixed(3).padStart(9)}ms`);
  }
}
const out = { schema: 'wk-shorthand-js-timing-v1', runs: runs.length,
  total_compute_ms: +totalMs.toFixed(3), audio_total_s: +totalAudio.toFixed(3),
  avg_rtf: +(totalMs / 1000 / totalAudio).toFixed(6), runs_detail: runs };
fs.writeFileSync(outPath, JSON.stringify(out, null, 2));
console.log(`JS total ${totalMs.toFixed(2)} ms over ${totalAudio.toFixed(2)}s audio -> avg RTF ${out.avg_rtf}`);
