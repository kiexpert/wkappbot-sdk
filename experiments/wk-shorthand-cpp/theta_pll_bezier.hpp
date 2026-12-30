// theta_pll_bezier.hpp — energy-gated theta-PLL syllable-rhythm tracker with a
// cubic-Bezier period curve (C++20 port of ThetaPLLBezierLong, the deque-rebase
// long-stream fix of theta_pll_bezier.py).
//
//   * 20 ms frame, pure scalar math (no STL containers, zero heap allocation)
//   * 127-slot monotonic deques (floor_win + 2 = 127) with pointer rebasing so
//     arbitrarily long streams never overflow (the "a03e56f" rebase fix)
//   * 4-control-point cubic Bezier period curve (smoothstep, C1 at both ends)
//   * optional Delta-tempo hint detector (TempoHinter)
//
// Public state of one step is a plain struct (no allocation):
//   boundary, rate_sps, period_ms, gate, phi, locked, theta_env, run_frames
#pragma once

#include <cmath>
#include <cstdint>
#include <algorithm>

namespace wk {

inline constexpr double kPi = 3.14159265358979323846;
inline constexpr double kTwoPi = 2.0 * kPi;
inline constexpr double kTiny = 1e-9;

inline double wrap_pi(double x) {
    x = std::fmod(x + kPi, kTwoPi);
    if (x <= 0.0) x += kTwoPi;
    return x - kPi;
}

inline double wrap_2pi(double x) {
    if (x >= kTwoPi || x < 0.0) {
        x = std::fmod(x, kTwoPi);
        if (x < 0.0) x += kTwoPi;
    }
    return x;
}

inline double db_of(double rms) {
    return 20.0 * std::log10(rms > kTiny ? rms : kTiny);
}

// --------------------------------------------------------------------------
// Cubic Bezier period curve (4 control points, x = 0, 1/3, 2/3, 1).
// ordinates (P0,P1,P2,P3) = (T_start, T_start, T_target, T_target) -> smoothstep.
// --------------------------------------------------------------------------
struct BezierPeriodCurve {
    double t_min = 6.25;
    double t_max = 25.0;
    double span = 16.0;
    bool smooth = true;
    double p0 = 10.0, p1 = 10.0, p2 = 10.0, p3 = 10.0;
    double u = 1.0;
    double value = 10.0;

    void init(double t_init_frames, double t_min_frames, double t_max_frames,
              double span_frames, bool smooth_) {
        t_min = t_min_frames;
        t_max = t_max_frames;
        span = span_frames > 1.0 ? span_frames : 1.0;
        smooth = smooth_;
        double t0 = t_init_frames < t_min ? t_min : (t_init_frames > t_max ? t_max : t_init_frames);
        p0 = p3 = t0;
        p1 = p2 = t0;
        u = 1.0;
        value = t0;
    }

    inline double clamp_t(double x) const {
        return x < t_min ? t_min : (x > t_max ? t_max : x);
    }

    void set_target(double t_target_frames) {
        double t3 = clamp_t(t_target_frames);
        if (!smooth) {
            p0 = p1 = p2 = p3 = t3;
            u = 1.0;
            value = t3;
            return;
        }
        double t0 = clamp_t(value);
        p0 = t0;
        p1 = t0;   // zero start tangent
        p2 = t3;   // zero end tangent
        p3 = t3;
        u = 0.0;
        value = t0;
    }

    // Advance u by du (default 1/span) and evaluate the cubic Bezier.
    inline double bezier_step(double du = -1.0) {
        if (u < 1.0) {
            double step = (du >= 0.0) ? du : (1.0 / span);
            double un = u + step;
            u = un < 1.0 ? un : 1.0;
            double uu = u, v = 1.0 - uu;
            value = (v * v * v) * p0 + (3.0 * v * v * uu) * p1
                  + (3.0 * v * uu * uu) * p2 + (uu * uu * uu) * p3;
        }
        return value;
    }
};

// --------------------------------------------------------------------------
// ThetaPLLBezierLong — 20 ms frames, fixed-size 127-slot monotonic deques.
// --------------------------------------------------------------------------
class ThetaPLLBezierLong {
public:
    static constexpr int kFrameMs = 20;
    static constexpr double kFps = 1000.0 / 20.0;        // 50
    static constexpr double kFMin = 2.0;
    static constexpr double kFMax = 8.0;
    static constexpr double kRefractoryFrames = 100.0 / 20.0;  // 5
    static constexpr double kGateOnDb = 8.0;
    static constexpr double kGateOffDb = 3.0;
    static constexpr int kFloorWin = 125;                 // 2500 ms / 20 ms
    static constexpr int kDequeCap = 127;                 // floor_win + 2
    static constexpr int kHangFrames = 4;                 // 80 ms
    static constexpr int kRelockGapFrames = 7;            // 140 ms
    static constexpr int kMinGateRun = 4;                 // 80 ms
    static constexpr int kEnvSmoothFrames = 3;
    static constexpr double kKp = 0.5;
    static constexpr double kEmaAlpha = 0.35;
    static constexpr double kMinDbfs = -62.0;
    static constexpr double kPeakRatio = 0.12;
    static constexpr double kZcrMin = 0.030;
    static constexpr double kHfMin = 0.014;
    static constexpr double kSpanFrames = 320.0 / 20.0;   // 16
    static constexpr double kTMinFrames = kFps / kFMax;   // 6.25
    static constexpr double kTMaxFrames = kFps / kFMin;   // 25

