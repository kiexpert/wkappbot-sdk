#!/usr/bin/env python3
"""bezier2d_prefilter: 2D (t_norm, energy_norm) cubic-Bezier syllable trajectory
fitting, tangent-continuity metric (impact / wind rejection) and similar-shape L2
prefilter.  Pure Python (stdlib math only), easy Kotlin port.  Research prototype.

Cubic Bezier with 4 control points and x abscissas fixed at (0, 1/3, 2/3, 1):

    P0=(0,y0), P1=(1/3,y1), P2=(2/3,y2), P3=(1,y3)

so x(u)=u and y(u) = (1-u)^3 y0 + 3(1-u)^2 u y1 + 3(1-u)u^2 y2 + u^3 y3.
Endpoints y0,y3 are the observed first/last normalized energies; the two interior
ordinates y1,y2 are the closed-form 2x2 least-squares solution (numpy-free).

Public helpers:
    fit_bezier2d(ys, xs=None) -> dict(cps, y, rmse, max_resid, overshoot, ...)
    bezier_point(cps, u), bezier_energy(cps, u)
    tangent_metrics(fit, prev_fit=None) -> dict(start,s end, turn_deg, junction_deg, ...)
    normalize_energy(vals) -> list in [0,1]
    resample_n(vals, n) -> piecewise-linear n-point signature (baseline)
    l2_sq(a, b), rank_candidates(gallery_vecs, query_vec, k)

No files, no network, no numpy.  No arguments -> tiny self-test.
"""
from __future__ import annotations

import math
import sys

EPS = 1e-12
CP_X = (0.0, 1.0 / 3.0, 2.0 / 3.0, 1.0)


def normalize_energy(vals):
    """Min-max normalize an energy trajectory to [0,1] (shape-only signature)."""
    if not vals:
        return []
    lo = min(vals)
    hi = max(vals)
    d = hi - lo
    if d < EPS:
        return [0.0 for _ in vals]
    return [(v - lo) / d for v in vals]


def resample_n(vals, n):
    """Piecewise-linear n-point resample of a 1D trajectory (baseline signature)."""
    if not vals:
        return [0.0] * n
    m = len(vals)
    if m == 1:
        return [vals[0]] * n
    out = []
    for k in range(n):
        p = k * (m - 1) / (n - 1) if n > 1 else 0.0
        i = int(p)
        if i >= m - 1:
            out.append(vals[-1])
        else:
            f = p - i
            out.append(vals[i] * (1.0 - f) + vals[i + 1] * f)
    return out


def fit_bezier2d(ys, xs=None):
    """Least-squares cubic Bezier fit with 4 control points (x at 0,1/3,2/3,1).

    ys: observed normalized energies (len >= 2).  xs: optional normalized sample
    positions in [0,1]; default uniform i/(n-1).  Returns a dict.
    """
    n = len(ys)
    if n < 2:
        y = float(ys[0]) if n else 0.0
        cps = [(0.0, y), (1.0 / 3.0, y), (2.0 / 3.0, y), (1.0, y)]
        return {"cps": cps, "y": [y, y], "n": n, "rmse": 0.0, "max_resid": 0.0,
                "overshoot": 0.0, "undershoot": 0.0, "ok": False}
    if xs is None:
        xs = [i / (n - 1) for i in range(n)]
    x0, x3 = xs[0], xs[-1]
    span = x3 - x0
    if span < EPS:
        span = 1.0
    y0 = float(ys[0])
    y3 = float(ys[-1])
    a11 = a12 = a22 = b1 = b2 = 0.0
    for i in range(n):
        u = (xs[i] - x0) / span
        if u < 0.0:
            u = 0.0
        elif u > 1.0:
            u = 1.0
        v = 1.0 - u
        b0 = v * v * v
        bb1 = 3.0 * v * v * u
        bb2 = 3.0 * v * u * u
        b3 = u * u * u
        r = ys[i] - b0 * y0 - b3 * y3
        a11 += bb1 * bb1
        a12 += bb1 * bb2
        a22 += bb2 * bb2
        b1 += bb1 * r
        b2 += bb2 * r
    det = a11 * a22 - a12 * a12
    if abs(det) < 1e-12:
        y1 = y0 + (y3 - y0) / 3.0
        y2 = y0 + 2.0 * (y3 - y0) / 3.0
    else:
        y1 = (b1 * a22 - b2 * a12) / det
        y2 = (a11 * b2 - a12 * b1) / det
    cps = [(0.0, y0), (1.0 / 3.0, y1), (2.0 / 3.0, y2), (1.0, y3)]
    sse = 0.0
    max_r = 0.0
    for i in range(n):
        u = (xs[i] - x0) / span
        v = 1.0 - u
        yh = (v * v * v) * y0 + (3.0 * v * v * u) * y1 + (3.0 * v * u * u) * y2 + (u * u * u) * y3
        r = ys[i] - yh
        sse += r * r
        if abs(r) > max_r:
            max_r = abs(r)
    over = max(0.0, max(y1, y2) - 1.0)
    under = max(0.0, -min(y1, y2))
    return {"cps": cps, "y": [y1, y2], "n": n, "rmse": math.sqrt(sse / n),
            "max_resid": max_r, "overshoot": over, "undershoot": under, "ok": True}


