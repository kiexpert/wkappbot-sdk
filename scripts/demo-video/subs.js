// Writes the subtitles from the recorder's own scene stamps (no hand timing): qa-video.vtt (WebVTT, the player's
// track) and a .srt twin for burning in.  node subs.js <stamps.json> <out dir>
const fs = require('fs'), path = require('path');
const st = JSON.parse(fs.readFileSync(process.argv[2], 'utf8')), out = process.argv[3];
const ts = (s, sep) => { const ms = Math.round(s * 1000), h = Math.floor(ms / 3600000), m = Math.floor(ms / 60000) % 60, x = Math.floor(ms / 1000) % 60;
  return String(h).padStart(2, '0') + ':' + String(m).padStart(2, '0') + ':' + String(x).padStart(2, '0') + sep + String(ms % 1000).padStart(3, '0'); };
// a long cue is split into lines of about 40 characters at spaces, for a readable two-line subtitle
const wrap = (t) => { const w = t.split(' '), lines = ['']; w.forEach((x) => { if ((lines[lines.length - 1] + ' ' + x).trim().length > 40) lines.push(x); else lines[lines.length - 1] = (lines[lines.length - 1] + ' ' + x).trim(); }); return lines.join('\n'); };
let vtt = 'WEBVTT\n\n', srt = '';
st.scenes.forEach((s, i) => {
  vtt += s.id + '\n' + ts(s.start, '.') + ' --> ' + ts(s.end, '.') + '\n' + wrap(s.text) + '\n\n';
  srt += (i + 1) + '\n' + ts(s.start, ',') + ' --> ' + ts(s.end, ',') + '\n' + wrap(s.text) + '\n\n';
});
fs.writeFileSync(path.join(out, 'qa-video.vtt'), vtt);
fs.writeFileSync(path.join(out, 'qa-video.srt'), srt);
console.log('STATE subtitles ' + st.scenes.length + ' cues');
