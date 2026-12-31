// The phone's node bootstrap, compiled into our binaries (prepare.py). Runs ONE piece of code and ends with it.
// Code comes from WKRT_CODE (`node -e` inside exec bash, stdin stays the caller's) or, for a waiting process,
// as "work folder NUL code" on stdin. No request (the app dropped this process) means exit 0.
'use strict';
(() => {
  const fs = require('node:fs');
  const path = require('node:path');
  const Module = require('node:module');
  const { fileURLToPath } = require('node:url');
  let code = process.env.WKRT_CODE;
  delete process.env.WKRT_CODE;
  // A script file: the app names its absolute path and its arguments (each preceded by ^A, see ExecTool.encodeArgs).
  const scriptFile = process.env.WKRT_FILE;
  const scriptArgs = process.env.WKRT_ARGV;
  delete process.env.WKRT_FILE;
  delete process.env.WKRT_ARGV;
  if (code === undefined) {
    const request = fs.readFileSync(0, 'utf8');
    const at = request.indexOf('\0');
    if (at < 0) return;
    process.chdir(request.slice(0, at));
    code = request.slice(at + 1);
  }
  // The system roots as one PEM file (SSL_CERT_FILE, set by the app): node's default store cannot read the folder.
  const caFile = process.env.SSL_CERT_FILE;
  const tls = require('node:tls');
  if (caFile && typeof tls.setDefaultCACertificates === 'function') {
    tls.setDefaultCACertificates(fs.readFileSync(caFile, 'utf8').match(/-----BEGIN CERTIFICATE-----[\s\S]*?-----END CERTIFICATE-----/g) || []);
  }
  // child_process on the phone: programs start through the app's broker (ProcBroker.kt), as _wkproc.py does for python3.
  // Only the asynchronous forms exist: a socket cannot be waited on synchronously, so the sync forms throw and name the async form.
  const childProcess = (() => {
    const net = require('node:net');
    const EventEmitter = require('node:events');
    const { PassThrough, Writable } = require('node:stream');
    const SHELL = '/system/bin/sh';
    const TOO_LONG = "the program's output is longer than 64 KiB, the most the phone passes back";
    const syncForm = (sync, asyncForm) => () => {
      throw new Error(`child_process.${sync} is not available on the phone: use the asynchronous child_process.${asyncForm}`);
    };
    function spawn(file, args, options) {
      if (!Array.isArray(args)) { options = args; args = []; }
      options = options || {};
      const words = [String(file), ...args.map(String)];
      const argv = options.shell ? [SHELL, '-c', words.join(' ')] : words;
      const child = new EventEmitter();
      const stdout = new PassThrough(), stderr = new PassThrough();
      const chunks = [];
      let started = false, done = false, socket = null;
      child.pid = undefined; child.exitCode = null; child.signalCode = null; child.killed = false;
      child.stdout = stdout; child.stderr = stderr;
      child.stdin = new Writable({
        write(chunk, enc, cb) {
          if (started) return cb(Object.assign(new Error('the input must be written before the program starts'), { code: 'EPIPE' }));
          chunks.push(Buffer.from(chunk, enc)); cb();
        },
      });
      const fail = (error) => {
        if (done) return; done = true;
        stdout.end(); stderr.end();
        if (socket) socket.destroy();
        child.emit('error', error);
      };
      const finish = (code, signal, out, err, cut) => {
        if (done) return; done = true;
        if (out.length) stdout.write(out);
        if (err.length) stderr.write(err);
        stdout.end(); stderr.end();
        child.exitCode = code; child.signalCode = signal;
        if (cut) child.emit('error', new Error(TOO_LONG));
        child.emit('exit', code, signal);
        child.emit('close', code, signal);
      };
      const handle = (msg) => {
        if (msg.refused !== undefined) return fail(new Error(String(msg.refused)));
        if (msg.started) return;
        if (msg.error !== undefined) return fail(new Error(String(msg.error)));
        const bytes = (name) => (msg[name + 'Base64'] !== undefined ? Buffer.from(msg[name + 'Base64'], 'base64') : Buffer.from(String(msg[name] ?? ''), 'utf8'));
        const out = bytes('stdout'), err = bytes('stderr');
        const cut = !!(msg.stdoutTruncated || msg.stderrTruncated);
        if (msg.timedOut) return finish(null, 'SIGTERM', out, err, cut);
        const code = msg.exitCode ?? -1;
        if (code === 127 && argv[0] !== SHELL && new RegExp(`(^|: )${argv[0].replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}: (not found|No such file or directory)\\s*$`, 'm').test(err.toString('utf8'))) {
          return fail(Object.assign(new Error(`spawn ${argv[0]} ENOENT`), { code: 'ENOENT', path: argv[0] }));
        }
        finish(code, null, out, err, cut);
      };
      setImmediate(() => {
        if (done) return;
        started = true;
        const address = process.env.WK_PROC;
        if (!address) return fail(new Error('starting programs is not available here'));
        const request = { argv, cwd: path.resolve(options.cwd ? String(options.cwd) : process.cwd()), env: {}, input: null };
        for (const [k, v] of Object.entries(options.env || {})) if (process.env[k] !== String(v)) request.env[k] = String(v);
        if (chunks.length) request.input = Buffer.concat(chunks).toString('utf8');
        let buffer = '';
        socket = net.createConnection({ path: '\0' + address });
        socket.setEncoding('utf8');
        socket.on('connect', () => socket.write(JSON.stringify(request) + '\n'));
        socket.on('data', (text) => {
          buffer += text;
          for (let at = buffer.indexOf('\n'); at >= 0 && !done; at = buffer.indexOf('\n')) {
            const line = buffer.slice(0, at); buffer = buffer.slice(at + 1);
            handle(JSON.parse(line));
          }
        });
        socket.on('error', (e) => fail(new Error(`the app stopped answering: ${e.message}`)));
        socket.on('close', () => fail(new Error('the app stopped answering')));
      });
      child.kill = (signal = 'SIGTERM') => {
        if (done) return false;
        child.killed = true;
        done = true;
        if (socket) socket.destroy();
        stdout.end(); stderr.end();
        child.signalCode = signal;
        child.emit('exit', null, signal);
        child.emit('close', null, signal);
        return true;
      };
      return child;
    }
    function collect(child, cmd, callback) {
      let out = '', err = '', once = false;
      const end = (error) => { if (!once) { once = true; callback(error, out, err); } };
      child.stdout.on('data', (d) => { out += d; });
      child.stderr.on('data', (d) => { err += d; });
      child.on('error', (e) => end(e));
      child.on('close', (code, signal) => {
        if (code === 0 && !signal) return end(null);
        end(Object.assign(new Error(`Command failed: ${cmd}\n${err}`), { code, killed: false, signal, cmd, stdout: out, stderr: err }));
      });
      return child;
    }
    const exec = (command, options, callback) => {
      if (typeof options === 'function') { callback = options; options = {}; }
      const child = spawn(SHELL, ['-c', String(command)], { ...(options || {}), shell: false });
      return collect(child, String(command), callback || (() => {}));
    };
    const execFile = (file, args, options, callback) => {
      if (typeof args === 'function') { callback = args; args = []; options = {}; }
      else if (!Array.isArray(args)) { callback = options; options = args; args = []; }
      if (typeof options === 'function') { callback = options; options = {}; }
      const child = spawn(file, args, options || {});
      return collect(child, [file, ...args].join(' '), callback || (() => {}));
    };
    return {
      spawn, exec, execFile,
      spawnSync: syncForm('spawnSync', 'spawn'), execSync: syncForm('execSync', 'exec'),
      execFileSync: syncForm('execFileSync', 'execFile'), fork: syncForm('fork', 'spawn'),
    };
  })();
  const realLoad = Module._load;
  Module._load = function (request, parent, isMain) {
    return request === 'child_process' || request === 'node:child_process' ? childProcess : realLoad.apply(this, arguments);
  };
  // Worker threads (--allow-worker). A Worker may name its own Node flags, which would drop --permission, and it starts
  // without this bootstrap. So every Worker is made here: from a code string only, with this process's flags, and with
  // this same guard run in it first. workerGuard is also sent into each Worker as text, so it uses nothing from outside.
  // Everything is read and frozen before any caller code runs.
  function workerGuard(flagsJson) {
    const wt = require('node:worker_threads');
    const Module = require('node:module');
    const Real = wt.Worker;
    const { parse, stringify } = JSON;
    const { construct } = Reflect;
    const refuse = (what) => { throw new Error(`${what} is refused on the phone`); };
    const source = `(${workerGuard})(${stringify(flagsJson)});\n`;
    const Guarded = new Proxy(Real, {
      construct(target, args, newTarget) {
        const code = args[0];
        const options = { ...args[1] };
        if (typeof code !== 'string' || options.eval !== true) refuse('a Worker from a file or URL (pass code with eval: true)');
        options.eval = true;
        options.execArgv = parse(flagsJson);
        return construct(target, [source + 'eval(' + stringify(code) + ');', options], newTarget);
      },
    });
    const fixed = (object, name, value) => Object.defineProperty(object, name, { value, writable: false, configurable: false, enumerable: true });
    fixed(Real.prototype, 'constructor', Guarded);
    fixed(wt, 'Worker', Guarded);
    // a loader-hooks thread would be a second way to start code outside this guard
    fixed(Module, 'register', () => refuse('module.register'));
    // In a Worker, only built-in modules load: no file was judged for it.
    if (!wt.isMainThread) {
      const resolveFile = Module._resolveFilename;
      fixed(Module, '_resolveFilename', function (request, ...rest) {
        if (!Module.isBuiltin(request)) refuse(`require('${request}') in a Worker`);
        return resolveFile.call(this, request, ...rest);
      });
      Module.registerHooks({
        resolve(specifier, context, nextResolve) {
          const resolved = nextResolve(specifier, context);
          if (!String(resolved.url).startsWith('node:')) refuse(`'${specifier}' in a Worker`);
          return resolved;
        },
      });
    }
    Module.syncBuiltinESMExports();
  }

  // The local files the app judged (ExecModules.kt): absolute path -> the exact text that the gate saw.
  const modulesJson = process.env.WKRT_MODULES;
  delete process.env.WKRT_MODULES;
  const judged = new Map();
  if (modulesJson !== undefined) for (const m of JSON.parse(modulesJson)) judged.set(m.path, m.text);
  // A relative require is served only from the judged files, in node's order: the path, then .js, then .cjs.
  const judgedPath = (request, parent) => {
    if (!request.startsWith('./') && !request.startsWith('../')) return undefined;
    if (!parent || typeof parent.filename !== 'string') return undefined;
    const base = path.resolve(path.dirname(parent.filename), request);
    return [base, base + '.js', base + '.cjs'].find((p) => judged.has(p));
  };
  delete process.execve; // replaces this process with any program: not a child process, so --permission allows it
  // Only built-in modules and judged local files load: any other file or package would load without the gate having judged its text.
  const resolve = Module._resolveFilename;
  Module._resolveFilename = function (request, parent, ...rest) {
    if (!Module.isBuiltin(request)) {
      const hit = judgedPath(request, parent);
      if (hit !== undefined) return hit;
      throw new Error(`require('${request}') is refused on the phone: only built-in modules load, a local file is not judged`);
    }
    return resolve.call(this, request, parent, ...rest);
  };
  // The judged text replaces the file on disk for every judged path.
  const loadJs = Module._extensions['.js'];
  Module._extensions['.js'] = function (module, filename) {
    if (judged.has(filename)) return module._compile(judged.get(filename), filename);
    return loadJs.call(this, module, filename);
  };
  // import() and ESM loads do not pass through _resolveFilename, so the same rule runs in a resolve hook that
  // covers both loaders. Without the hook API nothing can be judged, so the bootstrap refuses to run at all.
  if (typeof Module.registerHooks !== 'function') {
    process.stderr.write('node: this runtime cannot block local imports; nothing was run\n');
    process.exitCode = 1;
    return;
  }
  Module.registerHooks({
    resolve(specifier, context, nextResolve) {
      const resolved = nextResolve(specifier, context);
      if (String(resolved.url).startsWith('node:')) return resolved;
      // A require() of a judged file is served from its judged text by the .js loader below. An import() is never served
      // from disk, so only the require condition passes a judged file here.
      const requireCall = Array.isArray(context.conditions) && context.conditions.includes('require');
      if (requireCall && String(resolved.url).startsWith('file:') && judged.has(fileURLToPath(resolved.url))) return resolved;
      throw new Error(`'${specifier}' is refused on the phone: only built-in modules load, a local file is not judged`);
    },
  });
  workerGuard(JSON.stringify(process.execArgv));
  let file = path.join(process.cwd(), '[eval]');
  if (scriptFile !== undefined) {
    file = scriptFile;
    const args = scriptArgs === undefined ? [] : scriptArgs.split('\u0001').slice(1);
    process.argv = [process.argv[0], file, ...args];
  }
  const main = new Module(file);
  main.filename = file;
  main.paths = [];
  main._compile(code, file);
})();