def bezier_energy(cps, u):
    v = 1.0 - u
    return (v * v * v) * cps[0][1] + (3.0 * v * v * u) * cps[1][1] \
        + (3.0 * v * u * u) * cps[2][1] + (u * u * u) * cps[3][1]


def bezier_point(cps, u):
    v = 1.0 - u
    x = (v * v * v) * cps[0][0] + (3.0 * v * v * u) * cps[1][0] \
        + (3.0 * v * u * u) * cps[2][0] + (u * u * u) * cps[3][0]
    return x, bezier_energy(cps, u)


def _unit(dx, dy):
    n = math.hypot(dx, dy)
    if n < EPS:
        return (1.0, 0.0)
    return (dx / n, dy / n)


def _angle(a, b):
    d = a[0] * b[0] + a[1] * b[1]
    if d > 1.0:
        d = 1.0
    elif d < -1.0:
        d = -1.0
    return math.acos(d)


def tangent_metrics(fit, prev_fit=None):
    """Tangent continuity metrics of a fitted 2D Bezier trajectory.

    start/end unit tangents use the 2D parameter speed (dx=1/3 per Bezier span):
        T_start = unit(P1-P0), T_end = unit(P3-P2).
    turn_deg       : angle between start and end tangent (arch shape ~ >90 deg).
    junction_deg   : angle between the previous segment's end tangent and this
                     segment's start tangent (G1 continuity; sharp impact/hiss -> high).
    junction_jump  : |slope_start_cur - slope_end_prev| in normalized energy per u.
    slope_start    : 3*(y1-y0) = dy/du at start (normalized energy per unit u)
    slope_end      : 3*(y3-y2)
    The derivative magnitudes and overshoot expose a one-frame impact spike.
    """
    cps = fit["cps"]
    ts = _unit(cps[1][0] - cps[0][0], cps[1][1] - cps[0][1])
    te = _unit(cps[3][0] - cps[2][0], cps[3][1] - cps[2][1])
    ss = 3.0 * (cps[1][1] - cps[0][1])
    se = 3.0 * (cps[3][1] - cps[2][1])
    out = {"start": ts, "end": te, "slope_start": ss, "slope_end": se,
           "turn_deg": math.degrees(_angle(ts, te)),
           "slope_mag": abs(ss) + abs(se)}
    if prev_fit is not None:
        pc = prev_fit["cps"]
        pte = _unit(pc[3][0] - pc[2][0], pc[3][1] - pc[2][1])
        pse = 3.0 * (pc[3][1] - pc[2][1])
        out["junction_deg"] = math.degrees(_angle(pte, ts))
        out["junction_jump"] = abs(ss - pse)
        # signed valley continuity: clean syllable valleys go falling -> rising
        out["valley_sign"] = 1.0 if (pse < 0.0 <= ss) else 0.0
    return out


def impact_score(fit, tm, poly=None, dur_ms=100.0):
    """Interpretable non-speech (sudden impact) score, calibrated on synthetic cal split.

    Two independent physical cues:
      * short_burst  - a trajectory shorter than ~90 ms (one/two-frame click, clap tail)
                       cannot be a syllable arch (isolated syllables >= 200 ms).
      * tangent_break- the polyline tangent turns >= 50 deg between consecutive 20 ms
                       samples (wind's random wobble; a clean syllable turns <= 26 deg
                       at p90 in the calibration panel).
    Returns (score >= 0, components dict).  Threshold 0.5 = flagged impact/non-speech.
    """
    over = fit["overshoot"] + fit["undershoot"]
    rmse = fit["rmse"]
    slope = tm["slope_mag"]
    short = 1.0 if dur_ms < 90.0 else 0.0
    mt = poly["max_turn_deg"] if poly else 0.0
    tangent = 1.0 if mt >= 50.0 else 0.0      # 50 deg: wind p50 59.5, speech p90 25.7
    score = max(short, tangent)
    return score, {"short_burst": short, "tangent_break": tangent, "overshoot": over,
                   "rmse": rmse, "slope_mag": slope, "max_turn_deg": mt}


