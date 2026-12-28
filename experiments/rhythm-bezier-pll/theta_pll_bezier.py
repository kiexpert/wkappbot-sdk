#!/usr/bin/env python3
"""theta_pll_bezier: energy-gated theta-PLL syllable-rhythm tracker with a cubic-Bezier period curve.

Pure-Python prototype (stdlib only: math) meant for a line-by-line Kotlin/Android port.
Research-only; no production file is touched.  One call per 20 ms PCM frame:

    frame RMS -> 3-frame median spike reject -> energy gate (2.5 s causal-min floor +
    hysteresis + 80 ms hangover + optional zcr / first-difference hf_ratio wind guards) ->
    theta-band sonority envelope = 60 ms moving average of the gated linear RMS (passes
    the 2..8 Hz syllabic modulation band) -> a local maximum of that envelope while the
    gate is ON is a phase observation -> PLL: oscillator phase phi advances ONLY while
    the gate is ON (silence freeze, relock after 140 ms OFF), a peak pulls phi toward 0
    (phase resetting) and updates the period target; 80 ms minimum gate run + 100 ms
    refractory; the oscillator frequency is clamped to 2..8 Hz -> the period is eased by
    a 4-control-point cubic Bezier curve (`bezier_step`, smoothstep), with a fixed-period
    ablation (`smooth_period=False`) that applies the target in one step.

Public state of one step is a small immutable tuple (no allocation in Kotlin):
    (boundary, rate_sps, period_ms, gate_on, phase, locked, theta_env, run_frames)

No files, no network, no numpy.  No arguments -> tiny pure-Python self-test.
"""
from __future__ import annotations

import math
import sys

TWO_PI = 2.0 * math.pi
TINY = 1e-9


def wrap_pi(x: float) -> float:
    """Wrap an angle to (-pi, pi]."""
    x = math.fmod(x + math.pi, TWO_PI)
    if x <= 0.0:
        x += TWO_PI
    return x - math.pi


def wrap_2pi(x: float) -> float:
    if x >= TWO_PI or x < 0.0:
        x = math.fmod(x, TWO_PI)
        if x < 0.0:
            x += TWO_PI
    return x


def db_of(rms: float) -> float:
    return 20.0 * math.log10(max(rms, TINY))


class BezierPeriodCurve:
    """Cubic Bezier period curve with 4 control points.

    2D cubic Bezier with x control abscissas fixed at (0, 1/3, 2/3, 1) and ordinates
    (P0, P1, P2, P3) = (T_start, T_start, T_target, T_target): a smoothstep (C1 at both
    ends).  u advances by 1/span_frames per gate-ON frame; `bezier_step()` returns the
    interpolated period in frames.  With `smooth=False` the target is applied in one
    step (fixed-period ablation) while keeping the same API.

    Kotlin: four Float fields p0..p3 and u; bezier_step() is 8 multiplies.
    """

    def __init__(self, t_init_frames: float, t_min_frames: float, t_max_frames: float,
                 span_frames: float, smooth: bool = True):
        self.t_min = t_min_frames
        self.t_max = t_max_frames
        self.span = max(1.0, float(span_frames))
        self.smooth = smooth
        t0 = min(max(t_init_frames, t_min_frames), t_max_frames)
        self.p0 = self.p3 = t0
        self.p1 = self.p2 = t0
        self.u = 1.0
        self.value = t0

    def _clamp(self, x: float) -> float:
        return min(max(x, self.t_min), self.t_max)

    def set_target(self, t_target_frames: float) -> None:
        t3 = self._clamp(t_target_frames)
        if not self.smooth:
            # fixed-period ablation: immediate step to the new target
            self.p0 = self.p1 = self.p2 = self.p3 = t3
            self.u = 1.0
            self.value = t3
            return
        t0 = self._clamp(self.value)  # re-anchor at the current interpolated value
        self.p0 = t0
        self.p1 = t0          # zero start tangent (smoothstep)
        self.p2 = t3          # zero end tangent
        self.p3 = t3
        self.u = 0.0
        self.value = t0

    def bezier_step(self, du: float | None = None) -> float:
        """Advance u and evaluate the cubic Bezier: 8 multiplies + de Casteljau."""
        if self.u < 1.0:
            self.u = min(1.0, self.u + (du if du is not None else 1.0 / self.span))
            u = self.u
            v = 1.0 - u
            self.value = (v * v * v) * self.p0 + (3.0 * v * v * u) * self.p1 \
                + (3.0 * v * u * u) * self.p2 + (u * u * u) * self.p3
        return self.value