    struct StepOut {
        bool boundary = false;
        double rate_sps = 1.0;
        double period_ms = 200.0;
        bool gate = false;
        double phi = 0.0;
        bool locked = false;
        double env = 0.0;
        int run_frames = 0;
    };

    ThetaPLLBezierLong() { reset(); }

    // Opt-in tempo-adaptive timing (default OFF).  When on, the envelope
    // smoothing, peak refractory and minimum gate-run windows scale down with
    // the tracked syllable period (t_ema_frames_) below the 10-frame (200 ms)
    // reference, so faster speech or faster playback is not clipped by
    // constants tuned for that reference.  With the switch off (default) every
    // value is bit-identical to the fixed-window tracker.
    void set_tempo_adapt(bool on) {
        tempo_adapt_ = on;
        adapt_scale_ = 1.0;
    }
    bool tempo_adapt() const { return tempo_adapt_; }
    double adapt_scale() const { return adapt_scale_; }

    // Opt-in voiceless-onset relaxation (default OFF; LatticeConfig::whisper_onset,
    // --whisper-onset).  A voiceless syllable whose vowel is shorter than the
    // 80 ms minimum gate run (4 frames) peaks after 1-3 gate frames, so the
    // fixed-window tracker drops it.  When this switch is on and the caller
    // marks the frame voiceless (whisper_like), the minimum gate run is lowered
    // to 2 frames (40 ms); every other constant is unchanged and with the
    // switch off (default) the tracker is bit-identical to before.
    void set_whisper_onset(bool on) { whisper_onset_ = on; }
    bool whisper_onset() const { return whisper_onset_; }

    void reset() {
        n_ = 0;
        db_hist_[0] = db_hist_[1] = db_hist_[2] = 0.0;
        db_hist_n_ = 0;
        fh_ = ft_ = 0;
        mh_ = mt_ = 0;
        floor_db_ = -90.0;
        peak_ref_ = 0.0;
        gate_ = false;
        prev_gate_ = false;
        prev_run_frames_ = 0;
        hang_ = 0;
        run_frames_ = 0;
        off_frames_ = 0;
        env_hist_[0] = env_hist_[1] = env_hist_[2] = 0.0;
        env_n_ = 0;
        theta_env_ = 0.0;
        env_prev2_ = 0.0;
        env_prev1_ = 0.0;
        phi_ = 0.0;
        locked_ = false;
        period_curve_.init(kFps / 5.0, kTMinFrames, kTMaxFrames, kSpanFrames, true);
        t_ema_frames_ = kFps / 5.0;
        adapt_scale_ = 1.0;
        have_interval_ = false;
        last_boundary_frame_ = -100000;
        boundaries_ = 0;
        rate_sps_ = 1.0 / (period_curve_.value / kFps);
        last_boundary_ = false;
        overflow_ = 0;
        rebase_count_ = 0;
    }

