// Writes a small gzip file, reads it through gunzip, stops in the middle, removes it, and prints when its name is gone.
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import zlib from 'node:zlib';
import { pipeline } from 'node:stream/promises';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
console.log(process.version, os.release());
for (const mode of ['refused', 'read to the end', 'refused, close awaited']) {
  for (let n = 1; n <= 5; n++) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'closeprobe-'));
    const file = path.join(dir, 'a.tgz');
    await new Promise((r) => { const out = fs.createWriteStream(file, { mode: 0o600 }); out.on('close', r); out.end(zlib.gzipSync(Buffer.alloc(4096, 65))); });
    const src = fs.createReadStream(file);
    let closedAt = null;
    const t0 = performance.now();
    const ms = () => (performance.now() - t0).toFixed(1);
    src.on('close', () => { closedAt = ms(); });
    try { await pipeline(src, zlib.createGunzip(), async (s) => { for await (const c of s) if (mode !== 'read to the end') throw new Error('refused'); }); } catch (e) { /* expected */ }
    const atSettle = `settled ${ms()} closed=${src.closed} fd=${src.fd}`;
    if (mode.endsWith('awaited') && !src.closed) await new Promise((r) => src.once('close', r));
    let removed = 'ok';
    try { fs.rmSync(file, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 }); } catch (e) { removed = e.code; }
    const seen = [fs.readdirSync(dir).length];
    for (const wait of [5, 20, 100, 500, 2000]) { if (!seen.at(-1)) break; await sleep(wait); seen.push(fs.readdirSync(dir).length); }
    console.log(`${mode} #${n}: ${atSettle} | remove ${removed} | names left at once and after 5,20,100,500,2000 ms: ${seen.join(',')} | read closed at ${closedAt}`);
  }
}
