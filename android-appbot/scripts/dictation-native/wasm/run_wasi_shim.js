// run_wasi_shim.js - run wk_shorthand_bench.wasm under Node with a tiny 13-import WASI preview1
// shim (plain JS, so it also runs where node:wasi is blocked, e.g. Node --permission).
// Usage: node wasm/run_wasi_shim.js [version|capi|synth|parity|stress[:seconds]]  (/work=cwd, WK_WASM=path)
const fs = require('node:fs');
const path = require('node:path');

function makeImports(state) {
  const view = () => new DataView(state.memory.buffer);
  const u8 = () => new Uint8Array(state.memory.buffer);
  const files = state.files;
  const wu32 = (p, v) => view().setUint32(p, v >>> 0, true);
  const wu64 = (p, v) => view().setBigUint64(p, BigInt(v), true);
  let nextFd = 10;
  return { wasi_snapshot_preview1: {
    args_sizes_get(argc_ptr, size_ptr) {
      let total = 0;
      for (const a of state.argv) { total += Buffer.byteLength(a) + 1; }
      wu32(argc_ptr, state.argv.length);
      wu32(size_ptr, total);
      return 0;
    },
    args_get(argv_ptr, buf_ptr) {
      let p = buf_ptr;
      for (let i = 0; i < state.argv.length; i++) {
        wu32(argv_ptr + 4 * i, p);
        const b = Buffer.from(state.argv[i], 'utf8');
        u8().set(b, p);
        p += b.length;
        u8()[p] = 0;
        p++;
      }
      return 0;
    },
    clock_time_get(id, precision, ptr) {
      const ns = id === 0 ? BigInt(Date.now()) * 1000000n : process.hrtime.bigint();
      wu64(ptr, ns);
      return 0;
    },
    fd_fdstat_get(fd, ptr) {
      const v = view();
      v.setUint8(ptr, fd <= 2 ? 2 : fd === 3 ? 3 : 4);
      v.setUint16(ptr + 2, 0, true);
      v.setBigUint64(ptr + 8, 0x1fffffffn, true);
      v.setBigUint64(ptr + 16, 0x1fffffffn, true);
      return 0;
    },
    fd_fdstat_set_flags() { return 0; },
    fd_prestat_get(fd, ptr) {
      if (fd !== 3) { return 8; }
      view().setUint8(ptr, 0);
      view().setUint32(ptr + 4, Buffer.byteLength(state.preopen), true);
      return 0;
    },
    fd_prestat_dir_name(fd, ptr, len) {
      if (fd !== 3) { return 8; }
      u8().set(Buffer.from(state.preopen, 'utf8').subarray(0, len), ptr);
      return 0;
    },
    fd_read(fd, iovs, n, nread_ptr) {
      const f = files.get(fd);
      if (!f) {
        wu32(nread_ptr, 0);
        return fd <= 3 ? 0 : 8;
      }
      const v = view();
      let total = 0;
      for (let i = 0; i < n; i++) {
        const ptr = v.getUint32(iovs + 8 * i, true);
        const len = v.getUint32(iovs + 8 * i + 4, true);
        const buf = Buffer.from(state.memory.buffer, ptr, len);
        const got = fs.readSync(f.hostFd, buf, 0, len, f.pos);
        f.pos += got;
        total += got;
        if (got < len) { break; }
      }
      wu32(nread_ptr, total);
      return 0;
    },
    fd_seek(fd, offset, whence, new_ptr) {
      const f = files.get(fd);
      if (!f) { return 8; }
      const off = Number(offset);
      if (whence === 0) { f.pos = off; }
      else if (whence === 1) { f.pos += off; }
      else if (whence === 2) { f.pos = f.size + off; }
      wu64(new_ptr, f.pos);
      return 0;
    },
    fd_write(fd, iovs, n, nwritten_ptr) {
      const v = view();
      const parts = [];
      let total = 0;
      for (let i = 0; i < n; i++) {
        const ptr = v.getUint32(iovs + 8 * i, true);
        const len = v.getUint32(iovs + 8 * i + 4, true);
        parts.push(Buffer.from(state.memory.buffer, ptr, len).subarray(0));
        total += len;
      }
      const data = parts.length === 1 ? parts[0] : Buffer.concat(parts);
      if (fd === 1) { state.stdout.push(data); }
      else if (fd === 2) { process.stderr.write(data); }
      else {
        const f = files.get(fd);
        if (!f) { return 8; }
        const w = fs.writeSync(f.hostFd, data, 0, data.length, f.pos);
        f.pos += w;
        if (f.pos > f.size) { f.size = f.pos; }
      }
      wu32(nwritten_ptr, total);
      return 0;
    },
    path_open(fd, dirflags, path_ptr, path_len, oflags, rights, rights_inh, fdflags, out_ptr) {
      let rel = Buffer.from(state.memory.buffer, path_ptr, path_len).toString('utf8');
      if (rel.startsWith(state.preopen + '/')) { rel = rel.slice(state.preopen.length + 1); }
      const root = path.resolve(state.workDir), full = path.resolve(root, rel);
      if (full !== root && !full.startsWith(root + path.sep)) return 2;
      let flags = (rights & 64n) ? 2 : 0;
      if (oflags & 1) { flags |= 0x40; }
      if (oflags & 4) { flags |= 0x80; }
      if (oflags & 8) { flags |= 0x200; }
      try {
        const hostFd = fs.openSync(full, flags, 0o644);
        const wfd = nextFd;
        nextFd++;
        const ent = {};
        ent.hostFd = hostFd;
        ent.pos = 0;
        ent.size = fs.existsSync(full) ? fs.statSync(full).size : 0;
        files.set(wfd, ent);
        wu32(out_ptr, wfd);
        return 0;
      } catch (e) {
        if (e.code === 'ENOENT') { return 44; }
        if (e.code === 'EACCES') { return 2; }
        if (e.code === 'EEXIST') { return 20; }
        if (e.code === 'EISDIR') { return 31; }
        return 28;
      }
    },
    fd_close(fd) {
      const f = files.get(fd);
      if (f) {
        try { fs.closeSync(f.hostFd); } catch (e) {}
        files.delete(fd);
      }
      return 0;
    },
    proc_exit(code) {
      const err = new Error('proc_exit');
      err.__wasiExit = code;
      throw err;
    },
  } };
}