    // Feed one 20 ms frame's linear RMS (0..1) and the cheap wind/hum guards.
    // Pass zcr_na=true / hf_na=true to disable a guard (Python None).
    // spectral_ok=false blocks the gate from OPENING on this frame only (the
    // low-frequency guard's high-band share test; default true = unchanged).
    // whisper_like marks a voiceless frame for the opt-in whisper_onset mode.
    StepOut step(double rms, double zcr = 0.0, double hf_ratio = 0.0,
                 bool zcr_na = false, bool hf_na = false,
                 bool spectral_ok = true, bool whisper_like = false) {
        const int frame = n_;
        ++n_;
        const double db = db_of(rms);
        const double db_med = median3(db);
        update_floor(db_med);
        const double floor = floor_db_;
        const double on_thr = std::max(floor + kGateOnDb, kMinDbfs);
        const double off_thr = std::max(floor + kGateOffDb, kMinDbfs);
        const bool zcr_ok = (zcr_na || zcr >= kZcrMin) && (hf_na || hf_ratio >= kHfMin);

        // theta-band sonority envelope: 3-frame moving average of linear RMS.
        // Tempo-adaptive mode (opt-in) shortens the window when the tracked
        // period is below the 10-frame reference: 3 -> 2 -> 1 frames.
        env_hist_[0] = env_hist_[1];
        env_hist_[1] = env_hist_[2];
        env_hist_[2] = rms;
        if (env_n_ < kEnvSmoothFrames) ++env_n_;
        const int env_frames =
            (tempo_adapt_ && adapt_scale_ < 0.999) ? (adapt_scale_ >= 0.75 ? 2 : 1) : kEnvSmoothFrames;
        double env = 0.0;
        for (int i = kEnvSmoothFrames - env_frames; i < kEnvSmoothFrames; ++i) env += env_hist_[i];
        env /= (double)env_frames;
        theta_env_ = env;

        // energy gate with hysteresis + hangover
        if (!gate_) {
            ++off_frames_;
            if (db_med > on_thr && zcr_ok && spectral_ok) {
                gate_ = true;
                hang_ = kHangFrames;
                run_frames_ = 0;
                off_frames_ = 0;
            } else {
                if (locked_ && off_frames_ >= kRelockGapFrames) {
                    phi_ = 0.0;
                    env_prev2_ = 0.0;
                    env_prev1_ = 0.0;
                    locked_ = false;
                    last_boundary_frame_ = -1;
                }
            }
        } else {
            if (db_med > off_thr && zcr_ok) {
                hang_ = kHangFrames;
            } else if (hang_ > 0) {
                --hang_;
            } else {
                gate_ = false;
                off_frames_ = 1;
                run_frames_ = 0;
            }
        }

        update_peak_ref(env);

        bool boundary = false;
        const int boundary_frame = frame - 1;  // local maximum confirmed at this frame
        if (gate_) {
            ++run_frames_;
            off_frames_ = 0;
            const double t_frames = period_curve_.bezier_step();
            const double omega = kTwoPi / t_frames;
            phi_ = wrap_2pi(phi_ + omega);
            const bool is_peak = (env_prev1_ > env_prev2_ && env_prev1_ >= env && env_prev1_ > 0.0);
            // Tempo-adaptive mode (opt-in) scales the minimum gate run and the
            // peak refractory with adapt_scale_ (5 -> 4 -> 3 -> 2 frames when
            // the tracked period is short); default keeps the fixed values.
            const bool adaptive_now = tempo_adapt_ && adapt_scale_ < 0.999;
            int gate_run_eff =
                adaptive_now ? std::max(2, std::min(4, (int)std::lround(4.0 * adapt_scale_))) : kMinGateRun;
            if (whisper_onset_ && whisper_like && gate_run_eff > 2) gate_run_eff = 2;
            const double refractory_eff =
                adaptive_now ? (double)std::max(2, std::min(5, (int)std::lround(5.0 * adapt_scale_)))
                             : kRefractoryFrames;
            if (is_peak && prev_gate_ && prev_run_frames_ >= gate_run_eff &&
                env_prev1_ >= kPeakRatio * peak_ref_) {
                const int since = boundary_frame - last_boundary_frame_;
                if ((double)since >= refractory_eff) {
                    boundary = true;
                    locked_ = true;
                    const double err = wrap_pi(0.0 - phi_);
                    phi_ = wrap_2pi(phi_ + kKp * err);
                    if (last_boundary_frame_ >= 0) {
                        const double t_meas = (double)since;
                        if (!have_interval_) {
                            t_ema_frames_ = t_meas;
                            have_interval_ = true;
                        } else {
                            t_ema_frames_ += kEmaAlpha * (t_meas - t_ema_frames_);
                        }
                        period_curve_.set_target(t_ema_frames_);
                    }
                    last_boundary_frame_ = boundary_frame;
                    last_boundary_ms_ = (double)boundary_frame * kFrameMs;
                    ++boundaries_;
                }
            }
        }
        // Tempo-adaptive timing scale (opt-in): 1.0 at or slower than the
        // 10-frame (200 ms) reference period, falling as the squared period
        // ratio down to a 0.55 floor.  Default (off) stays at 1.0 forever.
        if (tempo_adapt_) {
            double r = t_ema_frames_ / 10.0;
            if (r > 1.0) r = 1.0;
            double s = r * r;
            if (s < 0.55) s = 0.55;
            adapt_scale_ = s;
        } else {
            adapt_scale_ = 1.0;
        }
        env_prev2_ = env_prev1_;
        env_prev1_ = env;
        prev_gate_ = gate_;
        prev_run_frames_ = run_frames_;

        const double t_out = period_curve_.value;
        rate_sps_ = kFps / t_out;
        last_boundary_ = boundary;

        StepOut o;
        o.boundary = boundary;
        o.rate_sps = rate_sps_;
        o.period_ms = t_out * kFrameMs;
        o.gate = gate_;
        o.phi = phi_;
        o.locked = locked_;
        o.env = env;
        o.run_frames = run_frames_;
        return o;
    }

