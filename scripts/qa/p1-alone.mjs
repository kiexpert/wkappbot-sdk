// p1-alone.mjs -- runs the paths module of the harness suite by itself, outside the suite.
import { pathToFileURL } from 'node:url';
const kih = process.cwd().replace(/\\/g, '/');
const mod = await import(pathToFileURL(kih + '/wkappbot-code/selftest-paths.mjs').href);
await mod.default({ ok: (name, cond) => console.log(`P1 a verdict ${String(name).split(' ')[0]} ${cond ? 'PASS' : 'FAIL'}`), kih });