class ThetaPLLBezier:
    """Energy-gated theta-PLL syllable tracker (pure scalar math, 20 ms frames)."""

    def __init__(self, frame_ms: float = 20.0, f_min_hz: float = 2.0, f_max_hz: float = 8.0,
                 refractory_ms: float = 100.0, gate_on_db: float = 8.0, gate_off_db: float = 3.0,
                 floor_win_ms: float = 2500.0, hang_ms: float = 80.0, relock_gap_ms: float = 140.0,
                 min_gate_run_ms: float = 80.0, env_smooth_frames: int = 3,
                 kp: float = 0.5, period_ema_alpha: float = 0.35, bezier_span_ms: float = 320.0,
                 peak_ratio: float = 0.12, smooth_period: bool = True, spike_median: bool = True,
                 min_dbfs: float = -62.0, zcr_min: float = 0.030, hf_min: float = 0.014):
        self.frame_ms = float(frame_ms)
        self.fps = 1000.0 / self.frame_ms
        self.f_min = float(f_min_hz)
        self.f_max = float(f_max_hz)
        self.refractory_frames = max(1.0, refractory_ms / self.frame_ms)
        self.gate_on_db = gate_on_db
        self.gate_off_db = gate_off_db
        self.floor_win = max(1, int(round(floor_win_ms / self.frame_ms)))
        self.hang_frames = max(0, int(round(hang_ms / self.frame_ms)))
        self.relock_gap_frames = max(1, int(round(relock_gap_ms / self.frame_ms)))
        self.min_gate_run = max(1, int(round(min_gate_run_ms / self.frame_ms)))
        self.env_smooth_frames = max(1, int(env_smooth_frames))
        self.kp = kp
        self.ema_alpha = period_ema_alpha
        self.smooth_period = smooth_period
        self.spike_median = spike_median
        self.min_dbfs = min_dbfs
        self.peak_ratio = peak_ratio
        self.zcr_min = zcr_min
        self.hf_min = hf_min
        self.t_min_frames = self.fps / self.f_max
        self.t_max_frames = self.fps / self.f_min
        self.span_frames = max(1.0, bezier_span_ms / self.frame_ms)
        self.reset()

    # ------------------------------------------------------------------ state
    def reset(self) -> None:
        self.n = 0
        self._db_hist = [0.0, 0.0, 0.0]       # last three raw frame dB (median3)
        self._db_hist_n = 0
        self._floor_idx = [0] * (self.floor_win + 2)
        self._floor_val = [0.0] * (self.floor_win + 2)
        self._fh = 0
        self._ft = 0
        # window max deque for the theta peak reference
        self._max_idx = [0] * (self.floor_win + 2)
        self._max_val = [0.0] * (self.floor_win + 2)
        self._mh = 0
        self._mt = 0
        self.floor_db = -90.0
        self.peak_ref = 0.0
        self.gate = False
        self.prev_gate = False
        self.prev_run_frames = 0
        self.hang = 0
        self.run_frames = 0                   # consecutive gate-ON frames in this run
        self.off_frames = 0
        # 3-tap moving average of linear RMS (theta-band sonority envelope)
        self._env_hist = [0.0, 0.0, 0.0]
        self._env_sum = 0.0
        self._env_n = 0
        self.theta_env = 0.0
        self._env_prev2 = 0.0                 # E[n-2]
        self._env_prev1 = 0.0                 # E[n-1]
        self.phi = 0.0
        self.locked = False
        self.period_curve = BezierPeriodCurve(self.fps / 5.0, self.t_min_frames,
                                              self.t_max_frames, self.span_frames, self.smooth_period)
        self.t_ema_frames = self.fps / 5.0    # boundary-interval EMA target
        self._have_interval = False
        self.last_boundary_frame = -100000
        self.boundaries = 0
        self.rate_sps = 1.0 / (self.period_curve.value / self.fps)
        self.last_boundary = False
        self.last_boundary_time_ms = None

    # --------------------------------------------------------------- helpers
    def _median3(self, db: float) -> float:
        h = self._db_hist
        h[0], h[1] = h[1], h[2]
        h[2] = db
        if self._db_hist_n < 3:
            self._db_hist_n += 1
        if not self.spike_median:
            return db
        if self._db_hist_n == 1:
            return db
        if self._db_hist_n == 2:
            return 0.5 * (h[1] + h[2])
        a, b, c = h[0], h[1], h[2]
        if a > b:
            a, b = b, a
        if b > c:
            b, c = c, b
        if a > b:
            b = a
        return b

    def _update_floor(self, db_med: float) -> None:
        i = self.n
        vals = self._floor_val
        idxs = self._floor_idx
        while self._ft > self._fh and vals[self._ft - 1] >= db_med:
            self._ft -= 1
        vals[self._ft] = db_med
        idxs[self._ft] = i
        self._ft += 1
        lo = i - self.floor_win + 1
        while self._ft > self._fh and idxs[self._fh] < lo:
            self._fh += 1
        self.floor_db = vals[self._fh]

    def _update_peak_ref(self, amp: float) -> None:
        i = self.n - 1
        vals = self._max_val
        idxs = self._max_idx
        while self._mt > self._mh and vals[self._mt - 1] <= amp:
            self._mt -= 1
        vals[self._mt] = amp
        idxs[self._mt] = i
        self._mt += 1
        lo = i - self.floor_win + 1
        while self._mt > self._mh and idxs[self._mh] < lo:
            self._mh += 1
        self.peak_ref = vals[self._mh]

    # ------------------------------------------------------------------ step
    def step(self, rms: float, zcr: float | None = None, hf_ratio: float | None = None):
        """Consume one frame's linear RMS (0..1), optional guards, return the step tuple.

        zcr (zero crossings per sample) and hf_ratio (mean squared first difference / mean
        squared value, ~ (2*pi*f/fs)^2) are the caller's cheap wind/hum guards: a frame
        below either threshold cannot open or hold the gate.  Wind has hf_ratio <= 0.01
        (99th pct) vs voiced speech >= 0.02 (10th pct); hum <= 0.006.
        """
        frame = self.n
        self.n += 1
        db = db_of(rms)
        db_med = self._median3(db)
        self._update_floor(db_med)
        floor = self.floor_db
        on_thr = max(floor + self.gate_on_db, self.min_dbfs)
        off_thr = max(floor + self.gate_off_db, self.min_dbfs)
        zcr_ok = (zcr is None or zcr >= self.zcr_min) and (hf_ratio is None or hf_ratio >= self.hf_min)

        # ---- theta-band sonority envelope: 3-frame moving average of RMS ---
        eh = self._env_hist
        eh[0], eh[1] = eh[1], eh[2]
        eh[2] = rms
        if self._env_n < self.env_smooth_frames:
            self._env_n += 1
        if self.env_smooth_frames == 1:
            env = rms
        else:
            env = (eh[0] + eh[1] + eh[2]) / 3.0
        self.theta_env = env

        # ---- energy gate with hysteresis + hangover -------------------------
        if not self.gate:
            self.off_frames += 1
            if db_med > on_thr and zcr_ok:
                self.gate = True
                self.hang = self.hang_frames
                self.run_frames = 0
                self.off_frames = 0
            else:
                # long silence/pause: drop the phase lock (no free-running phase)
                if self.locked and self.off_frames >= self.relock_gap_frames:
                    self.phi = 0.0
                    self._env_prev2 = self._env_prev1 = 0.0
                    self.locked = False
                    self.last_boundary_frame = -1  # never measure a period across a pause
        else:
            if db_med > off_thr and zcr_ok:
                self.hang = self.hang_frames
            elif self.hang > 0:
                self.hang -= 1
            else:
                self.gate = False
                self.off_frames = 1
                self.run_frames = 0

        self._update_peak_ref(env)

        boundary = False
        boundary_frame = frame - 1  # the local maximum confirmed at this frame
        # ---- PLL VCO: phase advances ONLY while the gate is ON --------------
        if self.gate:
            self.run_frames += 1
            self.off_frames = 0
            t_frames = self.period_curve.bezier_step()
            omega = TWO_PI / t_frames
            self.phi = wrap_2pi(self.phi + omega)
            # ---- theta-envelope peak = phase observation (1-frame confirm) -
            is_peak = (self._env_prev1 > self._env_prev2 and self._env_prev1 >= env
                       and self._env_prev1 > 0.0)
            if (is_peak and self.prev_gate and self.prev_run_frames >= self.min_gate_run
                    and self._env_prev1 >= self.peak_ratio * self.peak_ref):
                since = boundary_frame - self.last_boundary_frame
                if since >= self.refractory_frames:
                    boundary = True
                    self.locked = True
                    # phase resetting toward the observed peak (target phase 0)
                    err = wrap_pi(0.0 - self.phi)
                    self.phi = wrap_2pi(self.phi + self.kp * err)
                    # period adaptation from the observed inter-peak interval
                    if self.last_boundary_frame >= 0:
                        t_meas = float(since)
                        if not self._have_interval:
                            self.t_ema_frames = t_meas
                            self._have_interval = True
                        else:
                            self.t_ema_frames += self.ema_alpha * (t_meas - self.t_ema_frames)
                        self.period_curve.set_target(self.t_ema_frames)
                    self.last_boundary_frame = boundary_frame
                    self.last_boundary_time_ms = boundary_frame * self.frame_ms
                    self.boundaries += 1
        # shift the envelope history
        self._env_prev2 = self._env_prev1
        self._env_prev1 = env
        self.prev_gate = self.gate
        self.prev_run_frames = self.run_frames

        t_out = self.period_curve.value
        self.rate_sps = self.fps / t_out
        self.last_boundary = boundary
        return (boundary, self.rate_sps, t_out * self.frame_ms, self.gate,
                self.phi, self.locked, env, self.run_frames)