    // State accessors (read-only diagnostics).
    int frame_count() const { return n_; }
    int boundaries() const { return boundaries_; }
    bool gate() const { return gate_; }
    double floor_db() const { return floor_db_; }
    double peak_ref() const { return peak_ref_; }
    double period_frames() const { return period_curve_.value; }
    double rate_sps() const { return rate_sps_; }
    int64_t overflow() const { return overflow_; }
    int64_t rebase_count() const { return rebase_count_; }
    int floor_head() const { return fh_; }
    int floor_tail() const { return ft_; }
    int peak_head() const { return mh_; }
    int peak_tail() const { return mt_; }

private:
    static inline double median3_vals(double a, double b, double c) {
        if (a > b) std::swap(a, b);
        if (b > c) std::swap(b, c);
        if (a > b) b = a;
        return b;
    }

    double median3(double db) {
        db_hist_[0] = db_hist_[1];
        db_hist_[1] = db_hist_[2];
        db_hist_[2] = db;
        if (db_hist_n_ < 3) ++db_hist_n_;
        if (db_hist_n_ == 1) return db;
        if (db_hist_n_ == 2) return 0.5 * (db_hist_[1] + db_hist_[2]);
        return median3_vals(db_hist_[0], db_hist_[1], db_hist_[2]);
    }

    // Rebase the live slice [h, t) to index 0 — arithmetically identical to the
    // original absolute-pointer deque, but never walks past the 127-slot array.
    inline void rebase(int32_t* idxs, double* vals, int& h, int& t, int cap) {
        if (t > cap - 6 || h > 16) {
            const int n = t - h;
            if (n > 0) {
                for (int i = 0; i < n; ++i) {
                    vals[i] = vals[h + i];
                    idxs[i] = idxs[h + i];
                }
            }
            h = 0;
            t = n;
            ++rebase_count_;
        }
    }

    void update_floor(double db_med) {
        rebase(floor_idx_, floor_val_, fh_, ft_, kDequeCap);
        const int i = n_;
        while (ft_ > fh_ && floor_val_[ft_ - 1] >= db_med) --ft_;
        if (ft_ >= 0 && ft_ < kDequeCap) {
            floor_val_[ft_] = db_med;
            floor_idx_[ft_] = i;
            ++ft_;
        } else {
            ++overflow_;
        }
        const int lo = i - kFloorWin + 1;
        while (ft_ > fh_ && floor_idx_[fh_] < lo) ++fh_;
        floor_db_ = floor_val_[fh_];
        rebase(floor_idx_, floor_val_, fh_, ft_, kDequeCap);
    }

    void update_peak_ref(double amp) {
        rebase(max_idx_, max_val_, mh_, mt_, kDequeCap);
        const int i = n_ - 1;
        while (mt_ > mh_ && max_val_[mt_ - 1] <= amp) --mt_;
        if (mt_ >= 0 && mt_ < kDequeCap) {
            max_val_[mt_] = amp;
            max_idx_[mt_] = i;
            ++mt_;
        } else {
            ++overflow_;
        }
        const int lo = i - kFloorWin + 1;
        while (mt_ > mh_ && max_idx_[mh_] < lo) ++mh_;
        peak_ref_ = max_val_[mh_];
        rebase(max_idx_, max_val_, mh_, mt_, kDequeCap);
    }

    int n_ = 0;
    double db_hist_[3] = {0.0, 0.0, 0.0};
    int db_hist_n_ = 0;

    int32_t floor_idx_[kDequeCap] = {0};
    double floor_val_[kDequeCap] = {0.0};
    int fh_ = 0, ft_ = 0;

    int32_t max_idx_[kDequeCap] = {0};
    double max_val_[kDequeCap] = {0.0};
    int mh_ = 0, mt_ = 0;

    double floor_db_ = -90.0;
    double peak_ref_ = 0.0;
    bool gate_ = false;
    bool prev_gate_ = false;
    int prev_run_frames_ = 0;
    int hang_ = 0;
    int run_frames_ = 0;
    int off_frames_ = 0;

