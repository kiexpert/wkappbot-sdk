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


def self_test():
    """With no argument: an id hit is not a leak, a text hit is."""
    rows = list(hits('{"uuid":"a123456","message":{"text":"is 123456"}}', "123456"))
    assert [field for field, _ in rows] == ["uuid", "text"], rows
    assert rows[0][0] in OURS and rows[1][0] not in OURS
    [(field, _)] = list(hits("not json 123456", "123456"))
    assert field not in OURS, field  # a line that cannot be read is a leak
    print("PASS: a hit is named by its field")


if __name__ == "__main__":
    if len(sys.argv) < 3:
        self_test()
        sys.exit(0)
    for field, around in hits(sys.stdin.buffer.read().decode("utf-8", "replace"), sys.argv[1]):
        kind = "NOTE" if field in OURS else "LEAK"
        print(f"{kind}: {sys.argv[2]}: field {field}: {around!r}")
