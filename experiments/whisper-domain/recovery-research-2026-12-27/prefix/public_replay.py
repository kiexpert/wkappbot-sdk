"""Generate the benchmark's deterministic known-key replay from public WK15CAN2 only."""
import argparse
import hashlib
import pathlib
import random
import struct

SHA = "ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff"

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("bank", type=pathlib.Path)
    p.add_argument("output", type=pathlib.Path)
    a = p.parse_args()
    raw = a.bank.read_bytes()
    if len(raw) != 299504 or hashlib.sha256(raw).hexdigest() != SHA:
        raise ValueError("Only the exact public candidate bank is accepted")
    magic, labels, count = struct.unpack_from("<8sHH", raw)
    if (magic, labels, count) != (b"WK15CAN2", 619, 4770):
        raise ValueError("Bank header mismatch")
    rows = []
    seen = set()
    offset = 12
    for _ in range(count):
        _, label, mode, rate, n, source = struct.unpack_from("<HHBBBB", raw, offset)
        offset += 8
        codes = struct.unpack_from(f"<{n}H", raw, offset)
        offset += 2 * n
        identity = (label, mode, rate)
        if (not 0xAC00 <= label <= 0xD7A3 or mode > 1 or rate > 4
                or not 1 <= n <= 128 or not 1 <= source <= 3
                or any(code > 32767 for code in codes) or identity in seen):
            raise ValueError("Invalid bank entry")
        seen.add(identity)
        rows.append((label, codes))
    if offset != len(raw) or len({label for label, _ in rows}) != labels:
        raise ValueError("Bank count mismatch")
    replay = random.Random(91371).sample(rows, 256)
    with a.output.open("xb") as out:
        out.write(struct.pack("<II", len(rows), len(replay)))
        for label, codes in rows + replay:
            out.write(struct.pack(f"<II{len(codes)}H", label, len(codes), *codes))
    print("PUBLIC SAME-BANK REPLAY 4770 references / 256 queries; not independent recognition")

if __name__ == "__main__":
    main()