    double env_hist_[3] = {0.0, 0.0, 0.0};
    int env_n_ = 0;
    double theta_env_ = 0.0;
    double env_prev2_ = 0.0;
    double env_prev1_ = 0.0;
    double phi_ = 0.0;
    bool locked_ = false;
    BezierPeriodCurve period_curve_;
    double t_ema_frames_ = 10.0;
    bool tempo_adapt_ = false;
    bool whisper_onset_ = false;
    double adapt_scale_ = 1.0;
    bool have_interval_ = false;
    int last_boundary_frame_ = -100000;
    int boundaries_ = 0;
    double rate_sps_ = 1.0;
    bool last_boundary_ = false;
    double last_boundary_ms_ = -1.0;
    int64_t overflow_ = 0;
    int64_t rebase_count_ = 0;
};

// --------------------------------------------------------------------------
// TempoHinter — causal Delta-tempo hint detector on theta-PLL boundary intervals.
// (w=3, ratio_thr=1.40, sustain=1, gap_s=0.8, cooldown_events=8; 1 B hint)
// --------------------------------------------------------------------------
class TempoHinter {
public:
    static constexpr int kW = 3;
    static constexpr int kMaxIvs = 2 * kW + 2;
    static constexpr double kRatioThr = 1.40;
    static constexpr int kSustain = 1;
    static constexpr double kGapS = 0.8;
    static constexpr int kCooldownEvents = 8;

    struct Hint {
        bool fired = false;
        double time_s = 0.0;
        double ratio_est = 0.0;
        int direction = 0;
    };

    void reset() {
        n_ivs_ = 0;
        have_last_ = false;
        last_t_ = 0.0;
        cool_ = 0;
        dev_ = 0;
        dev_dir_ = 0;
    }

    // interval_frames < 0 means "none" (first boundary / after relock gap).
    Hint on_boundary(double time_s, int interval_frames) {
        Hint h;
        if (interval_frames < 0 || !have_last_ || (time_s - last_t_) > kGapS) {
            n_ivs_ = 0;
            have_last_ = true;
            last_t_ = time_s;
            cool_ = 0;
            dev_ = 0;
            dev_dir_ = 0;
            return h;
        }
        if (n_ivs_ < kMaxIvs) {
            ivs_[n_ivs_++] = (double)interval_frames;
        } else {
            for (int i = 1; i < kMaxIvs; ++i) ivs_[i - 1] = ivs_[i];
            ivs_[kMaxIvs - 1] = (double)interval_frames;
        }
        last_t_ = time_s;
        if (n_ivs_ > 2 * kW) {
            for (int i = 1; i < n_ivs_; ++i) ivs_[i - 1] = ivs_[i];
            --n_ivs_;
        }
        if (cool_ > 0) {
            --cool_;
            return h;
        }
        if (n_ivs_ < 2 * kW) return h;
        double a[kW], b[kW];
        for (int i = 0; i < kW; ++i) a[i] = ivs_[kW + i];
        for (int i = 0; i < kW; ++i) b[i] = ivs_[i];
        for (int i = 1; i < kW; ++i) {  // insertion sort, kW = 3
            double v = a[i];
            int j = i - 1;
            while (j >= 0 && a[j] > v) { a[j + 1] = a[j]; --j; }
            a[j + 1] = v;
        }
        for (int i = 1; i < kW; ++i) {
            double v = b[i];
            int j = i - 1;
            while (j >= 0 && b[j] > v) { b[j + 1] = b[j]; --j; }
            b[j + 1] = v;
        }
        const double mR = a[kW / 2];
        const double mB = b[kW / 2];
        const double ratio = mB / (mR > 1e-6 ? mR : 1e-6);
        int d = 0;
        if (ratio >= kRatioThr) d = 1;
        else if (ratio <= 1.0 / kRatioThr) d = -1;
        if (d != 0 && d == dev_dir_) ++dev_;
        else if (d != 0) { dev_dir_ = d; dev_ = 1; }
        else { dev_ = 0; dev_dir_ = 0; }
        if (dev_ >= kSustain) {
            h.fired = true;
            h.time_s = time_s;
            h.ratio_est = ratio;
            h.direction = d;
            n_ivs_ = 0;
            cool_ = kCooldownEvents;
            dev_ = 0;
            dev_dir_ = 0;
        }
        return h;
    }

private:
    double ivs_[kMaxIvs] = {0.0};
    int n_ivs_ = 0;
    bool have_last_ = false;
    double last_t_ = 0.0;
    int cool_ = 0;
    int dev_ = 0;
    int dev_dir_ = 0;
};

}  // namespace wk
