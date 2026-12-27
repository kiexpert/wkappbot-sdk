"""Exact r1510 actual Guide VAD ordinal observations; no injected UI/source identity."""
import base64
import binascii
import re
import unicodedata
from collections import Counter

PREFIX = "dictation_live_utterance_"
PROGRESS = "local_dictation_live_progress"
PREVIEW = "local_dictation_live_preview"
BODY = "dictation_live_horizontal_body"
SPEAKER = "local_dictation_live_speaker_label"
LANE_PREFIX = "dictation_live_lane_"
LANES = ("left", "center", "right")
RUNNING = r"(?:음향 수집 중|인식 중|음향 검토 중)"
CODE = r"[A-Za-z0-9_-]+"
PAIR = re.compile(r"(?<!\S)=(" + CODE + r")(?: \? =(" + CODE + r"))?(?!\S)")
GLYPHS = "·▁▂▃▄⠁⠃⠇⡇"


def unwrapped(text):
    """The app shows a code as (=CODE); older builds showed =CODE. Both read as =CODE here."""
    return re.sub(r"(?<!\S)\((=[^()]*)\)(?!\S)", r"\1", text)


def tag(node):
    return node.get("resource-id", "").rsplit("/", 1)[-1]


def tagged(nodes, resource):
    return [n for n in nodes if tag(n) == resource]


def label(row, resource):
    matches = tagged(list(row.iter("node")), resource)
    if len(matches) != 1:
        return None
    return unwrapped(" ".join(n.get("text", "") for n in matches[0].iter("node") if n.get("text")).strip())


def acoustic(code):
    """Exact canonical URL-safe bins of ≤12 glyphs per displayed chunk, not phonemes."""
    if not code or len(code) > 16:
        return None
    try:
        raw = base64.b64decode(code + "=" * (-len(code) % 4), altchars=b"-_", validate=True)
    except (ValueError, binascii.Error):
        return None
    if not raw or base64.urlsafe_b64encode(raw).decode().rstrip("=") != code:
        return None
    if raw[0] != 241:
        if len(raw) > 3 or any(not (0 <= n <= 4 or 17 <= n <= 20) for n in raw):
            return None
        return "".join(GLYPHS[n if n <= 4 else n - 12] for n in raw)
    glyphs = []
    for i, byte in enumerate(raw[1:]):
        hi, lo = byte >> 4, byte & 15
        if hi > 8 or (lo > 8 and not (lo == 15 and i == len(raw) - 2)):
            return None
        glyphs.append(GLYPHS[hi])
        if lo != 15:
            glyphs.append(GLYPHS[lo])
    return "".join(glyphs) if 4 <= len(glyphs) <= 12 else None


def strip_stage(body):
    body = re.sub(r"^\(" + RUNNING + r"(?: · " + RUNNING + r")*\) · ", "", body)
    return re.sub(r"^추정 박자 \d+ms · ", "", body).strip()


def body_evidence(body, preview):
    body = strip_stage(body)
    matches = list(PAIR.finditer(body))
    codes = []
    for m in matches:
        decoded = tuple(acoustic(c) for c in m.groups() if c is not None)
        if decoded and all(decoded):
            codes.append(decoded)
    if preview:
        # Only recognized text before a valid explicit acoustic tail. A pure
        # stage label, code change, whitespace or scroll state is not a word revision.
        body = re.sub(r" · 미확정 음향\(미배정\) =.*$", "", body)
        for m in reversed(matches):
            if m.end() == len(body):
                body = body[:m.start()].rstrip()
        body = " ".join(unicodedata.normalize("NFC", body).split())
        if not any(c.isalnum() for c in body) or body.startswith(("=", "(", "미확정 음향")):
            body = ""
    return body if preview else "", [list(c) for c in codes]


