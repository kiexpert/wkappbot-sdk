"""Data-safety rows for the exec shell: random and non-UTF-8 bytes must come out as they went in (GNU bash is the reference).

A backend gives put(name, bytes), run(source) -> {"exitCode", ...} and get(name) -> bytes or None; its HOME holds the files.
Run directly with no arguments it does nothing; `android_appbot_wksh_bytes.py /bin/bash` checks the expected values on real bash.
"""
import os
import random
import subprocess
import sys
import tempfile


def fixtures():
    rnd = random.Random(20261224)
    every = bytes(range(256)) * 16
    anything = bytes(rnd.getrandbits(8) for _ in range(65536))  # NUL included
    lines = bytearray()
    while len(lines) < 8192:
        line = bytes(rnd.choice([b for b in range(1, 256) if b != 10]) for _ in range(rnd.randrange(1, 90)))
        lines += line + b"\n"
    word = bytes(rnd.choice([b for b in range(1, 256) if b != 10]) for _ in range(200))
    return {"every.bin": every, "any.bin": anything, "lines.bin": bytes(lines), "word.bin": word}


F = fixtures()
FIRST = F["lines.bin"].split(b"\n")[0]
READ_LOOP = """while IFS= read -r line; do printf '%s\\n' "$line"; done"""

# name, source (writes the file `out`), the bytes `out` must hold
ROWS = [
    ("cat to a file", "cat every.bin any.bin > out", F["every.bin"] + F["any.bin"]),
    ("cat from stdin", "cat < any.bin > out", F["any.bin"]),
    ("pipes through builtins and programs", "cat any.bin | cat | /system/bin/toybox cat | cat > out", F["any.bin"]),
    ("read one line", r"""IFS= read -r x < lines.bin; printf '%s\n' "$x" > out""", FIRST + b"\n"),
    ("while read from a file", READ_LOOP + " < lines.bin > out", F["lines.bin"]),
    ("while read from a pipe", "cat lines.bin | " + READ_LOOP + " > out", F["lines.bin"]),
    ("awk prints its lines", "awk '{print}' lines.bin > out", F["lines.bin"]),
    ("awk from a pipe", "cat lines.bin | awk '{print $0}' > out", F["lines.bin"]),
    ("variables", r"""x=$(cat word.bin); y=$x; printf %s "$y$x" > out""", F["word.bin"] * 2),
    ("command substitution", r"""printf %s "$(cat lines.bin)" > out""", F["lines.bin"].rstrip(b"\n")),
    ("printf escapes", r"""printf '\xff\376\000A\200' > out""", b"\xff\xfe\x00A\x80"),
    ("printf %b and ANSI quoting", r"""printf '%b' '\xfd\0374' > out; printf %s $'\xfb\372' >> out""", b"\xfd\xfc\xfb\xfa"),
    ("echo -ne", r"""echo -ne '\xff\x80\xc0' > out""", b"\xff\x80\xc0"),
    ("here string", r"""x=$(cat word.bin); cat <<< "$x" > out""", F["word.bin"] + b"\n"),
    ("bytes as a program argument", r"""x=$(cat word.bin); /system/bin/toybox printf %s "$x" > out""", F["word.bin"]),
    ("bytes in the environment", r"""X=$(cat word.bin) /system/bin/toybox printenv X > out""", F["word.bin"] + b"\n"),
]


def run_rows(backend, row):
    """Calls row(name, check) for every data row; check() returns None or what is wrong."""
    for name, content in F.items():
        backend.put(name, content)
    for name, source, expect in ROWS:
        def check(source=source, expect=expect):
            answer = backend.run('cd "$HOME" || exit 9; rm -f out; ' + source)
            got = backend.get("out")
            if got != expect:
                at = next((i for i, (a, b) in enumerate(zip(got or b"", expect)) if a != b), min(len(got or b""), len(expect)))
                return "exit %s: %s bytes, expected %d, first difference at byte %d" % (
                    answer.get("exitCode"), "no" if got is None else len(got), len(expect), at)
        row("bytes: " + name, check)


class Local:
    """The shell run directly on this machine."""

    def __init__(self, shell, env=None):
        self.shell = shell
        self.home = tempfile.mkdtemp()
        self.env = dict(env or {"PATH": os.environ["PATH"]}, HOME=self.home, TMPDIR=self.home)

    def put(self, name, content):
        with open(os.path.join(self.home, name), "wb") as f:
            f.write(content)

    def get(self, name):
        try:
            with open(os.path.join(self.home, name), "rb") as f:
                return f.read()
        except OSError:
            return None

    def run(self, source):
        done = subprocess.run([self.shell, "-c", source], cwd=self.home, env=self.env, stdin=subprocess.DEVNULL,
                              capture_output=True, timeout=120)
        return {"exitCode": done.returncode, "stdout": done.stdout, "stderr": done.stderr}


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print("usage: %s SHELL (nothing run)" % os.path.basename(sys.argv[0]))
        sys.exit(0)
    bad = []

    def plain_row(name, check):
        problem = check()
        print("%s %s%s" % ("FAIL" if problem else "PASS", name, ": " + problem if problem else ""))
        if problem:
            bad.append(name)

    run_rows(Local(sys.argv[1], {"PATH": os.environ["PATH"], "LC_ALL": "C"}), plain_row)
    sys.exit(1 if bad else 0)
