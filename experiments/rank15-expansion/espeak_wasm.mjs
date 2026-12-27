// espeak-ng WASM (npm espeak-ng@1.0.2, GPL-3.0-or-later) single-utterance synthesizer.
// Usage: node espeak_wasm.mjs <voice> <text> [speed=160] [pitch=50]
// Writes the WAV produced by `espeak-ng -w out.wav` to stdout (binary). No audio is
// written to disk by this helper; the caller pipes it through ffmpeg in memory.
import ESpeakNG from './node_modules/espeak-ng/dist/espeak-ng.js';

const [voice, text, speed = '160', pitch = '50'] = process.argv.slice(2);
if (!voice || !text) {
  process.stderr.write('usage: node espeak_wasm.mjs <voice> <text> [speed=160] [pitch=50]\n');
  process.exit(2);
}
let log = '';
try {
  const mod = await ESpeakNG({
    arguments: ['-v', voice, '-s', speed, '-p', pitch, '-w', '/out.wav', text],
    print: (s) => { log += s + '\n'; },
    printErr: (s) => { log += s + '\n'; },
  });
  const data = mod.FS.readFile('/out.wav');
  process.stdout.write(Buffer.from(data));
} catch (e) {
  process.stderr.write('synthesis failed: ' + e.message + '\n' + log + '\n');
  process.exit(1);
}