def lane_evidence(card, row):
    """Actual tagged word layout only; lanes are not speaker identities."""
    bodies = tagged(list(row.iter("node")), BODY)
    lanes = [n for n in card if tag(n).startswith(LANE_PREFIX)]
    if not lanes:
        return None
    if len(bodies) != 1 or tag(row) != PREVIEW:
        return False
    body = bodies[0]
    if body.get("text", "").strip():
        return False  # mixed flat/stream layout is not positive proof
    parts = {}
    tails = 0
    for n in lanes:
        if any(x is not n and tag(x).startswith(LANE_PREFIX) for x in n.iter("node")):
            return False
        name = tag(n)[len(LANE_PREFIX):]
        if name not in LANES or name in parts or not any(x is n for x in body.iter("node")):
            return False
        raw = " ".join(x.get("text", "") for x in n.iter("node") if x.get("text")).strip()
        text = " ".join(unicodedata.normalize("NFC", unwrapped(raw.removeprefix("… "))).split())
        # One canonical acoustic tail may follow the newest word, in one lane only. It is never a word.
        tail = re.search(r" =(" + CODE + r")$", text)
        if tail and acoustic(tail.group(1)):
            tails += 1
            text = text[:tail.start()]
        if tails > 1 or not text or not any(c.isalnum() for c in text) or "=" in text or text.startswith(("(", "미확정 음향")):
            return False
        parts[name] = text
    return {name: parts[name] for name in LANES if name in parts}


def observe(card, allow_lanes=False):
    """Only one genuine ordinal ancestor with one corresponding actual child row."""
    ambiguous = {"kind": "ambiguous", "ordinal": None, "text": "", "codes": []}
    quiet = {"kind": "quiet", "ordinal": None, "text": "", "codes": []}
    if not card:
        return ambiguous
    wrappers = [n for n in card if tag(n).startswith(PREFIX)]
    rows = tagged(card, PROGRESS) + tagged(card, PREVIEW)
    if not wrappers:
        if allow_lanes and any(tag(n).startswith(LANE_PREFIX) for n in card):
            return ambiguous
        if not rows:
            return quiet
        if len(rows) != 1 or tag(rows[0]) != PROGRESS:
            return ambiguous  # untagged text is not genuine r1510 source proof
        body = label(rows[0], BODY)
        if body is None:
            return ambiguous
        _, codes = body_evidence(body, False)
        return {"kind": "waiting" if strip_stage(body) == "(대기 중)…" else "neutral",
                "ordinal": None, "text": "", "codes": codes}
    if len(wrappers) != 1 or len(rows) != 1:
        return ambiguous
    suffix = tag(wrappers[0])[len(PREFIX):]
    if not re.fullmatch(r"[1-9][0-9]{0,18}", suffix) or int(suffix) > (1 << 63) - 1:
        return ambiguous
    if not any(n is rows[0] for n in wrappers[0].iter("node")) or rows[0] is wrappers[0]:
        return ambiguous
    if not re.fullmatch(r"언논 1\s*:", label(rows[0], SPEAKER) or ""):
        return ambiguous
    body = label(rows[0], BODY)
    if body is None:
        return ambiguous
    preview = tag(rows[0]) == PREVIEW
    if allow_lanes:
        lanes = lane_evidence(card, rows[0])
        if lanes is False:
            return ambiguous
        if lanes:
            return {"kind": "preview", "ordinal": int(suffix), "text": " ".join(lanes.values()),
                    "codes": [], "lanes": lanes}
    recognized, codes = body_evidence(body, preview)
    return {"kind": "preview" if preview else "progress", "ordinal": int(suffix),
            "text": recognized, "codes": codes}


def added_archive_rows(before, after):
    """Multiplicity matters: an extra occurrence of an old row is observable."""
    remaining = Counter(before)
    added = []
    for row in after:
        if remaining[row] > 0:
            remaining[row] -= 1
        else:
            added.append(row)
    return added