def run_energy(clip, detector: ThetaPLLBezier | None = None):
    """Convenience: run a detector over a sequence of frame RMS values (linear)."""
    det = detector or ThetaPLLBezier()
    return [det.step(e) for e in clip]


# ---------------------------------------------------------------------------
# Pure-Python self-test (no numpy, no files)
# ---------------------------------------------------------------------------
def _self_test() -> int:
    ok = True
    fps = 50.0
    # 1) Bezier curve: smoothstep from 10 to 20 frames over 10 steps, clamped range
    bz = BezierPeriodCurve(10.0, 50.0 / 8.0, 50.0 / 2.0, span_frames=10.0, smooth=True)
    bz.set_target(20.0)
    vals = [bz.bezier_step() for _ in range(10)]
    if not (abs(vals[0] - 10.0) < 1.01 and abs(vals[-1] - 20.0) < 1e-6):
        print("FAIL bezier endpoints", vals[0], vals[-1]); ok = False
    if any(vals[i] > vals[i + 1] for i in range(9)):
        print("FAIL bezier monotonic"); ok = False
    if abs(vals[4] - 15.0) > 0.05:
        print("FAIL bezier midpoint", vals[4]); ok = False
    fx = BezierPeriodCurve(10.0, 50.0 / 8.0, 50.0 / 2.0, span_frames=10.0, smooth=False)
    fx.set_target(20.0)
    if abs(fx.bezier_step() - 20.0) > 1e-9:
        print("FAIL fixed period step"); ok = False
    # 2) amplitude-modulated 5 Hz train (200 ms period) -> boundary ~5 Hz
    det = ThetaPLLBezier()
    b = 0
    for i in range(250):
        ph = (i % 10) / 10.0
        env = 0.05 + 0.15 * (0.5 - 0.5 * math.cos(TWO_PI * ph))
        out = det.step(env)
        b += 1 if out[0] else 0
    if not (20 <= b <= 28) or not (4.0 <= det.rate_sps <= 6.0):
        print("FAIL 5 Hz lock", b, det.rate_sps); ok = False
    # 3) silence: no boundary, gate closed, phase frozen
    det = ThetaPLLBezier()
    b = sum(1 for _ in range(150) if det.step(0.0)[0])
    if b != 0 or det.gate:
        print("FAIL silence ghost", b, det.gate); ok = False
    # 4) frequency clamp at both ends
    bz2 = BezierPeriodCurve(10.0, 50.0 / 8.0, 50.0 / 2.0, 20.0, True)
    bz2.set_target(1.0)
    for _ in range(30):
        v = bz2.bezier_step()
    if abs(v - 50.0 / 8.0) > 1e-6:
        print("FAIL fmax clamp", v); ok = False
    bz2.set_target(100.0)
    for _ in range(30):
        v = bz2.bezier_step()
    if abs(v - 50.0 / 2.0) > 1e-6:
        print("FAIL fmin clamp", v); ok = False
    print("theta_pll_bezier self-test PASS" if ok else "theta_pll_bezier self-test FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(_self_test())
