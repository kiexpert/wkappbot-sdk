"""Exact r1593 source-profile observed VAD rows. A row ordinal is latest source
utterance, NOT every merged word, speaker identity, physical route, or native model."""
import re
from utterance_observation import PREFIX,PROGRESS,PREVIEW,BODY,SPEAKER,LANE_PREFIX,LANES,tag,tagged,label,body_evidence,unwrapped,strip_stage

def observe_multi(card):
    fail={"kind":"ambiguous","ordinal":None,"rows":[]}
    if not card:return fail
    wrappers=[n for n in card if tag(n).startswith(PREFIX)]
    allrows=tagged(card,PROGRESS)+tagged(card,PREVIEW)
    recognized=[];used=set();ordinals=set()
    for w in wrappers:
        suffix=tag(w)[len(PREFIX):]
        if not re.fullmatch(r"[1-9][0-9]{0,18}",suffix) or int(suffix)>(1<<63)-1 or int(suffix) in ordinals:return fail
        ordinal=int(suffix);ordinals.add(ordinal)
        if any(n is not w and tag(n).startswith(PREFIX) for n in w.iter("node")):return fail
        rows=[n for n in w.iter("node") if tag(n) in (PROGRESS,PREVIEW)]
        if len(rows)!=1 or rows[0] is w or rows[0] in used:return fail
        row=rows[0];used.add(row)
        if not re.fullmatch(r"(?:언논(?: [1-9][0-9]*)?|화자 확인 중|화자 [0-9]+)\s*:",label(row,SPEAKER) or ""):return fail
        bodies=tagged(list(row.iter("node")),BODY)
        if len(bodies)!=1:return fail
        b=bodies[0];preview=tag(row)==PREVIEW
        lanes=[n for n in row.iter("node") if tag(n).startswith(LANE_PREFIX)]
        vals=[];codes=[]
        if lanes:
            if not preview or b.get("text","").strip():return fail
            names=set()
            for lane in lanes:
                name=tag(lane)[len(LANE_PREFIX):]
                if name not in LANES or name in names or lane not in list(b.iter("node")):return fail
                names.add(name)
                raw=unwrapped(" ".join(x.get("text","") for x in lane.iter("node") if x.get("text")).strip())
                text,c=body_evidence(raw.removesuffix(" (교정중...)"),True)
                if text:vals.append(text)
                codes.extend(c)
        else:
            text,c=body_evidence((label(row,BODY) or "").removesuffix(" (교정중...)"),preview)
            if text:vals.append(text)
            codes.extend(c)
        # Correction and acoustic states do not count as lexical text.
        vals=[v.removesuffix(" (교정중...)").strip() for v in vals]
        vals=[v for v in vals if v and any(c.isalnum() for c in v) and "=" not in v and not v.startswith("(")]
        recognized.append({"ordinal":ordinal,"kind":"preview" if preview else "progress","lexical":vals,"codes":codes})
    loose=[r for r in allrows if r not in used]
    if len(loose)>1:return fail
    if loose:
        row=loose[0]
        if tag(row)!=PROGRESS or any(tag(n).startswith(LANE_PREFIX) for n in row.iter("node")):return fail
        body=label(row,BODY)
        if body is None:return fail
        _,codes=body_evidence(body,False)
        recognized.append({"ordinal":None,"kind":"waiting" if strip_stage(body)=="(대기 중)…" else "neutral","lexical":[],"codes":codes})
    # Any detached lane is ambiguous, even if another valid row exists.
    for n in card:
        if tag(n).startswith(LANE_PREFIX) and not any(n in list(r.iter("node")) for r in used):return fail
    kind=("preview" if any(r["kind"]=="preview" for r in recognized) else
          "progress" if ordinals else recognized[0]["kind"] if recognized else "quiet")
    return {"kind":kind,"ordinal":next(iter(ordinals)) if len(ordinals)==1 else None,
            "ordinals":sorted(ordinals),"rows":recognized}
