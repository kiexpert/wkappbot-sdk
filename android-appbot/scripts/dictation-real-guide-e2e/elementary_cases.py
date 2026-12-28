"""Frozen synthetic Korean CV-sequence cases; no speaker, human-whisper, or training claim."""
import hashlib
import math
import os
import re
import subprocess
import unicodedata

ALPHABET = "가나다라마바사아자차카타파하"
# Independent recipe AND order; never tune on the holdout outputs.
HOLDOUT = "하사차나파가아다타바자카라마"
RATES = ("0.75", "1", "1.5", "2", "3", "1.25", "0.8", "1.5", "1", "2", "1.25", "0.9", "3", "1")
HOLDOUT_RATES = ("1.25", "0.8", "2", "0.9", "1.5", "0.75", "3", "1", "1.25", "2", "0.8", "1.5", "1", "0.9")
GAPS = (0, 35, 0, 80, 0, 25, 0, 55, 0, 40, 0, 15, 0)
HOLDOUT_GAPS = (35, 0, 65, 0, 20, 0, 40, 0, 15, 0, 80, 0, 0)
CASES = {
    f"cv-{mode}-{kind}": (mode, kind)
    for mode in ("normal", "whisper-variant")
    for kind in ("connected", "irregular", "holdout")
}
# Numeric telemetry owns a separate opt-in gate. Do not piggyback credentials.
WORKFLOW = "kiexpert/wkappbot-sdk/.github/workflows/android-real-guide-mic-e2e.yml@refs/heads/main"

def authorize_case(env, proof, select_profile, eligible_profiles):
    case = env.get("ELEMENTARY_CASE", "")
    if case in ("", "none"):
        # Historical single-ordinal verdict must never run on the new merged
        # multirow source; explicit elementary case owns this new profile.
        if (proof or {}).get("source_commit")=="138a47ae5e989b9385e2d16ab342dad5e39b84d1":
            raise ValueError("r1593 merged Guide requires explicit elementary QA; historical verdict unaudited")
        return "none"
    if case not in CASES:
        raise ValueError("Unknown elementary case")
    if (env.get("GITHUB_EVENT_NAME") != "workflow_dispatch" or
            env.get("GITHUB_REPOSITORY") != "kiexpert/wkappbot-sdk" or
            env.get("GITHUB_REF") != "refs/heads/main" or
            env.get("GITHUB_WORKFLOW_REF") != WORKFLOW or env.get("SAME_RUN") != "false"):
        raise ValueError("Elementary QA requires explicit direct main dispatch")
    if env.get("NUMERIC_TELEMETRY_REQUESTED", "") not in ("", "false"):
        raise ValueError("Do not combine elementary QA with numeric telemetry")
    # Use existing exact source/version/APK/signer allowlist, never enroll from
    # a caller-supplied label or version threshold.
    if select_profile(proof) not in eligible_profiles:
        raise ValueError("Elementary QA requires an exact audited VAD Guide profile")
    return case

def recipe(case):
    mode, kind = CASES[case]
    text = HOLDOUT if kind == "holdout" else ALPHABET
    units = (text,) if kind == "connected" else tuple(text)
    rates = ("1",) if kind == "connected" else HOLDOUT_RATES if kind == "holdout" else RATES
    gaps = () if kind == "connected" else HOLDOUT_GAPS if kind == "holdout" else GAPS
    return {"text": text, "mode": mode, "kind": kind,
            "voice": "ko" if mode == "normal" else "ko+whisper",
            "speed": 173 if kind == "holdout" else 160,
            "pitch": 67 if kind == "holdout" else 50,
            "units": units, "rates": rates, "gaps_ms": gaps,
            "scope": "synthetic eSpeak-NG voice/whisper variant; not natural human whisper; holdout is recipe-disjoint only"}

def synth_unit(voice, speed, pitch, text):
    wav = subprocess.check_output(
        ["espeak-ng", "--stdout", "-v", voice, "-s", str(speed), "-p", str(pitch), text],
        timeout=30)
    return subprocess.run(
        ["ffmpeg", "-nostdin", "-v", "error", "-i", "pipe:0", "-ac", "1", "-ar", "16000",
         "-f", "s16le", "pipe:1"], input=wav, stdout=subprocess.PIPE, check=True, timeout=30).stdout

def tempo(raw, rate):
    if rate == "1":
        return raw
    # FFmpeg atempo time-stretches without intentional pitch shift; chain >2x.
    af = "atempo=2,atempo=1.5" if rate == "3" else "atempo=" + rate
    return subprocess.run(
        ["ffmpeg", "-nostdin", "-v", "error", "-f", "s16le", "-ac", "1", "-ar", "16000",
         "-i", "pipe:0", "-af", af, "-f", "s16le", "pipe:1"],
        input=raw, stdout=subprocess.PIPE, check=True, timeout=30).stdout

def digest(raw):
    return hashlib.sha256(raw).hexdigest()

