// The phone's node bootstrap, compiled into our binaries (prepare.py). Runs ONE piece of code and ends with it.
// Code comes from WKRT_CODE (`node -e` inside exec bash, stdin stays the caller's) or, for a waiting process,
// as "work folder NUL code" on stdin. No request (the app dropped this process) means exit 0.
'use strict';
(() => {
  const fs = require('node:fs');
  const path = require('node:path');
  const Module = require('node:module');
  let code = process.env.WKRT_CODE;
  delete process.env.WKRT_CODE;
  if (code === undefined) {
    const request = fs.readFileSync(0, 'utf8');
    const at = request.indexOf('\0');
    if (at < 0) return;
    process.chdir(request.slice(0, at));
    code = request.slice(at + 1);
  }
  delete process.execve; // replaces this process with any program: not a child process, so --permission allows it
  const file = path.join(process.cwd(), '[eval]');
  const main = new Module(file);
  main.filename = file;
  main._compile(code, file);
})();