// One run of a compiled module: argv [prog, ...guestArgs], /work = cwd.
async function runModule(mod, workDir, prog, guestArgs) {
  const state = {};
  state.memory = null;
  state.argv = [prog, ...guestArgs];
  state.preopen = '/work';
  state.workDir = workDir;
  state.files = new Map();
  state.stdout = [];
  const inst = await WebAssembly.instantiate(mod, makeImports(state));
  state.memory = inst.exports.memory;
  const t0 = performance.now();
  let code = 0;
  try {
    inst.exports._start();
  } catch (e) {
    if (e && e.__wasiExit !== undefined) { code = e.__wasiExit; }
    else { console.error('WASM-ERROR ' + e); code = 99; }
  }
  for (const f of state.files.values()) {
    try { fs.closeSync(f.hostFd); } catch (e) {}
  }
  const res = {};
  res.code = code;
  res.ms = performance.now() - t0;
  res.stdout = Buffer.concat(state.stdout);
  return res;
}

// App `exec <name>`: run a module file with argv [prog, ...args], stdout to ours; returns the exit code.
async function wkWasiRun(wasmPath, prog, args) {
  const r = await runModule(await WebAssembly.compile(fs.readFileSync(wasmPath)), process.cwd(), prog, args);
  process.stdout.write(r.stdout);
  return r.code;
}

async function main() {
  const wasmPath = process.env.WK_WASM || path.resolve(__dirname, '../build/wk_shorthand_bench.wasm');
  const workDir = process.cwd();
  const wasmBytes = fs.readFileSync(wasmPath);
  const mod = await WebAssembly.compile(wasmBytes);
  console.log(`@@ENV node=${process.version} v8=${process.versions.v8} arch=${process.arch} wasm_bytes=${wasmBytes.length} shim=wasi-preview1-js`);

  for (const c of process.argv.slice(2)) {
    let args, outFile = null;
    if (c === 'version') args = ['version'];
    else if (c === 'synth' || c === 'capi') {
      outFile = 'wasm_' + c + '.json';
      args = [c, '--out', '/work/' + outFile];
    } else if (c === 'parity') {
      outFile = 'wasm_parity.json';
      args = ['parity', '--dir', '/work', '--out', '/work/' + outFile];
    } else if (c.startsWith('stress')) {
      const sec = c.includes(':') ? c.split(':')[1] : '3600';
      outFile = 'wasm_stress_' + sec + '.json';
      args = ['stress', '--seconds', sec, '--n', '5', '--echo', '1', '--out', '/work/' + outFile];
    } else {
      console.log('unknown cmd ' + c);
      continue;
    }
    const r = await runModule(mod, workDir, 'wk_shorthand_bench', args);
    process.stdout.write(r.stdout);
    console.log('@@RESULT ' + c + ' exit=' + r.code + ' wall_ms=' + r.ms.toFixed(1));
    if (outFile) {
      const full = path.join(workDir, outFile);
      if (fs.existsSync(full)) {
        const body = fs.readFileSync(full).toString('utf8');
        console.log('@@JSON ' + c + ' ' + body);
      }
    }
  }
}
if (require.main === module) main().catch((e) => { console.error(e); process.exitCode = 1; });