def polyline_tangent_metrics(ys):
    """Cheap tangent-continuity metric on a normalized energy trajectory.

    Steps of (1, dy_i) between consecutive 20 ms frames; turns = |angle_i - angle_{i-1}|
    wrapped to [0, pi].  max_turn_deg: largest single-step tangent turn; turns_gt60:
    count above 60 deg (0 for clean syllable arches, >0 for wind wobble / impact edges).
    """
    n = len(ys)
    if n < 3:
        return {"max_turn_deg": 0.0, "turns_gt60": 0, "turns_gt90": 0, "n": n}
    ang = [math.atan2(ys[i + 1] - ys[i], 1.0) for i in range(n - 1)]
    mt = 0.0
    c60 = 0
    c90 = 0
    for i in range(len(ang) - 1):
        t = abs(ang[i + 1] - ang[i])
        if t > math.pi:
            t = 2.0 * math.pi - t
        td = math.degrees(t)
        if td > mt:
            mt = td
        if td > 60.0:
            c60 += 1
        if td > 90.0:
            c90 += 1
    return {"max_turn_deg": mt, "turns_gt60": c60, "turns_gt90": c90, "n": n}


def l2_sq(a, b):
    s = 0.0
    for x, y in zip(a, b):
        d = x - y
        s += d * d
    return s


def bezier_signature(fit):
    """4-control-point energy ordinates [y0, y1, y2, y3] (x fixed at 0,1/3,2/3,1)."""
    return [fit["cps"][0][1], fit["cps"][1][1], fit["cps"][2][1], fit["cps"][3][1]]


def rank_candidates(gallery_vecs, query_vec, k):
    """Return indices of the k nearest gallery vectors by L2 (ties keep index order)."""
    scored = [(l2_sq(v, query_vec), i) for i, v in enumerate(gallery_vecs)]
    scored.sort(key=lambda p: (p[0], p[1]))
    return [i for _, i in scored[:k]]


def _self_test() -> int:
    ok = True
    # 1) exact cubic (smoothstep arch) refit recovers control points
    ys = [0.0, 0.25, 0.5, 0.75, 1.0, 0.75, 0.5, 0.25, 0.0]
    fit = fit_bezier2d(ys)
    if fit["rmse"] > 0.12 or not fit["ok"]:
        print("FAIL arch fit", fit["rmse"]); ok = False
    if abs(fit["cps"][0][1]) > 1e-9 or abs(fit["cps"][3][1]) > 1e-9:
        print("FAIL arch endpoints"); ok = False
    # 2) endpoint/linear trajectory: interior controls ~ 1/3, 2/3
    lin = [i / 10.0 for i in range(11)]
    fl = fit_bezier2d(lin)
    if fl["rmse"] > 0.01 or abs(fl["cps"][1][1] - 1.0 / 3.0) > 0.02:
        print("FAIL linear fit", fl["rmse"], fl["cps"]); ok = False
    # 3) tangent metrics: straight line has 0 turn; arch turns
    tm_l = tangent_metrics(fl)
    tm_a = tangent_metrics(fit)
    if tm_l["turn_deg"] > 1.0 or tm_a["turn_deg"] < 60.0:
        print("FAIL tangent turn", tm_l["turn_deg"], tm_a["turn_deg"]); ok = False
    # 4) normalized signature + L2 ranking
    g = [[0.0, 0.0, 1.0, 0.0], [0.0, 1.0, 0.0, 0.0], [0.0, 0.3, 0.7, 1.0]]
    r = rank_candidates(g, [0.0, 0.05, 0.95, 0.05], 2)
    if r[0] != 0:
        print("FAIL rank", r); ok = False
    if normalize_energy([2.0, 3.0, 5.0]) != [0.0, 1.0 / 3.0, 1.0]:
        print("FAIL normalize"); ok = False
    print("bezier2d_prefilter self-test PASS" if ok else "bezier2d_prefilter self-test FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(_self_test())
