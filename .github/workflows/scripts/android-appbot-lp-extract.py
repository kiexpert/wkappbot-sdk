#!/usr/bin/env python3
"""Copies one logical partition out of an Android system image (GPT disk with a `super` partition).

usage: android-appbot-lp-extract.py SYSTEM.img NAME OUT   (with no arguments it does nothing)
"""
import struct
import sys


def main(src, name, out):
    f = open(src, "rb")

    def at(off, n):
        f.seek(off)
        return f.read(n)

    # GPT: find the "super" partition
    entries, count, size = struct.unpack_from("<QII", at(512, 92), 72)
    base = None
    for i in range(count):
        entry = at(entries * 512 + i * size, size)
        if entry[56:].decode("utf-16-le").rstrip("\0") == "super":
            base = struct.unpack_from("<Q", entry, 32)[0] * 512
    if base is None:
        raise SystemExit("no super partition")
    # liblp metadata: geometry at 4096 (two copies), then the first metadata slot
    meta = base + 4096 + 2 * 4096
    header = at(meta, 256)
    if struct.unpack_from("<I", header)[0] != 0x414C5030:
        raise SystemExit("no logical partition metadata")
    tables = meta + struct.unpack_from("<I", header, 8)[0]
    parts = struct.unpack_from("<III", header, 80)
    extents = struct.unpack_from("<III", header, 92)
    for i in range(parts[1]):
        part = at(tables + parts[0] + i * parts[2], parts[2])
        if part[:36].rstrip(b"\0").decode() != name:
            continue
        first, number = struct.unpack_from("<II", part, 40)
        with open(out, "wb") as o:
            for x in range(first, first + number):
                sectors, _, target = struct.unpack_from("<QIQ", at(tables + extents[0] + x * extents[2], extents[2]))
                left, pos = sectors * 512, base + target * 512
                while left:
                    block = at(pos, min(left, 1 << 20))
                    if not block:
                        raise SystemExit("the image ends early")
                    o.write(block)
                    pos += len(block)
                    left -= len(block)
        return
    raise SystemExit("no partition " + name)


if __name__ == "__main__":
    if len(sys.argv) != 4:
        print("usage: %s SYSTEM.img NAME OUT (nothing done)" % sys.argv[0])
        sys.exit(0)
    main(*sys.argv[1:])
