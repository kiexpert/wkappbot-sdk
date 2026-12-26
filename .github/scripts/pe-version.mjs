// Prints FileVersion and ProductVersion from a Windows executable's version resource; exit 1 without a FileVersion.
// Usage: node pe-version.mjs <file.exe>
import fs from 'node:fs';
import path from 'node:path';

const align = n => (n + 3) & ~3;

// The RT_VERSION (type 16) resource bytes of a PE file, or null.
export function versionResource(b) {
  if (b.length < 64 || b.toString('latin1', 0, 2) !== 'MZ') return null;
  const pe = b.readUInt32LE(0x3c);
  if (b.toString('latin1', pe, pe + 4) !== 'PE\0\0') return null;
  const nsec = b.readUInt16LE(pe + 6), optSize = b.readUInt16LE(pe + 20), opt = pe + 24;
  const dirs = opt + (b.readUInt16LE(opt) === 0x20b ? 112 : 96);
  const rsrcRva = b.readUInt32LE(dirs + 2 * 8);
  if (!rsrcRva) return null;
  const offset = rva => {
    for (let i = 0; i < nsec; i++) {
      const s = opt + optSize + i * 40, va = b.readUInt32LE(s + 12), size = Math.max(b.readUInt32LE(s + 8), b.readUInt32LE(s + 16));
      if (rva >= va && rva < va + size) return rva - va + b.readUInt32LE(s + 20);
    }
    throw new Error('resource address outside every section');
  };
  const root = offset(rsrcRva);
  let dir = root;
  for (let level = 0; level < 3; level++) { // type 16 -> first name -> first language
    const n = b.readUInt16LE(dir + 12) + b.readUInt16LE(dir + 14);
    let next = null;
    for (let i = 0; i < n; i++) {
      const e = dir + 16 + i * 8;
      if (level === 0 && b.readUInt32LE(e) !== 16) continue;
      next = b.readUInt32LE(e + 4);
      break;
    }
    if (next === null) return null;
    dir = root + (next & 0x7fffffff);
  }
  const at = offset(b.readUInt32LE(dir));
  return b.subarray(at, at + b.readUInt32LE(dir + 4));
}

// String values of the first StringTable in a VS_VERSIONINFO block.
export function versionStrings(res) {
  const out = {};
  const walk = (start, depth) => {
    const len = res.readUInt16LE(start), valueLen = res.readUInt16LE(start + 2), text = res.readUInt16LE(start + 4) === 1;
    if (!len) return 0;
    let k = start + 6;
    while (k + 1 < res.length && res.readUInt16LE(k)) k += 2;
    const key = res.toString('utf16le', start + 6, k);
    const value = align(k + 2);
    if (depth === 3) { // VS_VERSION_INFO / StringFileInfo / table / String
      if (!(key in out)) out[key] = res.toString('utf16le', value, value + valueLen * 2).replace(/\0.*$/s, '');
      return len;
    }
    if (depth === 1 && key !== 'StringFileInfo') return len;
    for (let child = align(value + valueLen * (text ? 2 : 1)); child + 6 <= start + len;) {
      const n = walk(child, depth + 1);
      if (!n) break;
      child = align(child + n);
    }
    return len;
  };
  walk(0, 0);
  return out;
}

if (process.argv[1] && path.basename(process.argv[1]) === 'pe-version.mjs') {
  const file = process.argv[2];
  const res = versionResource(fs.readFileSync(file));
  const v = res ? versionStrings(res) : {};
  console.log(`${path.basename(file)} FileVersion=${v.FileVersion ?? ''} ProductVersion=${v.ProductVersion ?? ''}`);
  if (!v.FileVersion) { console.log(`${path.basename(file)} has no file version`); process.exit(1); }
}
