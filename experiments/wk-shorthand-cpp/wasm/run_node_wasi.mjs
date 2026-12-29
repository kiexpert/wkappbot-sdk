// run_node_wasi.mjs - run build/wk_shorthand_bench.wasm under Node's built-in node:wasi (Node 24).
// Usage: node wasm/run_node_wasi.mjs <host-dir> [bench args...]
//   <host-dir> is preopened at /work. WK_WASM overrides the wasm path.
import { WASI } from 'node:wasi';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import path from 'node:path';

const here = path.dirname(fileURLToPath(import.meta.url));
const wasmPath = process.env.WK_WASM || path.resolve(here, '../build/wk_shorthand_bench.wasm');
const hostDir = path.resolve(process.argv[2]);
const wasi = new WASI({
  version: 'preview1',
  args: ['wk_shorthand_bench', ...process.argv.slice(3)],
  env: {},
  preopens: { '/work': hostDir },
  returnOnExit: true,
});
const mod = await WebAssembly.compile(await readFile(wasmPath));
const inst = await WebAssembly.instantiate(mod, wasi.getImportObject());
const t0 = performance.now();
const code = wasi.start(inst);
console.error(`[run_node_wasi] node ${process.version} exit=${code} wall_ms=${(performance.now() - t0).toFixed(1)}`);
process.exitCode = code ?? 0;
