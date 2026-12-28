// Like the first probe, with the last read or the close made slow, as a scanner does. Prints whether the pipeline
// settles while the file is still open, and what a remove leaves in the folder then.
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import zlib from 'node:zlib';
import { pipeline } from 'node:stream/promises';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
console.log(process.version, os.release());
const real = { read: fs.read, close: fs.close, open: fs.open };
for (const slow of ['nothing', 'second read', 'close']) {
  for (const size of [200, 300000]) {
    for (const waitClose of [false, true]) {
      const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'closeprobe-'));
      const file = path.join(dir, 'a.tgz');
      fs.writeFileSync(file, zlib.gzipSync(Buffer.alloc(size, 65), { level: 0 }));
      let reads = 0;
      const own = { open: real.open, read: (...a) => (++reads > 1 && slow === 'second read' ? setTimeout(() => real.read(...a), 300) : real.read(...a)), close: (fd, cb) => (slow === 'close' ? setTimeout(() => real.close(fd, cb), 300) : real.close(fd, cb)) };
      const src = fs.createReadStream(file, { fs: own });
      let why = '';
      try { await pipeline(src, zlib.createGunzip(), async (s) => { for await (const c of s) throw new Error('refused'); }); } catch (e) { why = e.message; }
      const open = !src.closed;
      if (waitClose && open) await new Promise((r) => src.once('close', r));
      let removed = 'ok';
      const t0 = performance.now();
      try { fs.rmSync(file, { recursive: true, force: true, maxRetries: 3, retryDelay: 100 }); } catch (e) { removed = e.code; }
      const took = (performance.now() - t0).toFixed(0);
      const now = fs.readdirSync(dir).length;
      await sleep(700);
      console.log(`slow ${slow}, ${size} bytes, close awaited ${waitClose}: settled "${why}" with the file ${open ? 'OPEN' : 'closed'} | remove ${removed} in ${took} ms | names left ${now}, later ${fs.readdirSync(dir).length}`);
    }
  }
}
