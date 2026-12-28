// Batch eSpeak-NG WASM IPA helper: reads a word list (one per line), prints JSON.
// Usage: node r12_ipa.mjs <words.txt> <out.json>
import ESpeakNG from '../rank15-expansion/node_modules/espeak-ng/dist/espeak-ng.js';
import fs from 'node:fs';

const [inFile, outFile] = process.argv.slice(2);
if (!inFile || !outFile) {
  console.error('usage: node r12_ipa.mjs <words.txt> <out.json>');
  process.exit(2);
}
const words = fs.readFileSync(inFile, 'utf8').split('\n').map((s) => s.trim()).filter(Boolean);
const out = {};
let done = 0;
for (const w of words) {
  let s = '';
  try {
    await ESpeakNG({
      arguments: ['--ipa', '-q', '-v', 'en-us', w],
      print: (t) => { s += t; },
      printErr: () => {},
    });
  } catch (e) {
    s = '';
  }
  out[w] = s.trim();
  done++;
  if (done % 100 === 0) console.error('ipa', done, '/', words.length);
}
fs.writeFileSync(outFile, JSON.stringify(out, null, 1));
console.error('wrote', outFile, Object.keys(out).length);
