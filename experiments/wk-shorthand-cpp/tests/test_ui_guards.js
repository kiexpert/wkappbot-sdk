// Runs loadSample and startMic of the local tool page against stubs (no browser, no packages).
'use strict';
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const html = fs.readFileSync(path.join(__dirname, '../../../tools/wk-shorthand-local/wk-shorthand-local.html'), 'utf8');
function cut(from, to) {
  const a = html.indexOf(from), b = html.indexOf(to, a);
  if (a < 0 || b < 0) throw new Error('not found in the page: ' + from);
  return html.slice(a, b);
}
const code = 'var loadToken = 0; var liveBuf = new Int16Array(0); var liveLen = 0;\n' +
  cut('async function loadSample(', '// ------------------------------------------------------------------ microphone') +
  cut('function startMic(', 'function stopMic(');

function page(rejectRate) {
  const stopped = [];
  const statuses = [];
  class AudioContext {
    constructor(opt) { this.sampleRate = (opt && opt.sampleRate) || 48000; this.destination = {}; }
    createMediaStreamSource() {
      if (rejectRate(this.sampleRate)) throw new Error('NotSupportedError');
      return { connect() {} };
    }
    createScriptProcessor() { return { connect() {} }; }
    createGain() { return { gain: {}, connect() {} }; }
    close() {}
  }
  const node = { textContent: '', hidden: false, disabled: false };
  const box = {
    S: { rec: null, params: {} }, SR: 16000, window: { AudioContext },
    C: { makeSyntheticSample: () => ({ pcm: new Int16Array(320), label: 'sample' }) },
    LinearResampler: function () {}, buildRunner: () => ({}), cancelAnalysis() {}, analyzeAndRender: async () => {},
    updateSourceInfo() {}, updateMicUI() {}, renderKPIs() {}, requestDraw() {}, setProgress() {},
    setStatus: (s) => statuses.push(s), $: () => node, pad2: String, fmtDur: String,
    setTimeout, setInterval: () => 0,
  };
  vm.createContext(box);
  vm.runInContext(code, box);
  const stream = { getTracks: () => [{ stop: () => stopped.push(true) }] };
  return { box, stream, stopped, statuses };
}

(async () => {
  let failed = 0;
  const check = (ok, what) => { console.log((ok ? 'PASS: ' : 'FAIL: ') + what); if (!ok) failed++; };

  const a = page(() => false);
  const pending = a.box.loadSample('x');
  a.box.startMic(a.stream);
  await pending;
  check(a.box.S.sourceKind === 'mic', 'a load still pending when recording starts does not replace the recording');

  const b = page((rate) => rate === 16000);
  try { b.box.startMic(b.stream); } catch (e) { /* the check below reports it */ }
  check(!!b.box.S.rec, 'a browser that refuses the 16 kHz context records at its own rate');

  const c = page(() => true);
  let threw = false;
  try { c.box.startMic(c.stream); } catch (e) { threw = true; }
  check(!threw && c.stopped.length === 1 && !c.box.S.rec && c.statuses.length > 0,
    'a mic that cannot be connected is released and said so');
  process.exit(failed ? 1 : 0);
})();
