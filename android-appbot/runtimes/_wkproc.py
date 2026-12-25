"""subprocess on the phone: python3 starts no program itself, it asks the app (ProcBroker.kt).

The app judges the whole command, with its folder, environment and input, like `exec bash -c`, runs it, and answers
with the output once it has ended. So there are no live pipes. prepare.py makes subprocess and asyncio.subprocess
use what is here.
"""
import os
import subprocess as _sp
import sys

_TOO_LONG = "the program's output is longer than 64 KiB, the most the phone passes back"
_LIVE = ("live pipes are not available on the phone: use communicate() or subprocess.run, "
         "which give the whole output when the program has ended")


def _started_with():
    """The environment this process was started with, which the app's programs get anyway."""
    with open("/proc/self/environ", "rb") as f:
        entries = f.read().split(b"\0")
    return dict(os.fsdecode(e).split("=", 1) for e in entries if b"=" in e)


class _NoPipe:
    closed = False

    def _refuse(self, *args, **kwargs):
        raise OSError(_LIVE)

    read = readline = readlines = write = writelines = flush = fileno = __iter__ = __next__ = _refuse

    def close(self):
        pass


class Popen:
    def __init__(self, args, bufsize=-1, executable=None, stdin=None, stdout=None, stderr=None, preexec_fn=None,
                 close_fds=True, shell=False, cwd=None, env=None, universal_newlines=None, startupinfo=None,
                 creationflags=0, restore_signals=True, start_new_session=False, pass_fds=(), *, user=None, group=None,
                 extra_groups=None, encoding=None, errors=None, text=None, umask=-1, pipesize=-1, process_group=None):
        if executable or preexec_fn or pass_fds or user is not None or group is not None or extra_groups:
            raise PermissionError("executable, preexec_fn, pass_fds, user and group are not available on the phone")
        self.args = args
        if isinstance(args, (str, bytes, os.PathLike)):
            argv = [os.fsdecode(args)]
        else:
            argv = [os.fsdecode(a) for a in args]
        if shell:
            argv = ["/system/bin/sh", "-c"] + argv
        if cwd is not None:
            try:
                os.stat(cwd)
            except FileNotFoundError:
                raise
            except OSError:
                pass  # what may be looked at is the gate's and the shell's business
        # the program whose absence raises FileNotFoundError; a shell's script names its own commands
        script = len(argv) == 3 and argv[1] == "-c" and os.path.basename(argv[0]) in ("sh", "bash")
        self._program = None if script else argv[0]
        base = _started_with()
        wanted = os.environ if env is None else env
        changed = {os.fsdecode(k): os.fsdecode(v) for k, v in wanted.items()}
        self._request = {"argv": argv, "cwd": os.path.abspath(os.fsdecode(cwd) if cwd is not None else os.getcwd()),
                         "env": {k: v for k, v in changed.items() if base.get(k) != v}, "input": None}
        self._address = base.get("WK_PROC")
        self._text = bool(text or universal_newlines or encoding or errors)
        self._encoding, self._errors = encoding or "utf-8", errors or "strict"
        self._to_out, self._to_err = stdout, stderr
        self._in = stdin
        self.stdin = _NoPipe() if stdin == _sp.PIPE else None
        self.stdout = _NoPipe() if stdout == _sp.PIPE else None
        self.stderr = _NoPipe() if stderr == _sp.PIPE else None
        self.pid = 0
        self.returncode = None
        self._socket = None
        self._buffer = b""
        self._output = self._error = b""
        if stdin != _sp.PIPE:  # with a pipe the input arrives at communicate(), and the app must judge it too
            given = stdin.read() if hasattr(stdin, "read") else None
            self._start(given)

    def _start(self, data):
        import json
        import socket
        if data is not None:
            try:
                self._request["input"] = data if isinstance(data, str) else bytes(data).decode("utf-8")
            except UnicodeDecodeError:
                raise ValueError("input that is not UTF-8 text cannot be passed to a program on the phone") from None
        if not self._address:
            raise PermissionError("starting programs is not available here")
        self._socket = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self._socket.connect("\0" + self._address)
        self._socket.sendall(json.dumps(self._request).encode() + b"\n")
        first = self._line(None)
        if "refused" in first:
            self._hang_up(-9)
            raise PermissionError(first["refused"])

    def _line(self, timeout):
        import json
        import time
        end = None if timeout is None else time.monotonic() + timeout
        while b"\n" not in self._buffer:
            self._socket.settimeout(None if end is None else max(end - time.monotonic(), 0.001))
            try:
                got = self._socket.recv(65536)
            except TimeoutError:
                raise _sp.TimeoutExpired(self.args, timeout) from None
            if not got:
                raise OSError("the app stopped answering")
            self._buffer += got
        line, self._buffer = self._buffer.split(b"\n", 1)
        return json.loads(line)

    def _hang_up(self, code):
        if self._socket is not None:
            self._socket.close()
            self._socket = None
        if self.returncode is None:
            self.returncode = code

    def _deliver(self, to, data, own):
        """Where the script did not ask to capture: its own stream, a file of its, or nowhere (DEVNULL)."""
        if to is None:
            own.flush()
            to = getattr(own, "buffer", own)
        if isinstance(to, int):
            while to >= 0 and data:
                data = data[os.write(to, data):]
            return
        try:
            fd = to.fileno()
        except (AttributeError, OSError):
            to.write(data if "b" in getattr(to, "mode", "b") else data.decode("utf-8"))
        else:
            to.flush()
            self._deliver(fd, data, own)

    def _finish(self, timeout):
        import base64
        if self.returncode is not None:
            return
        if self._socket is None:
            self._start(None)
        result = self._line(timeout)
        if "error" in result:
            self._hang_up(-9)
            raise OSError(result["error"])
        out, err = (base64.b64decode(result[n + "Base64"]) if n + "Base64" in result else result.get(n, "").encode()
                    for n in ("stdout", "stderr"))
        out_cut, err_cut = result.get("stdoutTruncated"), result.get("stderrTruncated")
        if self._to_err == _sp.STDOUT:
            out, err, out_cut, err_cut = out + err, b"", out_cut or err_cut, False
        code = -9 if result.get("timedOut") else result.get("exitCode", -1)
        self._hang_up(code)
        if code == 127 and self._program is not None and self._not_found(err or out):
            raise FileNotFoundError(2, "No such file or directory", self._program)
        for to, data, cut, own in ((self._to_out, out, out_cut, sys.stdout), (self._to_err, err, err_cut, sys.stderr)):
            if to in (_sp.DEVNULL, _sp.STDOUT):
                continue
            if cut and to is not None:  # captured: a short result must not pass for the whole one
                raise OSError(_TOO_LONG)
            if to != _sp.PIPE:
                self._deliver(to, data, own)
            if cut:
                sys.stderr.write("\n[" + _TOO_LONG + "; the rest was cut]\n")
        self._output, self._error = out, err

    def _not_found(self, said):
        """The shell's own words for "there is no such program", about the program that was asked for."""
        import re
        pattern = r"(?:^|: )%s: (?:(?:inaccessible or |command )?not found|No such file or directory)\s*$"
        return re.search(pattern % re.escape(self._program), said.decode("utf-8", "replace"), re.M) is not None

    def _read(self, data):
        if not self._text:
            return data
        return data.decode(self._encoding, self._errors).replace("\r\n", "\n").replace("\r", "\n")

    def communicate(self, input=None, timeout=None):
        if self.returncode is None and self._socket is None:
            self._start(input)
        self._finish(timeout)
        return (self._read(self._output) if self._to_out == _sp.PIPE else None,
                self._read(self._error) if self._to_err == _sp.PIPE else None)

    def wait(self, timeout=None):
        self._finish(timeout)
        return self.returncode

    def poll(self):
        if self.returncode is None and self._socket is not None:
            import select
            if b"\n" in self._buffer or select.select([self._socket], [], [], 0)[0]:
                self._finish(None)
        return self.returncode

    def kill(self):
        self._hang_up(-9)

    terminate = kill

    def send_signal(self, sig):
        self._hang_up(-int(sig))

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        if exc[0] is None:
            self.wait()
        else:
            self.kill()


class _AsyncProcess:
    def __init__(self, process):
        self._process = process
        self.pid = process.pid
        self.stdin, self.stdout, self.stderr = process.stdin, process.stdout, process.stderr

    @property
    def returncode(self):
        return self._process.returncode

    async def communicate(self, input=None):
        import asyncio
        return await asyncio.get_running_loop().run_in_executor(None, self._process.communicate, input)

    async def wait(self):
        import asyncio
        return await asyncio.get_running_loop().run_in_executor(None, self._process.wait)

    def kill(self):
        self._process.kill()

    terminate = kill


async def create_subprocess_exec(program, *args, stdin=None, stdout=None, stderr=None, limit=None, **kwds):
    return _AsyncProcess(Popen([program, *args], stdin=stdin, stdout=stdout, stderr=stderr, **kwds))


async def create_subprocess_shell(cmd, stdin=None, stdout=None, stderr=None, limit=None, **kwds):
    return _AsyncProcess(Popen(cmd, shell=True, stdin=stdin, stdout=stdout, stderr=stderr, **kwds))
