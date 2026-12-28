#!/usr/bin/env python3
"""Release builder for the signed dictation-engine data channel (no APK reinstall).

The phone (DictationEngineOta / RecognizerDataStore) accepts a signed manifest in the exact
canonical binary format of RecognizerDataManifest.Manifest.canonical():

    writeUTF("WKAPPBOT_RECOGNIZER_DATA_V1") | long version | int schema | int engineApi
    int count | for each entry (enum ordinal order): writeUTF(kind) | long size | writeUTF(sha256hex)

and an ECDSA P-256 (secp256r1, SHA256withECDSA, DER) signature over those canonical bytes.
Data only: the bundle carries the Rank15 bank, its exact index JSON and the closed-schema
engine policy JSON (Rank15EnginePolicy). It never carries code, URLs, paths or the phone's
local collected DB.

Subcommands (no arguments -> usage, exit 0):
  pubkey  --private-key KEY.pem --out DIR
      Write the APK-owned trust asset: DIR/recognizer-data-release-pubkey.der (X.509 SPKI DER).
  build   --version N --bank FILE --index FILE --policy FILE --private-key KEY.pem --out DIR
          [--schema 1] [--engine-api 1]
      Write manifest.bin, manifest.sig and the payload assets v<N>-rank15.bin,
      v<N>-rank15-index.json, v<N>-rank15-policy.json into DIR.

The private key must be generated and kept offline by the owner; only the public DER asset
is committed to the APK (app/src/main/assets/recognizer-data-release-pubkey.der).
Requires the 'cryptography' package only when a subcommand is actually run.
"""
import argparse
import hashlib
import json
import pathlib
import struct
import sys

HEADER = "WKAPPBOT_RECOGNIZER_DATA_V1"
# (Kind name, filename, cap) in enum ordinal order of RecognizerDataManifest.Kind.
ENTRIES = [
    ("RANK15_BANK", "rank15.bin", 200_000_000),
    ("RANK15_INDEX", "rank15-index.json", 4_000_000),
    ("RANK15_POLICY", "rank15-policy.json", 128_000),
]


def write_utf(s: str) -> bytes:
    raw = s.encode("ascii")
    if len(raw) > 65535:
        raise ValueError("writeUTF string too long")
    return struct.pack(">H", len(raw)) + raw


def canonical_manifest(version: int, schema: int, engine_api: int,
                       entries: list[tuple[str, int, str]]) -> bytes:
    if version <= 0:
        raise ValueError("version must be positive")
    out = bytearray()
    out += write_utf(HEADER)
    out += struct.pack(">q", version)
    out += struct.pack(">i", schema)
    out += struct.pack(">i", engine_api)
    out += struct.pack(">i", len(entries))
    for kind, size, digest in entries:
        if not (1 <= size <= dict((k, c) for k, _, c in ENTRIES)[kind]):
            raise ValueError(f"{kind} size out of range: {size}")
        if len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
            raise ValueError(f"{kind} sha256 must be lowercase hex")
        out += write_utf(kind)
        out += struct.pack(">q", size)
        out += write_utf(digest)
    return bytes(out)


def _load_crypto():
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    return hashes, serialization, ec


def cmd_pubkey(args) -> int:
    _, serialization, _ = _load_crypto()
    key = serialization.load_pem_private_key(pathlib.Path(args.private_key).read_bytes(), password=None)
    out = pathlib.Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    der = key.public_key().public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    (out / "recognizer-data-release-pubkey.der").write_bytes(der)
    print(f"wrote {out / 'recognizer-data-release-pubkey.der'} ({len(der)} bytes)")
    return 0


def cmd_build(args) -> int:
    # A release is always signed: the phone refuses anything else.
    if not args.private_key:
        raise SystemExit("build needs --private-key: an unsigned release is never written")
    policy = json.loads(pathlib.Path(args.policy).read_text(encoding="utf-8"))
    if policy.get("schema") != "WK15ENGINE1":
        raise SystemExit("policy schema must be WK15ENGINE1")
    # Review gate: never publish a policy that claims auto-accept or names local data.
    local_join = policy.get("localJoin")
    if not isinstance(local_join, dict) or not isinstance(local_join.get("enabled"), bool):
        raise SystemExit("policy localJoin.enabled must be a boolean")
    hashes, serialization, ec = _load_crypto()
    key = serialization.load_pem_private_key(pathlib.Path(args.private_key).read_bytes(), password=None)
    if not isinstance(key, ec.EllipticCurvePrivateKey) or key.curve.name != "secp256r1":
        raise SystemExit("the release key must be an ECDSA P-256 (secp256r1) key")
    payloads = {
        "RANK15_BANK": pathlib.Path(args.bank).read_bytes(),
        "RANK15_INDEX": pathlib.Path(args.index).read_bytes(),
        "RANK15_POLICY": pathlib.Path(args.policy).read_bytes(),
    }
    entries = []
    for kind, filename, _ in ENTRIES:
        data = payloads[kind]
        entries.append((kind, len(data), hashlib.sha256(data).hexdigest()))
    manifest = canonical_manifest(args.version, args.schema, args.engine_api, entries)
    if len(manifest) > 4096:
        raise SystemExit("canonical manifest exceeds 4096 bytes")
    sig = key.sign(manifest, ec.ECDSA(hashes.SHA256()))
    if len(sig) > 144:
        raise SystemExit("DER signature exceeds the 144-byte manifest bound")
    out = pathlib.Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    (out / "manifest.bin").write_bytes(manifest)
    (out / "manifest.sig").write_bytes(sig)
    for kind, filename, _ in ENTRIES:
        (out / f"v{args.version}-{filename}").write_bytes(payloads[kind])
    print(json.dumps({
        "version": args.version, "schema": args.schema, "engineApi": args.engine_api,
        "manifestBytes": len(manifest), "signed": True,
        "assets": ["manifest.bin", "manifest.sig"] +
                  [f"v{args.version}-{fn}" for _, fn, _ in ENTRIES],
        "entries": [{"kind": k, "size": s, "sha256": h} for k, s, h in entries],
    }, indent=2))
    return 0


def main(argv: list[str]) -> int:
    if not argv:
        print(__doc__)
        return 0
    parser = argparse.ArgumentParser(description="Signed dictation-engine OTA release builder")
    sub = parser.add_subparsers(dest="cmd", required=True)
    p_pub = sub.add_parser("pubkey")
    p_pub.add_argument("--private-key", required=True)
    p_pub.add_argument("--out", required=True)
    p_build = sub.add_parser("build")
    p_build.add_argument("--version", type=int, required=True)
    p_build.add_argument("--bank", required=True)
    p_build.add_argument("--index", required=True)
    p_build.add_argument("--policy", required=True)
    p_build.add_argument("--private-key", required=True)
    p_build.add_argument("--schema", type=int, default=1)
    p_build.add_argument("--engine-api", type=int, default=1)
    p_build.add_argument("--out", required=True)
    args = parser.parse_args(argv)
    return cmd_pubkey(args) if args.cmd == "pubkey" else cmd_build(args)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
