"""Reproducible append-only WK15OBS1 archive. No DB writes, training or accepted labels.

Usage: python append_human.py --base DIR --manifest JSONL --output DIR
No arguments: reconstruct the exact legacy bytes from the bundled archive and
verify the complete current asset and manifest's human row provenance.
"""
import argparse
import collections
import hashlib
import json
import math
import struct
from pathlib import Path
from urllib.parse import urlparse

LEGACY_SHA = "a9c7ceaa93fdc41cd54cd5f8de9fdbaa7deb31669374e15f121894ab7c14803f"
MANIFEST_SHA = "cc9bcae825d0c0c2b3a7a3bdba6aed0d57f6556a08859af03c83f1ccf84a1af9"
BANK_SHA = "ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff"
ASSET, METADATA = "rank15-observations-v1.bin", "rank15-observations-v1.json"
INDEX = "review-bundle-index-v1.json"
HEADER = b"WK15OBS1"
LINK = struct.Struct("<IHHHBBBBdd32s")
BASE_ROWS, BASE_OBJECTS = 962, 894
SOURCE_HUMAN, GALLERY, DIAGNOSTIC, UNVERIFIED = 1, 1, 4, 6


def sha(b):
    return hashlib.sha256(b).hexdigest()


def parse(raw):
    if len(raw) < 12 or raw[:8] != HEADER:
        raise ValueError("header")
    objects, count = struct.unpack_from("<HH", raw, 8)
    pos = 12
    keys = []
    for _ in range(objects):
        n = raw[pos]
        if not 1 <= n <= 128:
            raise ValueError("object length")
        data = raw[pos + 1:pos + 1 + n * 2]
        if not valid_codes(data):
            raise ValueError("rank code")
        keys.append(data)
        pos += 1 + n * 2
    if len(set(keys)) != objects or len(raw) - pos != count * LINK.size:
        raise ValueError("invalid keys or rows")
    rows = [raw[pos + i * LINK.size:pos + (i + 1) * LINK.size] for i in range(count)]
    for i, r in enumerate(rows):
        row = LINK.unpack(r)
        if row[0] != i + 1 or row[3] >= len(keys):
            raise ValueError("ordinal or code index")
    return keys, rows


def valid_codes(data):
    if not data or len(data) % 2 or len(data) > 256:
        return False
    return all(v < 32768 and len({(v >> j) & 7 for j in range(0, 15, 3)}) == 5
               for (v,) in struct.iter_unpack("<H", data))


