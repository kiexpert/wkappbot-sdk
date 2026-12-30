"""Rank15 experimental expansion core.

Source-level Python port of the existing RetrySoundCode rank15 sketch
(`experiments/pronunciation-rank15-subset/rank15_subset.py`, itself a port of
`RetrySoundCode.sketch` from SDK commit 3715d97235e2372d28a6c08c7ccfc0fbd2ff3eac).
The original WK15CAN2 bank is never modified; this module only reads it and
builds separate experimental artifacts.

Rank15 encoding (unchanged): a 16-bit little-endian code holds five 3-bit band
indices (bits 14..0, most significant digit = strongest band). Each index is one
of 8 bands over 70..11197 Hz. Codes come from 512-sample Hann frames, 160-sample
hop, at most 128 decimated frames; frames whose total power < N*1e-6 are skipped.
"""
import hashlib
import math
import struct

try:
    import numpy as np
except ImportError:  # numpy is only needed by sketch() and the batch DTW helpers
    np = None

N, HOP, MAX_CODES = 512, 160, 128
EDGES = (70, 1021, 1397, 1699, 2647, 3557, 4919, 7507, 11197)
RATES = ('1', '1.5', '2', '3', '4')
ATEMPO = {'1': '', '1.5': 'atempo=1.5', '2': 'atempo=2',
          '3': 'atempo=2,atempo=1.5', '4': 'atempo=2,atempo=2'}
MODE_INDEX = {'normal': 0, 'whisper_variant': 1}
VOICES = {'normal': 'ko', 'whisper_variant': 'ko+whisper'}
CAN2_SHA = 'ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff'
CAN2_SIZE = 299504
OBS1_SHA = 'a9c7ceaa93fdc41cd54cd5f8de9fdbaa7deb31669374e15f121894ab7c14803f'
OBS1_SIZE = 117034

def _require_numpy():
    if np is None:
        raise RuntimeError('numpy is required for the rank15 sketch and batch DTW helpers')