def synthesize(case, render=synth_unit, retime=tempo):
    r = recipe(case)
    chunks = [bytes(32000)]
    segments = []
    for i, (unit, rate) in enumerate(zip(r["units"], r["rates"], strict=True)):
        original = render(r["voice"], r["speed"], r["pitch"], unit)
        if not (0 < len(original) <= 32000 * 24 and len(original) % 2 == 0 and any(original)):
            raise RuntimeError("Invalid or silent synthetic source")
        changed = retime(original, rate)
        if not (640 <= len(changed) <= 32000 * 24 and len(changed) % 2 == 0 and any(changed)):
            raise RuntimeError("Invalid or silent time-stretched input")
        seg_start = sum(map(len, chunks)) // 2
        chunks.append(changed)
        segments.append({"unit": unit, "requested_tempo": rate, "start_sample": seg_start,
                         "source_samples": len(original)//2, "samples": len(changed)//2,
                         "observed_duration_ratio": len(original)/len(changed),
                         "source_sha256": digest(original), "pcm_sha256": digest(changed)})
        if i < len(r["gaps_ms"]):
            chunks.append(bytes(32 * r["gaps_ms"][i]))
    chunks.append(bytes(64000))
    raw = b"".join(chunks)
    if not (32000 <= len(raw) <= 32000 * 30 and len(raw) % 2 == 0):
        raise RuntimeError("Synthetic case duration outside bounded injection")
    manifest = {k:v for k,v in r.items() if k not in ("units", "rates", "gaps_ms")}
    manifest.update(gaps_ms=list(r["gaps_ms"]), leading_silence_samples=16000,
                    trailing_silence_samples=32000, segments=segments)
    return raw, manifest

def validate_recipe_manifest(case, event):
    """Reject incomplete or mislabeled synthetic-source metadata before scoring."""
    r=recipe(case)
    got=event.get("elementary_recipe")
    if not isinstance(got,dict) or any(got.get(k)!=r[k] for k in
            ("text","mode","kind","voice","speed","pitch","scope")):
        raise RuntimeError("Unexpected frozen pronunciation source")
    if got.get("gaps_ms")!=list(r["gaps_ms"]) or got.get("leading_silence_samples")!=16000 or got.get("trailing_silence_samples")!=32000:
        raise RuntimeError("Unexpected synthetic gap/lead/tail PCM")
    segments=got.get("segments")
    if not isinstance(segments,list) or len(segments)!=len(r["units"]):raise RuntimeError("Incomplete source lineage")
    start=16000
    for i,(seg,unit,rate) in enumerate(zip(segments,r["units"],r["rates"],strict=True)):
        if seg.get("unit")!=unit or seg.get("requested_tempo")!=rate or seg.get("start_sample")!=start:
            raise RuntimeError("Unexpected synthetic segment order or tempo")
        n=seg.get("samples");source=seg.get("source_samples");ratio=seg.get("observed_duration_ratio")
        if not (type(n) is int and 320<=n<=384000 and type(source) is int and 0<source<=384000
                and type(ratio) in (int,float) and math.isclose(ratio,source/n,rel_tol=1e-12)
                and all(re.fullmatch("[a-f0-9]{64}",seg.get(k,"")) for k in ("source_sha256","pcm_sha256"))):
            raise RuntimeError("Invalid synthetic segment lineage")
        start+=n+(16*r["gaps_ms"][i] if i<len(r["gaps_ms"]) else 0)
    if event.get("samples")!=start+32000:
        raise RuntimeError("Synthetic source sample total mismatch")
    return got


def normalized(text):
    # Exact sequence after disclosed whitespace and punctuation normalization.
    # No spelling correction, Hangul folding, or deletion of arbitrary words.
    return "".join(c.lower() for c in unicodedata.normalize("NFC", text) if c.isalnum())

def correct_live_fragment(expected, text):
    a,b=normalized(expected),normalized(text)
    return len(b)>=2 and b in a

def final_text(row):
    # Actual archive line has fixed anonymous display prefix and optional
    # horizontal ellipsis/review marker; never remove arbitrary utterance tokens.
    text = re.sub(r"^(?:익명|언논(?: [0-9]+)?|화자[0-9 ]*|잡음)\s*:\s*", "", row)
    return text.removeprefix("… ").removesuffix(" ⓘ").strip()

def score(expected, observed):
    a, b = normalized(expected), normalized(observed)
    if not a:
        raise ValueError("Expected sequence must be nonempty")
    prev = list(range(len(b)+1))
    for i, c in enumerate(a, 1):
        cur = [i]
        for j, d in enumerate(b, 1):
            cur.append(min(prev[j]+1, cur[j-1]+1, prev[j-1]+(c != d)))
        prev = cur
    return {"expected_normalized": a, "observed_normalized": b, "edits": prev[-1],
            "reference_chars": len(a), "observed_chars": len(b),
            "cer": prev[-1]/len(a), "exact_sequence": a == b,
            "literal_exact": unicodedata.normalize("NFC", expected)==unicodedata.normalize("NFC", observed)}

def complete_archive(compact, history, non_scrollable, has_navigation):
    # Actual current compact archive newest-first max9; records is chronological.
    # Without a complete observable history, keep score advisory only. Never
    # deduplicate repeated sentences or force number of VAD segments.
    return bool(compact and len(compact)<9 and isinstance(non_scrollable,bool) and non_scrollable
                and has_navigation is False and not any("…" in x or "... " in x for x in list(compact)+list(history))
                and list(reversed(compact))==list(history))

def main():
    import argparse, json, pathlib
    from renderer_profile import select_profile, VAD_PROFILES
    p=argparse.ArgumentParser()
    p.add_argument("--verified-proof", type=pathlib.Path, required=True)
    a=p.parse_args()
    print(authorize_case(os.environ, json.loads(a.verified_proof.read_text()), select_profile, VAD_PROFILES))

if __name__ == "__main__":
    import sys, unittest
    if len(sys.argv)==1:
        sys.modules.setdefault("elementary_cases",sys.modules[__name__])
        r=unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromName("test_elementary_cases"))
        sys.exit(0 if r.testsRun and r.wasSuccessful() and not r.skipped else 1)
    main()