def encode(keys, rows):
    return HEADER + struct.pack("<HH", len(keys), len(rows)) + b"".join(
        bytes([len(k) // 2]) + k for k in keys) + b"".join(rows)


def reconstruct_legacy(raw):
    keys, rows = parse(raw)
    legacy = encode(keys[:BASE_OBJECTS], rows[:BASE_ROWS])
    if sha(legacy) != LEGACY_SHA:
        raise ValueError("legacy prefix not preserved byte-exactly")
    return legacy


def append(legacy, manifest):
    if sha(legacy) != LEGACY_SHA or sha(manifest) != MANIFEST_SHA:
        raise ValueError("unpinned input")
    keys, rows = parse(legacy)
    if len(keys) != BASE_OBJECTS or len(rows) != BASE_ROWS:
        raise ValueError("legacy counts")
    lookup = {k: i for i, k in enumerate(keys)}
    human = [json.loads(line) for line in manifest.splitlines() if line]
    assert len(human) == 100 and len({r["sha256"] for r in human}) == 100
    provenance = []
    for r in human:
        extra = json.loads(r["extra"])
        cp = r["codepoint"]
        source = urlparse(extra["source_url"])
        assert r["source"] == "wikimedia-commons-human" and r["lang"] == "ko"
        assert r["mode"] == "normal" and r["canonical_id"] == 0
        assert r["label"] == chr(cp) and 0xac00 <= cp <= 0xd7a3
        assert extra["source_license"] == "CC BY-SA 4.0" and extra["author_group"] == "HappyMidnight"
        assert source.scheme == "https" and source.hostname == "commons.wikimedia.org"
        assert extra["auto_accept"] == 0 and extra["verified_lexical_hits"] is None
        assert extra["noise_status"] == "estimated_not_verified"
        assert extra["scope"] == "HUMAN_FILENAME_LABEL_NOT_INDEPENDENT_ASR_GOLD"
        rate, observed = float(r["rate_requested"]), float(r["rate_observed"])
        assert math.isfinite(observed) and observed > 0
        role = GALLERY if extra["role"] == "reference_candidate" else DIAGNOSTIC
        assert (role == GALLERY and rate in (1., 1.25, 2.)) or (
            role == DIAGNOSTIC and rate in (1.5, 3.) and extra["role"] == "speed_query_same_recording")
        code = bytes.fromhex(r["frames_blob_hex"])
        assert len(code) == 2 * r["code_count"] and valid_codes(code) and sha(code) == r["frames_sha256"]
        pcm = bytes.fromhex(r["pcm_sha256"])
        assert len(pcm) == 32 and any(pcm)
        if code not in lookup:
            lookup[code] = len(keys)
            keys.append(code)
        ordinal = len(rows) + 1
        rows.append(LINK.pack(ordinal, cp, 0, lookup[code], SOURCE_HUMAN, role, 0,
                              UNVERIFIED, rate, observed, pcm))
        # All original metadata, including tags/attribution, retained in the
        # existing JSON companion; only duplicate code payload is omitted.
        record = {k: v for k, v in r.items() if k != "frames_blob_hex"}
        record["archive_ordinal"] = ordinal
        record["archive_role"] = "human_gallery_candidate" if role == GALLERY else "human_speed_diagnostic"
        provenance.append(record)
    assert len(keys) == 994 and len(rows) == 1062
    assert collections.Counter(LINK.unpack(r)[5] for r in rows[BASE_ROWS:]) == {GALLERY: 60, DIAGNOSTIC: 40}
    raw = encode(keys, rows)
    assert reconstruct_legacy(raw) == legacy
    return raw, provenance


def counts(raw):
    keys, rows = parse(raw)
    link = [LINK.unpack(r) for r in rows]
    labels = {r[1] for r in link}
    human_labels = {r[1] for r in link[BASE_ROWS:]}
    grouped = collections.defaultdict(set)
    for r in link:
        grouped[r[3]].add(r[1])
    return dict(labels=len(labels), observations=len(link), unique_code_objects=len(keys),
                duplicate_code_links=len(link) - len(keys),
                ambiguous_cross_label_objects=sum(len(v) > 1 for v in grouped.values()),
                human_labels=len(human_labels), human_observations=100,
                human_reference_candidates=60, human_speed_diagnostics=40,
                human_canonical_mappings=0)


def metadata(base_meta, raw, provenance):
    m = dict(base_meta)
    m.update(counts(raw))
    m.update(scope="SYNTHETIC_AND_PUBLIC_HUMAN_REVIEW_ARCHIVE_ONLY",
             sha256=sha(raw), size=len(raw), legacy_archive_sha256=LEGACY_SHA,
             legacy_observation_count=BASE_ROWS, legacy_code_object_count=BASE_OBJECTS,
             legacy_label_count=399, source_observation_counts=[962, 100],
             archive_only_links=264, legacy_archive_only_links=164, synthetic_pcm_hashes_only=False,
             human_pcm_hashes_only=True, human_manifest_sha256=MANIFEST_SHA,
             human_derivative_license="CC BY-SA 4.0",
             human_license_url="https://creativecommons.org/licenses/by-sa/4.0/",
             human_attribution="HappyMidnight; Wikimedia Commons source URLs and exact source hashes per row",
             human_derivative_changes="Extracted Rank15 code sequences; 80 time-stretched variants; filename labels unverified",
             human_rows=provenance,
             split_policy="Legacy exact review uses only 798 original synthetic reference links; "
                          "164 legacy archival and all 100 human links excluded. Explicit human candidate lookup "
                          "uses only 60 filename-labelled gallery rows; 40 same-recording speed queries are diagnostic only. "
                          "No active/decode/autoaccept/source-label confirmation or independent test claim.")
    m["source_models"] = list(base_meta["source_models"]) + ["Wikimedia Commons HappyMidnight CC BY-SA 4.0; human filename labels"]
    status = dict(base_meta["status_counts"])
    status["1|gallery|0|unverified_source_label"] = 60
    status["1|diagnostic|0|unverified_source_label"] = 40
    m["status_counts"] = status
    return m


def updated_index(old, raw):
    index = json.loads(json.dumps(old))
    section = next(s for s in index["sections"] if s["id"] == "rank15-observations-v1")
    section.update(labels=counts(raw)["labels"], archival_observations=264, total_observations=1062,
                   legacy_observations=962, human_reference_candidates=60, human_speed_diagnostics=40,
                   scope="synthetic and public human review archive; human candidate lookup separate; no active matcher or autoaccept")
    return index


def verify_current(directory, manifest):
    raw = (directory / ASSET).read_bytes()
    legacy = reconstruct_legacy(raw)
    expected, provenance = append(legacy, manifest)
    assert expected == raw, "rebuild differs"
    m = json.loads((directory / METADATA).read_text())
    assert m["sha256"] == sha(raw) and m["size"] == len(raw)
    assert m["human_rows"] == provenance and m["human_manifest_sha256"] == MANIFEST_SHA
    assert m["legacy_archive_sha256"] == LEGACY_SHA
    assert all(m[k] == v for k, v in counts(raw).items())
    assert m["auto_accept"] == m["private_user_rows"] == m["raw_audio_rows"] == 0
    assert sha((directory / "rank15-public-syllables-v2.bin").read_bytes()) == BANK_SHA
    index = json.loads((directory / INDEX).read_text())
    assert index == updated_index(index, raw)
    print("PASS: original 962 links/894 objects byte-exact, human 100/100 original observations exact, no canonical mappings")
    print(json.dumps(counts(raw), sort_keys=True))


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--base", type=Path)
    p.add_argument("--manifest", type=Path)
    p.add_argument("--output", type=Path)
    a = p.parse_args()
    root = Path(__file__).resolve().parents[2]
    directory = root / "android-appbot/app/src/main/assets/dictation-candidates"
    manifest = (a.manifest or root / "experiments/wkhush-human-tempo-review/pool-append-100.jsonl").read_bytes()
    if a.base is None and a.output is None:
        verify_current(directory, manifest)
        return
    if a.base is None or a.output is None:
        p.error("--base and --output must be specified together")
    assert a.base.resolve() != a.output.resolve()
    raw, provenance = append((a.base / ASSET).read_bytes(), manifest)
    m = metadata(json.loads((a.base / METADATA).read_text()), raw, provenance)
    index = updated_index(json.loads((a.base / INDEX).read_text()), raw)
    a.output.mkdir(parents=True, exist_ok=True)
    (a.output / ASSET).write_bytes(raw)
    (a.output / METADATA).write_text(json.dumps(m, indent=2, ensure_ascii=False, sort_keys=True) + "\n")
    (a.output / INDEX).write_text(json.dumps(index, indent=2, ensure_ascii=False) + "\n")
    print(sha(raw), len(raw), counts(raw))


if __name__ == "__main__":
    main()