def verdict(samples, start, end, final, wanted, expected_word, prior=None, require_next=False, silence=False, new_rows=(), require_lanes=False):
    """Monotonic observation bounds; never infer a missing VAD/preview/archive identity."""
    eligible = [s for s in samples if s["ns"] >= start and "utterance" in s]
    inside = [s for s in eligible if s["ns"] <= end]
    before = [s for s in eligible if final is None or s["ns"] < final]
    seq = [s["utterance"]["ordinal"] for s in eligible if s["utterance"]["ordinal"] is not None]
    ordinals = list(dict.fromkeys(seq))
    ambiguous = any(s["utterance"]["kind"] == "ambiguous" for s in eligible)
    monotonic = all(a <= b for a, b in zip(seq, seq[1:]))
    # A visible missing/neutral or different ordinal after a genuine one
    # breaks observed continuity. Reappearance cannot be declared stable even
    # if a transient UI read, not an actual endpoint, caused the gap.
    previous = None
    retired_ordinals = set()
    reappeared = False
    for s in eligible:
        u = s["utterance"]
        if u["kind"] == "ambiguous":
            continue  # already separately fails unambiguous criterion
        current = u["ordinal"]
        if previous is not None and previous != current:
            retired_ordinals.add(previous)
        if current is not None and current in retired_ordinals:
            reappeared = True
        previous = current
    neutral = [s["ns"] for s in inside if s["utterance"]["kind"] == "neutral" and s["utterance"]["codes"]]
    first = ordinals[0] if ordinals else None
    local = [s for s in before if s["utterance"]["ordinal"] == first and first is not None]
    progress = [s for s in local if s["utterance"]["kind"] == "progress" and s["utterance"]["codes"]]
    previews = [s for s in local if s["utterance"]["kind"] == "preview" and s["utterance"]["text"]]
    first_progress = progress[0]["ns"] if progress else None
    first_preview = previews[0]["ns"] if previews else None
    texts = list(dict.fromkeys(s["utterance"]["text"] for s in previews))
    codes = {tuple(tuple(x) for x in s["utterance"]["codes"]) for s in local if s["utterance"]["codes"]}
    matching = [s["ns"] for s in previews if expected_word(s["utterance"]["text"], wanted)]
    ordered = first_progress is not None and first_preview is not None and first_progress < first_preview
    retired = final is not None and first is not None and any(
        s["ns"] >= final and s["utterance"]["kind"] != "ambiguous" and s["utterance"]["ordinal"] != first for s in eligible)
    later = [s for s in eligible if final is not None and s["ns"] >= final and s["utterance"]["kind"] != "ambiguous"]
    retired_again = False
    stale = False
    for s in later:
        if s["utterance"]["ordinal"] != first:
            retired_again = True
        elif retired_again:
            stale = True
    next_ok = (not require_next and prior is None) or (prior is not None and first is not None and first > prior)
    criteria = {"observed_stream": bool(inside), "unambiguous": not ambiguous, "ordinal_monotonic": monotonic,
        "ordinal_no_reappearance": not reappeared}
    if silence:
        criteria["silence_no_vad_ordinal"] = not ordinals
    else:
        criteria.update({"vad_progress_before_preview": ordered,
            "vad_progress_during_stream": first_progress is not None and first_progress <= end,
            "acoustic_code_revisions": len(codes) >= 2,
            "distinct_recognized_hypotheses": len(texts) >= 2,
            "expected_word_before_final": bool(matching) and final is not None,
            "preview_during_stream": any(s["ns"] <= end for s in previews),
            "ordinal_retired_after_final": retired and not stale,
            "next_utterance_ordinal": next_ok,
            "nonduplicate_new_archive_rows": bool(new_rows) and len(set(new_rows)) == len(new_rows)})
    if require_lanes and not silence:
        lane_samples = [s for s in previews if s["utterance"].get("lanes")]
        # Ignore mere side/centre relocation and spatial ordering as new lexical text.
        lane_revisions = {tuple(sorted(" ".join(s["utterance"]["lanes"].values()).split()))
                          for s in lane_samples}
        criteria["streaming_lane_word_revisions"] = len(lane_revisions) >= 2
        criteria["streaming_lane_expected_word"] = any(
            expected_word(text, wanted) for s in lane_samples for text in s["utterance"]["lanes"].values())
        criteria["streaming_lane_during_stream"] = any(s["ns"] <= end for s in lane_samples)
    delta = lambda t: None if t is None else (t - start) / 1e6
    return {"pass": all(criteria.values()), "criteria": criteria, "ordinals": ordinals,
        "first_ordinal": first, "prior_ordinal": prior, "canonical_code_revisions": len(codes),
        "distinct_preview_texts": texts, "first_tagged_progress_ms": delta(first_progress),
        "first_tagged_preview_ms": delta(first_preview), "first_expected_word_ms": delta(min(matching, default=None)),
        "first_neutral_code_ms": delta(min(neutral, default=None)),
        "timing_scope": "UI poll observation bounds, not decoder or physical microphone latency",
        "archive_link": "temporal isolated-case handoff only; archive does not expose utterance ordinal"}