_BAND = [next((b for b in range(8) if EDGES[b] <= i * 16000.0 / N < EDGES[b + 1]), -1)
         for i in range(N // 2 + 1)]
POWER_FLOOR = N * 1e-6
if np is not None:
    HANN = np.array([.5 - .5 * math.cos(2 * math.pi * i / (N - 1)) for i in range(N)], dtype=np.float64)
    BAND_BINS = [np.array([i for i, b in enumerate(_BAND) if b == k], dtype=np.int64) for k in range(8)]
    POPCOUNT = np.array([i.bit_count() for i in range(32768)], dtype=np.uint8)
else:  # no-arg import check (e.g. script self-test on a runner without numpy)
    HANN = BAND_BINS = POPCOUNT = None

# Elementary grade-1 basic Hangul table: 19 initials x 21 vowels x (no coda + 7
# representative codas ㄱ ㄴ ㄷ ㄹ ㅁ ㅂ ㅇ; Unicode coda indices 1,4,7,8,16,17,21).
REP_CODAS = (1, 4, 7, 8, 16, 17, 21)
REP_CODA_CHARS = ('ㄱ', 'ㄴ', 'ㄷ', 'ㄹ', 'ㅁ', 'ㅂ', 'ㅇ')
BASIC_TABLE = [chr(0xAC00 + (i * 21 + j) * 28 + k)
               for i in range(19) for j in range(21) for k in (0,) + REP_CODAS]
CV_TABLE = [chr(0xAC00 + (i * 21 + j) * 28) for i in range(19) for j in range(21)]
ALL_MODERN = [chr(0xAC00 + i) for i in range(11172)]


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def syllable_parts(ch):
    """Return (initial index 0..18, vowel index 0..20, coda index 0..27)."""
    x = ord(ch) - 0xAC00
    return x // (21 * 28), (x // 28) % 21, x % 28


def valid_code(code):
    if not 0 <= code <= 32767:
        return False
    seen = 0
    for shift in (12, 9, 6, 3, 0):
        bit = 1 << ((code >> shift) & 7)
        if seen & bit:
            return False
        seen |= bit
    return True


def valid_sequence(codes):
    return 1 <= len(codes) <= 128 and all(valid_code(c) for c in codes)


def sketch(pcm):
    """rank15 sketch of signed 16-bit LE mono 16 kHz PCM -> list[int] codes.

    Identical arithmetic to the repository port (Hann-windowed 512-point FFT,
    power floor, top-5 ranked band indices packed as 15 bits). Uses NumPy's
    float64 rFFT; parity with the pure-Python radix-2 port is exercised by the
    `parity` evaluation check.
    """
    _require_numpy()
    if len(pcm) % 2 or len(pcm) < 1024:
        raise ValueError('invalid pcm')
    x = np.frombuffer(pcm, dtype='<i2').astype(np.float64) / 32768.0
    frames = (len(x) - N) // HOP + 1
    step = (frames + MAX_CODES - 1) // MAX_CODES
    codes = []
    for f in range(0, frames, step):
        seg = x[f * HOP:f * HOP + N]
        if float(np.dot(seg, seg)) < POWER_FLOOR:
            continue
        spec = np.fft.rfft(seg * HANN)
        energy = spec.real * spec.real + spec.imag * spec.imag
        band_e = [float(energy[idx].sum()) for idx in BAND_BINS]
        order = sorted(range(8), key=lambda b: (-band_e[b], b))[:5]
        code = 0
        for b in order:
            code = (code << 3) | b
        codes.append(code)
    return codes


def pack_codes(codes):
    return struct.pack('<' + 'H' * len(codes), *codes)


def unpack_codes(blob):
    if len(blob) % 2:
        raise ValueError('odd rank15 blob length')
    return list(struct.unpack('<' + 'H' * (len(blob) // 2), blob))


def parse_can2(raw):
    """Parse and validate the pinned WK15CAN2 public candidate bank."""
    if len(raw) != CAN2_SIZE or sha256(raw) != CAN2_SHA:
        raise ValueError('not the exact pinned public WK15CAN2 bank')
    magic, labels, count = struct.unpack_from('<8sHH', raw)
    if (magic, labels, count) != (b'WK15CAN2', 619, 4770):
        raise ValueError('WK15CAN2 header mismatch')
    off = 12
    rows = []
    seen = set()
    for _ in range(count):
        cid, cp, mode, rate, n, source = struct.unpack_from('<HHBBBB', raw, off)
        off += 8
        blob = raw[off:off + 2 * n]
        off += 2 * n
        codes = unpack_codes(blob)
        if not (0xAC00 <= cp <= 0xD7A3 and mode <= 1 and rate <= 4 and 1 <= n <= 128
                and 1 <= source <= 3 and valid_sequence(codes) and (cp, mode, rate) not in seen):
            raise ValueError('invalid WK15CAN2 row')
        seen.add((cp, mode, rate))
        rows.append({'canonical_id': cid, 'codepoint': cp, 'spelling': chr(cp), 'mode_index': mode,
                     'rate_index': rate, 'rate': RATES[rate], 'source': source, 'codes': codes})
    if off != len(raw) or len({r['codepoint'] for r in rows}) != labels:
        raise ValueError('WK15CAN2 count mismatch')
    return rows


def parse_obs1(raw):
    """Parse the pinned WK15OBS1 observation archive (for comparison metrics)."""
    if len(raw) != OBS1_SIZE or sha256(raw) != OBS1_SHA:
        raise ValueError('not the exact pinned WK15OBS1 archive')
    b = memoryview(raw)
    pos = 0
    magic = bytes(b[0:8]); pos = 8
    if magic != b'WK15OBS1':
        raise ValueError('WK15OBS1 magic mismatch')
    objects_count, row_count = struct.unpack_from('<HH', raw, pos); pos += 4
    objects = []
    for _ in range(objects_count):
        n = raw[pos]; pos += 1
        codes = list(struct.unpack_from('<' + 'H' * n, raw, pos)); pos += 2 * n
        if not valid_sequence(codes):
            raise ValueError('invalid WK15OBS1 object')
        objects.append(codes)
    rows = []
    for i in range(row_count):
        ordinal, cp, cid, obj, source, role, mode, status, req, actual = struct.unpack_from(
            '<IHHHBBBBdd', raw, pos)
        pos += 4 + 2 + 2 + 2 + 1 + 1 + 1 + 1 + 8 + 8
        pcm = raw[pos:pos + 32]; pos += 32
        rows.append({'ordinal': ordinal, 'codepoint': cp, 'spelling': chr(cp), 'canonical_id': cid,
                     'object': obj, 'source': source, 'role': role, 'mode_index': mode,
                     'status': status, 'requested_rate': req, 'observed_rate': actual,
                     'pcm_sha256': pcm.hex(), 'codes': objects[obj]})
    if pos != len(raw):
        raise ValueError('WK15OBS1 trailing bytes')
    return {'objects': objects, 'rows': rows}


# --------------------------------------------------------------------------
# Experimental binary schema WK15OBS2 (separate from WK15CAN2 / WK15OBS1).
#   magic 8s 'WK15OBS2'; u16 object_count; u16 row_count
#   objects: u8 code_count; code_count * u16 rank15 codes (little endian)
#   rows: u32 ordinal (1-based), u16 codepoint, u16 canonical_id (0 for new
#         syllables), u16 object_index, u8 mode (0 normal, 1 whisper_variant),
#         u8 rate_index (0..4 -> 1/1.5/2/3/4), u8 outcome (0 reference_candidate),
#         u8 reserved=0, f64 requested_rate, f64 observed_rate, 32-byte PCM sha256
# --------------------------------------------------------------------------
EXP_MAGIC = b'WK15OBS2'


def build_exp_bin(rows):
    """rows: list of dicts with codepoint, canonical_id, mode_index, rate_index,
    outcome, requested_rate, observed_rate, pcm_sha256(hex), codes(list[int]).
    Objects are deduplicated exact code sequences in first-use order."""
    objects = []
    index = {}
    packed_rows = []
    for ordinal, r in enumerate(rows, 1):
        key = tuple(r['codes'])
        if key not in index:
            index[key] = len(objects)
            objects.append(r['codes'])
        if len(objects) > 65535 or ordinal > 65535:
            raise ValueError('WK15OBS2 u16 overflow')
        packed_rows.append((ordinal, r['codepoint'], r['canonical_id'], index[key],
                            r['mode_index'], r['rate_index'], r['outcome'], 0,
                            r['requested_rate'], r['observed_rate'], bytes.fromhex(r['pcm_sha256'])))
    out = bytearray(EXP_MAGIC) + struct.pack('<HH', len(objects), len(packed_rows))
    for codes in objects:
        out.append(len(codes))
        out.extend(pack_codes(codes))
    for row in packed_rows:
        out.extend(struct.pack('<IHHHBBBBdd', *row[:10]))
        out.extend(row[10])
    return bytes(out)


def parse_exp_bin(raw):
    if raw[:8] != EXP_MAGIC:
        raise ValueError('WK15OBS2 magic mismatch')
    objects_count, row_count = struct.unpack_from('<HH', raw, 8)
    pos = 12
    objects = []
    seen_obj = set()
    for _ in range(objects_count):
        n = raw[pos]; pos += 1
        codes = list(struct.unpack_from('<' + 'H' * n, raw, pos)); pos += 2 * n
        if not valid_sequence(codes):
            raise ValueError('invalid WK15OBS2 object')
        key = tuple(codes)
        if key in seen_obj:
            raise ValueError('duplicate WK15OBS2 object')
        seen_obj.add(key)
        objects.append(codes)
    rows = []
    seen_rows = set()
    for i in range(row_count):
        ordinal, cp, cid, obj, mode, rate, outcome, reserved, req, actual = struct.unpack_from(
            '<IHHHBBBBdd', raw, pos)
        pos += 4 + 2 + 2 + 2 + 1 + 1 + 1 + 1 + 8 + 8
        pcm = raw[pos:pos + 32]; pos += 32
        if (ordinal != i + 1 or not 0xAC00 <= cp <= 0xD7A3 or obj >= objects_count or
                mode not in (0, 1) or rate not in (0, 1, 2, 3, 4) or outcome != 0 or reserved != 0 or
                req <= 0 or actual <= 0 or pcm == bytes(32) or (cp, mode, rate) in seen_rows):
            raise ValueError('invalid WK15OBS2 row')
        seen_rows.add((cp, mode, rate))
        rows.append({'ordinal': ordinal, 'codepoint': cp, 'spelling': chr(cp), 'canonical_id': cid,
                     'object': obj, 'mode_index': mode, 'rate_index': rate,
                     'mode': ('normal', 'whisper_variant')[mode], 'rate': RATES[rate],
                     'outcome': outcome, 'requested_rate': req, 'observed_rate': actual,
                     'pcm_sha256': pcm.hex(), 'codes': objects[obj]})
    if pos != len(raw):
        raise ValueError('WK15OBS2 trailing bytes')
    return {'objects': objects, 'rows': rows}


# --------------------------------------------------------------------------
# Exact port of the Kotlin Rank15CandidateSearch (coarse 8-point Hamming
# shortlist over labels, then 24-point +-4 band weighted Hamming DTW).
# --------------------------------------------------------------------------
INF = 30000


def sampled(seq, count):
    n = len(seq)
    return [seq[int(np.rint((n - 1) * i / (count - 1)))] for i in range(count)]


def dtw24_scalar(q, ref):
    prev = [INF] * 25
    cur = [INF] * 25
    prev[0] = 0
    for i in range(1, 25):
        cur = [INF] * 25
        lo = max(1, i - 4)
        hi = min(24, i + 4)
        for j in range(lo, hi + 1):
            cost = int(POPCOUNT[q[i - 1] ^ ref[j - 1]])
            if i == 1 and j == 1:
                cur[j] = 2 * cost
            else:
                cur[j] = min(prev[j - 1] + 2 * cost, prev[j] + cost, cur[j - 1] + cost)
        prev = cur
    return prev[24]


def dtw24_batch(q, refs):
    """Vectorised identical rule. q: (24,), refs: (M,24) -> (M,) int32."""
    _require_numpy()
    m = refs.shape[0]
    prev = np.full((m, 25), INF, dtype=np.int32)
    prev[:, 0] = 0
    for i in range(1, 25):
        cur = np.full((m, 25), INF, dtype=np.int32)
        lo, hi = max(1, i - 4), min(24, i + 4)
        for j in range(lo, hi + 1):
            d = POPCOUNT[np.bitwise_xor(q[i - 1], refs[:, j - 1])].astype(np.int32)
            if i == 1 and j == 1:
                cur[:, j] = 2 * d
            else:
                cur[:, j] = np.minimum(np.minimum(prev[:, j - 1] + 2 * d, prev[:, j] + d),
                                       cur[:, j - 1] + d)
        prev = cur
    return prev[:, 24]


if __name__ == '__main__':
    print('rank15_core: library module (rank15 sketch port, WK15CAN2/WK15OBS1/WK15OBS2 parsers, '
          'Rank15CandidateSearch port); numpy available: %s' % (np is not None))
