"""Says where a made-up secret sits in one file: stdin is the file, argv[1] the secret, argv[2] its name.
A hit inside an id or hash field is a NOTE (digits of a hash); a hit anywhere else is a LEAK."""
import json
import sys

OURS = {"uuid", "parentUuid", "sessionId", "argsSha256"}


def walk(value, field):
    if isinstance(value, dict):
        for key, inner in value.items():
            yield from walk(inner, key)
    elif isinstance(value, list):
        for inner in value:
            yield from walk(inner, field)
    else:
        yield field, str(value)


def hits(data, secret):
    for line in data.splitlines():
        if secret not in line:
            continue
        try:
            pairs = list(walk(json.loads(line), "?"))
        except ValueError:
            pairs = [("(not JSON)", line)]
        for field, text in pairs:
            at = text.find(secret)
            if at >= 0:
                yield field, text[max(0, at - 12):at + len(secret) + 12]


if __name__ == "__main__":
    for field, around in hits(sys.stdin.buffer.read().decode("utf-8", "replace"), sys.argv[1]):
        kind = "NOTE" if field in OURS else "LEAK"
        print(f"{kind}: {sys.argv[2]}: field {field}: {around!r}")
