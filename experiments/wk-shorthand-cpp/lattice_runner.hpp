// lattice_runner.hpp — WK Shorthand multi-thread-friendly syllable core (C++20).
//
//   * 10 ms hop (160 int16 @ 16 kHz), 512-point Hann frame -> 8-band energy
//   * 20 ms theta-PLL frame (ThetaPLLBezierLong, 127-slot rebase deque)
//   * Overlapping Per-Syllable Lattice (N-word hangover, max_ttl cap)
//   * Echo Shadow Track (delayed, attenuated copy suppression)
//   * Optional Delta-tempo hint (1 B)
//   * Event output hook: on_event(const WkEvent&)  [virtual] + C-style hook
//   * Zero heap allocation inside step() after reset() (all scratch is inline,
//     event vectors are reserved up-front)
//
// This is a faithful port of the confirmed Python reference
// (syllable-lattice-echo/lattice_lib.py + ThetaPLLBezierLong) and the JS
// WKCore port; rounding matches Python round() (correctly rounded, ties-even).
#pragma once

#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <algorithm>
#include <array>
#include <vector>

#include "theta_pll_bezier.hpp"
#include "resonance_candidates.hpp"

namespace wk {

inline constexpr int kSR = 16000;
inline constexpr int kHop = 160;    // 10 ms
inline constexpr int kFrame = 320;  // 20 ms
inline constexpr int kNfft = 512;
inline constexpr int kBufLen = 4 * kHop;  // 640 rolling samples
inline constexpr int kRingLen = 4096;

// Python-compatible rounding (round(x, digits)): correctly rounded decimal,
// ties-to-even, via the C library's printf (glibc is correctly rounded).
inline double py_round(double x, int digits) {
    if (!std::isfinite(x)) return x;
    char buf[64];
    std::snprintf(buf, sizeof(buf), "%.*f", digits, x);
    return std::strtod(buf, nullptr);
}
inline double r1(double x) { return py_round(x, 1); }
inline double r3(double x) { return py_round(x, 3); }
inline double r4(double x) { return py_round(x, 4); }
inline double r6(double x) { return py_round(x, 6); }

// ---------------------------------------------------------------- static tables
struct WkTables {
    double hann[kNfft];
    int8_t band_of_bin[kNfft / 2 + 1];
    uint16_t fft_rev[kNfft];
    double fft_cos[kNfft / 2];
    double fft_sin[kNfft / 2];
    double power_floor;
};

inline const WkTables& wk_tables() {
    static const WkTables t = [] {
        WkTables tt{};
        static constexpr int kEdges[9] = {70, 1021, 1397, 1699, 2647, 3557, 4919, 7507, 11197};
        for (int i = 0; i < kNfft; ++i) {
            tt.hann[i] = 0.5 - 0.5 * std::cos(kTwoPi * i / (double)(kNfft - 1));
        }
        for (int i = 0; i <= kNfft / 2; ++i) {
            double bfreq = i * 16000.0 / kNfft;
            int8_t b = -1;
            for (int k = 0; k < 8; ++k) {
                if (kEdges[k] <= bfreq && bfreq < kEdges[k + 1]) { b = (int8_t)k; break; }
            }
            tt.band_of_bin[i] = b;
        }
        for (int i = 0; i < kNfft; ++i) {
            int rx = i, rr = 0;
            for (int b = 0; b < 9; ++b) { rr = (rr << 1) | (rx & 1); rx >>= 1; }
            tt.fft_rev[i] = (uint16_t)rr;
        }
        for (int i = 0; i < kNfft / 2; ++i) {
            tt.fft_cos[i] = std::cos(kTwoPi * i / (double)kNfft);
            tt.fft_sin[i] = -std::sin(kTwoPi * i / (double)kNfft);
        }
        tt.power_floor = kNfft * 1e-6;
        return tt;
    }();
    return t;
}

// In-place radix-2 DFT of a 512-point complex buffer (same tables/order as the
// per-hop 8-band FFT: X[k] = sum x[n] exp(-j 2*pi*k*n/N)).
inline void fft512(double* re, double* im, const WkTables& tb) {
    for (int i = 0; i < kNfft; ++i) {
        int j = tb.fft_rev[i];
        if (j > i) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    for (int size = 2; size <= kNfft; size <<= 1) {
        const int half = size >> 1;
        const int step = kNfft / size;
        for (int i = 0; i < kNfft; i += size) {
            for (int j = 0; j < half; ++j) {
                const int k = j * step;
                const double wr = tb.fft_cos[k];
                const double wi = tb.fft_sin[k];
                const int a = i + j;
                const int b = a + half;
                const double xr = re[b] * wr - im[b] * wi;
                const double xi = re[b] * wi + im[b] * wr;
                re[b] = re[a] - xr;
                im[b] = im[a] - xi;
                re[a] += xr;
                im[a] += xi;
            }
        }
    }
}

// ---------------------------------------------------------------- Syllable T-zero (phase-0) onset analysis
// Opt-in (LatticeConfig::phase0, default OFF): executed ONCE per confirmed
// syllable onset (event-triggered; the full-band FFT count equals the number
// of emitted syllable events, not one FFT per 10 ms hop).  One 512-point Hann
// FFT on the onset window -> four scalars from the same spectrum:
//
//   t0_ms            common phase-zero origin (Syllable T-zero), stream ms:
//                    energy-weighted circular mean of adjacent-bin phase
//                    differences gives the linear phase slope -> origin offset
//                    d (samples) inside the 512 window.
//   ipc              inter-band phase coherence |mean exp(j(phi[k+D]-phi[k]))|
//                    in [0,1] (same definition as the confirmed IPC research
//                    scalar: D=2, rel=0.08, min_pairs=3, floor -55 dBFS).
//   mixed_guard      energy-weighted share of high-energy bins whose aligned
//                    phase residual |wrap(phi_aligned[k]-phi0)| exceeds pi/6
//                    (Mixed Guard Band flag, 0..1).
//   aligned_residual energy-weighted mean |aligned phase residual| in rad
//                    (0..pi; pi when no coherent t0 estimate exists).
//
// Zero-point alignment (Syllable T-zero):
//   phi_aligned[k] = wrap(phi[k] + 2*pi*k*t0/N)
// makes the onset's phases collapse onto one common phase offset phi0: shifting
// the same impulse by any dt shifts t0 by dt and leaves phi_aligned unchanged.
//
// No heap allocation: all scratch is fixed-size inside the analyzer.
struct Phase0Result {
    double t0_ms = 0.0;
    double ipc = 0.0;
    double mixed_guard = 1.0;
    double aligned_residual = kPi;
    bool valid = false;
};

class Phase0Analyzer {
public:
    static constexpr int kWin = kNfft;            // 512-point onset FFT
    static constexpr int kBins = kNfft / 2 + 1;   // 257 one-sided bins
    static constexpr int kD = 2;                  // IPC bin gap (confirmed research scalar)
    static constexpr double kRel = 0.08;          // high-energy bin: |S[k]| >= rel * max|S|
    static constexpr int kMinPairs = 3;
    static constexpr double kFloorDb = -55.0;     // frame dBFS floor (silence = no evidence)
    static constexpr int kKB0 = 2;                // 62.5 Hz
    static constexpr int kKB1 = 250;              // 7812 Hz
    static constexpr double kGuardResid = kPi / 6.0;  // mixed-guard residual threshold (30 deg)
    static constexpr double kRateMs = 16.0;       // 16 kHz -> samples per ms

    void reset() {
        valid_ = false;
        d_samples_ = 0.0;
        phi0_ = 0.0;
        max_mag_ = 0.0;
        for (int k = 0; k < kBins; ++k) {
            mag_[k] = 0.0;
            phi_[k] = 0.0;
        }
    }

    // pcm: 512 int16 samples of the onset window; window_start_sample: stream
    // sample index of pcm[0] (sets the absolute time of t0_ms).
    Phase0Result analyze(const int16_t* pcm, int64_t window_start_sample) {
        const WkTables& tb = wk_tables();
        double w2 = 0.0;
        for (int i = 0; i < kNfft; ++i) {
            const double x = (double)pcm[i] / 32768.0;
            re_[i] = x * tb.hann[i];
            im_[i] = 0.0;
            w2 += tb.hann[i] * tb.hann[i];
        }
        fft512(re_, im_, tb);
        double sum2 = 0.0, mx = 0.0;
        for (int k = 0; k < kBins; ++k) {
            const double p = re_[k] * re_[k] + im_[k] * im_[k];
            mag_[k] = std::sqrt(p);
            phi_[k] = std::atan2(im_[k], re_[k]);
            sum2 += p;  // one-sided energy (same scale as the research reference rfft)
            if (mag_[k] > mx) mx = mag_[k];
        }
        max_mag_ = mx;
        valid_ = false;
        d_samples_ = 0.0;
        phi0_ = 0.0;
        Phase0Result r;  // defaults: t0 0, ipc 0, mixed_guard 1, aligned_residual pi
        if (pcm == nullptr || mx <= 1e-12) return r;
        const double db = 10.0 * std::log10(sum2 / ((double)kNfft * w2) + 1e-12);
        if (db < kFloorDb) return r;

        const double thr = kRel * mx;
        // IPC: D=2 high-energy bin pairs -> |mean unit phasor| in [0,1].
        int np = 0;
        double sr = 0.0, si = 0.0;
        for (int k = kKB0; k < kKB1 - kD; ++k) {
            if (mag_[k] < thr || mag_[k + kD] < thr) continue;
            const double cr = re_[k + kD] * re_[k] + im_[k + kD] * im_[k];
            const double ci = im_[k + kD] * re_[k] - re_[k + kD] * im_[k];
            const double den = std::sqrt(cr * cr + ci * ci);
            if (den <= 1e-18) continue;
            sr += cr / den;
            si += ci / den;
            ++np;
        }
        r.ipc = (np >= kMinPairs) ? std::sqrt(sr * sr + si * si) / (double)np : 0.0;

        // Syllable T-zero: energy-weighted circular mean of adjacent-bin phase
        // differences (linear phase slope) -> origin offset d in [0, N).
        int n1 = 0;
        double zr = 0.0, zi = 0.0;
        for (int k = kKB0; k < kKB1 - 1; ++k) {
            if (mag_[k] < thr || mag_[k + 1] < thr) continue;
            const double cr = re_[k + 1] * re_[k] + im_[k + 1] * im_[k];
            const double ci = im_[k + 1] * re_[k] - re_[k + 1] * im_[k];
            const double den = std::sqrt(cr * cr + ci * ci);
            if (den <= 1e-18) continue;
            const double w = mag_[k] * mag_[k + 1];
            zr += w * cr / den;
            zi += w * ci / den;
            ++n1;
        }
        if (n1 < kMinPairs) return r;
        const double theta = std::atan2(zi, zr);
        double d = -theta * (double)kNfft / kTwoPi;
        d = std::fmod(d, (double)kNfft);
        if (d < 0.0) d += (double)kNfft;

        // Zero-point alignment phi_aligned[k] = wrap(phi[k] + 2*pi*k*t0/N);
        // common phase offset phi0 = energy-weighted circular mean of phi_aligned.
        double ar = 0.0, ai = 0.0;
        for (int k = kKB0; k < kKB1; ++k) {
            if (mag_[k] < thr) continue;
            const double pa = wrap_pi(phi_[k] + kTwoPi * (double)k * d / (double)kNfft);
            const double w = mag_[k] * mag_[k];
            ar += w * std::cos(pa);
            ai += w * std::sin(pa);
        }
        const double phi0 = std::atan2(ai, ar);
        double wsum = 0.0, wres = 0.0, wflag = 0.0;
        for (int k = kKB0; k < kKB1; ++k) {
            if (mag_[k] < thr) continue;
            const double pa = wrap_pi(phi_[k] + kTwoPi * (double)k * d / (double)kNfft);
            const double res = wrap_pi(pa - phi0);
            const double w = mag_[k] * mag_[k];
            wsum += w;
            wres += w * std::fabs(res);
            if (std::fabs(res) > kGuardResid) wflag += w;
        }
        if (wsum <= 0.0) return r;
        valid_ = true;
        d_samples_ = d;
        phi0_ = phi0;
        r.valid = true;
        r.t0_ms = ((double)window_start_sample + d) / kRateMs;
        r.mixed_guard = wflag / wsum;
        r.aligned_residual = wres / wsum;
        return r;
    }

    // Diagnostics for the contract test (valid after analyze()).
    bool valid() const { return valid_; }
    double d_samples() const { return d_samples_; }
    double phi0() const { return phi0_; }
    double max_mag() const { return max_mag_; }
    double bin_mag(int k) const { return (k >= 0 && k < kBins) ? mag_[k] : 0.0; }
    // phi_aligned[k] = wrap(phi[k] + 2*pi*k*d/N) for the last analyzed window.
    double aligned_phase(int k) const {
        if (k < 0 || k >= kBins) return 0.0;
        return wrap_pi(phi_[k] + kTwoPi * (double)k * d_samples_ / (double)kNfft);
    }

private:
    double re_[kNfft] = {0.0};
    double im_[kNfft] = {0.0};
    double mag_[kBins] = {0.0};
    double phi_[kBins] = {0.0};
    double d_samples_ = 0.0;
    double phi0_ = 0.0;
    double max_mag_ = 0.0;
    bool valid_ = false;
};

// ---------------------------------------------------------------- event / config
enum WkEventKind : uint8_t {
    WK_EV_SYLLABLE = 1,
    WK_EV_ECHO_SUPPRESSED = 2,
    WK_EV_REJECTED = 3,
    WK_EV_TEMPO_HINT = 4
};

struct WkEvent {
    WkEventKind kind = WK_EV_SYLLABLE;
    int32_t lang = 0;           // routing tag (0 = ko, 1 = en, ...)
    int64_t id = 0;
    int64_t frame = 0;
    double time_s = 0.0;
    double valley = 1.0;
    double period_s = 0.0;
    double rms = 0.0;
    double env = 0.0;
    int32_t votes = 0;
    bool bootstrap = false;
    // echo-suppressed events
    double parent_t = 0.0;
    double delay_ms = 0.0;
    double sim = 0.0;
    double wcorr = 0.0;
    double gain = 0.0;
    double env_ratio = 0.0;
    // tempo hint
    double ratio_est = 0.0;
    int32_t direction = 0;
    // opt-in fingerprint scalars (same 8-band energies as the boundary frame; no extra FFT)
    double bc[6] = {0.0, 0.0, 0.0, 0.0, 0.0, 0.0};  // 8-band log-energy DCT-II k=1..6
    double vtl_est = 0.0;                           // uncalibrated 8-band centroid VTL proxy (cm)
    // opt-in syllable T-zero onset analysis (cfg.phase0; 0 when off)
    double t0_ms = 0.0;           // common phase-zero origin (Syllable T-zero), stream ms
    double ipc = 0.0;             // inter-band phase coherence 0..1
    double mixed_guard = 0.0;     // Mixed Guard Band energy share 0..1
    double aligned_residual = 0.0;  // energy-weighted mean |aligned phase residual| (rad)
};

using WkEventHook = void (*)(const WkEvent& ev, void* ctx);

struct LatticeConfig {
    bool baseline = false;        // false = lattice (default), true = single-pass baseline
    int n_words = 2;              // N of Overlapping Per-Syllable Lattice
    double max_ttl = 2.00;
    double word_unit = 0.60;
    int max_tracks = 100;         // hard cap on concurrent lattice tracks
    int max_echo_tracks = 100;    // hard cap on concurrent echo shadows
    int min_votes = 2;
    double valley_thr = 0.70;
    double tol_s = 0.075;
    bool echo_shadow = false;
    bool phase0 = false;          // opt-in event-triggered onset FFT (Syllable T-zero), default OFF
    bool tempo_adapt = false;     // opt-in tempo-adaptive theta-PLL timing (default OFF; see theta_pll_bezier.hpp)
    bool lowfreq_guard = false;   // opt-in ~500 Hz high-pass theta input + high-band share gate + flat-noise guard (default OFF)
    bool whisper_onset = false;   // opt-in voiceless (low <300 Hz share) early-peak onset relaxation (default OFF)
    double echo_win_min = 0.035;
    double echo_win_max = 0.220;
    double echo_sim_thr = 0.90;
    double echo_gain_min = 0.12;
    double echo_gain_max = 0.90;
    double echo_wave_thr = 0.90;
    bool collect_events = true;   // store event arrays for stats/JSON
};

struct AcceptedEv {
    double time_s = 0.0;
    double valley = 1.0;
    double period_s = 0.0;
    double rms = 0.0;
    double env = 0.0;
    int32_t votes = 0;
    bool bootstrap = false;
};

struct RejectedEv {
    double time_s = 0.0;
    double valley = 1.0;
    int32_t votes = 0;
};

struct EchoEv {
    double time_s = 0.0;
    double parent_t = 0.0;
    double delay_ms = 0.0;
    double sim = 0.0;
    double wcorr = 0.0;
    double gain = 0.0;
    double env_ratio = 0.0;
};

struct TempoHintEv {
    double time_s = 0.0;
    double ratio_est = 0.0;
    int32_t direction = 0;
};

struct VoteStats {
    bool valid = false;
    int n = 0;
    double mean = 0.0, median = 0.0, p10 = 0.0, p90 = 0.0, minv = 0.0, maxv = 0.0;
};

struct LatticeMetrics {
    int64_t raw_candidates = 0;
    int64_t accepted = 0;
    int64_t rejected_votes = 0;
    int64_t echo_suppressed = 0;
    int64_t bootstrap_accepts = 0;
    int64_t expired_ttl = 0;
    int64_t expired_cap = 0;
    int64_t expired_echo = 0;
    int64_t cap_hit_events = 0;
    int64_t peak_tracks = 0;
    double mean_tracks = 0.0;
    int64_t peak_echoes = 0;
    double mean_echoes = 0.0;
    int64_t peak_total = 0;
    int64_t sum_tracks_frames = 0;
    int64_t sum_echo_frames = 0;
    int64_t n_theta_frames = 0;
    int64_t n_tempo_hints = 0;
    int64_t onset_fft_count = 0;  // event-triggered full-band onset FFTs executed (phase0)
    double mean_votes_accepted_nonbootstrap = 0.0;
    bool has_mean_votes = false;
    int64_t raw_ghost = 0;
    int64_t accepted_ghost = 0;
    double ghost_reduction_pct = 0.0;
    bool has_ghost_reduction = false;
    double rejected_share_pct = 0.0;
    VoteStats votes_all, votes_accepted, votes_rejected, votes_accepted_nonbootstrap;
    bool finalized = false;
};

// ---------------------------------------------------------------- LatticeRunner
class LatticeRunner {
public:
    static constexpr int kMaxTracksCap = 1024;
    static constexpr int kEchoLags = 26;

    struct Track {
        int64_t tid = 0;
        double born_t = 0.0, expiry_t = 0.0, period = 0.0, next_pred = 0.0, last_hit_t = 0.0;
        std::array<double, 8> last_desc{};
        double vmin = 1.0;
        int hits = 1;
        bool capped = false;
    };

    struct EchoShadow {
        int64_t sid = 0;
        double parent_t = 0.0, expiry_t = 0.0;
        std::array<double, 8> desc{};
        double env = 0.0;
        double match_sim = 0.0, match_wcorr = 0.0, match_ratio = 0.0, match_env_ratio = 0.0;
    };

    LatticeRunner() { init(LatticeConfig{}); }
    explicit LatticeRunner(const LatticeConfig& cfg) { init(cfg); }

    void init(const LatticeConfig& cfg) {
        cfg_ = cfg;
        if (cfg_.max_tracks > kMaxTracksCap) cfg_.max_tracks = kMaxTracksCap;
        if (cfg_.max_tracks < 1) cfg_.max_tracks = 1;
        if (cfg_.max_echo_tracks > kMaxTracksCap) cfg_.max_echo_tracks = kMaxTracksCap;
        if (cfg_.max_echo_tracks < 1) cfg_.max_echo_tracks = 1;
        ensure_lags();
        det_.set_tempo_adapt(cfg_.tempo_adapt);
        det_.set_whisper_onset(cfg_.whisper_onset);
        init_hpf();
        tracks_.reserve((size_t)cfg_.max_tracks + 1);
        echoes_.reserve((size_t)cfg_.max_echo_tracks + 1);
        reset();
    }

    void reset() {
        det_.reset();
        hinter_.reset();
        phase0_.reset();
        resonance_.reset();
        buf_.fill(0);
        audio_ring_.fill(0);
        hpf_buf_.fill(0.0);
        hpf1_.reset();
        hpf2_.reset();
        hop_low300_share_ = 1.0;
        hop_hi_share_ = 0.0;
        have_hop_shape_ = false;
        total_samples_ = 0;
        carry_len_ = 0;
        hop_idx_ = -1;
        frame_idx_ = -1;
        gate_run_accepted_ = 0;
        rms_ring_fi_.fill(-1);
        rms_ring_val_.fill(0.0);
        cur_fi_ = -1;
        last_raw_frame_ = -1;
        last_boundary_frame_ = -1;
        last_raw_rms_ = 0.0;
        tracks_.clear();
        echoes_.clear();
        next_tid_ = 0;
        next_sid_ = 0;
        m_ = LatticeMetrics{};
        votes_all_.clear();
        votes_accepted_.clear();
        votes_rejected_.clear();
        accepted_events_.clear();
        rejected_events_.clear();
        echo_events_.clear();
        raw_events_.clear();
        tempo_hints_.clear();
        sum_acc_votes_nonboot_ = 0;
        n_acc_nonboot_ = 0;
        // Reserve once (zero allocations inside step()).  Event storage is
        // capacity-capped: counts stay exact even if a multi-hour stream
        // exceeds the event-array capacity.
        if (cfg_.collect_events) {
            votes_all_.reserve(32768);
            votes_accepted_.reserve(16384);
            votes_rejected_.reserve(16384);
            accepted_events_.reserve(16384);
            rejected_events_.reserve(16384);
            echo_events_.reserve(8192);
            raw_events_.reserve(16384);
            tempo_hints_.reserve(4096);
        } else {
            // clear() keeps capacity: release what an earlier init (e.g. the
            // default ctor, collect_events=true) reserved, so a collect_events=0
            // runner holds no event storage (~3.6 MB per runner; needed for
            // 1,024-track fan-out where 1,024 x 3.6 MB does not fit).
            std::vector<int32_t>().swap(votes_all_);
            std::vector<int32_t>().swap(votes_accepted_);
            std::vector<int32_t>().swap(votes_rejected_);
            std::vector<AcceptedEv>().swap(accepted_events_);
            std::vector<RejectedEv>().swap(rejected_events_);
            std::vector<EchoEv>().swap(echo_events_);
            std::vector<AcceptedEv>().swap(raw_events_);
            std::vector<TempoHintEv>().swap(tempo_hints_);
        }
        finalized_ = false;
    }

    // Event hook (function pointer + context; zero allocation).
    void set_event_hook(WkEventHook hook, void* ctx) {
        hook_ = hook;
        hook_ctx_ = ctx;
    }
    void set_lang(int32_t lang) { lang_ = lang; }
    void set_resonance_enabled(bool enabled) { resonance_.enable(enabled); }
    // Opt-in low-frequency noise guard (default OFF; no-op flag change only).
    void set_lowfreq_guard(bool enabled) { cfg_.lowfreq_guard = enabled; }
    bool lowfreq_guard() const { return cfg_.lowfreq_guard; }
    // Opt-in voiceless short-vowel onset relaxation (default OFF).
    void set_whisper_onset(bool enabled) {
        cfg_.whisper_onset = enabled;
        det_.set_whisper_onset(enabled);
    }
    bool whisper_onset() const { return cfg_.whisper_onset; }
    const ResonanceCandidates& resonance() const { return resonance_; }

    // Feed exactly one 10 ms hop: 160 int16 samples starting at hop[offset].
    void step(const int16_t* hop, size_t offset = 0) {
        const WkTables& tb = wk_tables();
        ++hop_idx_;
        // slide 640-sample buffer left by one hop, append this hop
        std::memmove(buf_.data(), buf_.data() + kHop, (size_t)(kBufLen - kHop) * sizeof(int16_t));
        std::memcpy(buf_.data() + (kBufLen - kHop), hop + offset, (size_t)kHop * sizeof(int16_t));
        // Opt-in low-frequency guard: feed the same hop through the 4th-order
        // 500 Hz high-pass (cascaded biquads, zero allocation) into a parallel
        // 640-sample sliding buffer.  Default OFF: this block does not run.
        if (cfg_.lowfreq_guard) {
            std::memmove(hpf_buf_.data(), hpf_buf_.data() + kHop, (size_t)(kBufLen - kHop) * sizeof(double));
            for (int i = 0; i < kHop; ++i) {
                const double x = (double)hop[offset + i] / 32768.0;
                hpf_buf_[kBufLen - kHop + i] = hpf2_.run(hpf1_.run(x));
            }
        }
        // write this hop into the rolling audio ring
        int rp = (int)(total_samples_ % kRingLen);
        for (int i = 0; i < kHop; ++i) {
            audio_ring_[rp++] = hop[offset + i];
            if (rp == kRingLen) rp = 0;
        }
        total_samples_ += kHop;

        // ---- per-hop 512-point Hann frame -> 8-band energy ----
        bool has_be = false;
        bool has_resonance_fft = false;
        have_hop_shape_ = false;
        double spectrum_power = 0.0;
        std::array<double, 8> be{};
        if (hop_idx_ >= 3) {
            double pw = 0.0;
            for (int i = 0; i < kNfft; ++i) {
                double x = buf_[i] / 32768.0;
                tmp_[i] = x;
                pw += x * x;
            }
            spectrum_power = pw / kNfft;
            const bool original_fft = pw >= tb.power_floor;
            if (original_fft || (resonance_.enabled() && spectrum_power >= 3.16227766017e-8)) {
                for (int i = 0; i < kNfft; ++i) {
                    re_[i] = tmp_[i] * tb.hann[i];
                    im_[i] = 0.0;
                }
                fft512(re_, im_, tb);
                be.fill(0.0);
                for (int k = 0; k <= kNfft / 2; ++k) {
                    int band = tb.band_of_bin[k];
                    if (band >= 0) be[band] += re_[k] * re_[k] + im_[k] * im_[k];
                }
                if (cfg_.whisper_onset || cfg_.lowfreq_guard) {
                    // Low-band shape shares of the hop spectrum, opt-in only:
                    //   low300: 62.5-281.25 Hz share (bins 2..9) -> voiceless
                    //           estimate (clean voiced vowels carry F0 harmonics /
                    //           voice bar >=3%; breathy whisper <1%).
                    //   hi:     energy share above 1021 Hz -> car rumble / hum
                    //           stays below 5% on every frame while speech in
                    //           -5 dB noise keeps >= ~20%.
                    double e_low = 0.0, e_low1021 = 0.0, e_tot = 0.0;
                    for (int k = 1; k <= kNfft / 2; ++k) {
                        const double p = re_[k] * re_[k] + im_[k] * im_[k];
                        e_tot += p;
                        if (k >= 2 && k <= 9) e_low += p;
                        if (k <= 32) e_low1021 += p;
                    }
                    hop_low300_share_ = e_tot > 0.0 ? e_low / e_tot : 1.0;
                    hop_hi_share_ = e_tot > 0.0 ? 1.0 - e_low1021 / e_tot : 0.0;
                    have_hop_shape_ = true;
                }
                has_resonance_fft = true;
                has_be = original_fft;
            }
        }

        resonance_.observe(re_, im_, spectrum_power, has_resonance_fft, total_samples_ * 1000 / kSR);

        // ---- per-20 ms theta-PLL frame (every 2 hops) ----
        if ((hop_idx_ & 1) == 1 && hop_idx_ >= 1) {
            const int frOff = kBufLen - kFrame;  // 320
            double sum2 = 0.0;
            double full_sum2 = 0.0;
            for (int i = 0; i < kFrame; ++i) {
                const double ofx = buf_[frOff + i] / 32768.0;
                full_sum2 += ofx * ofx;
                const double fx = cfg_.lowfreq_guard ? hpf_buf_[frOff + i] : ofx;
                tmp_[i] = fx;
                sum2 += fx * fx;
            }
            const double rms = std::sqrt(sum2 / kFrame);
            const double full_rms = std::sqrt(full_sum2 / kFrame);
            int zc = 0;
            bool prev_neg = tmp_[0] < 0.0;
            for (int i = 1; i < kFrame; ++i) {
                bool neg = tmp_[i] < 0.0;
                if (neg != prev_neg) ++zc;
                prev_neg = neg;
            }
            const double zcr = zc / (double)(kFrame - 1);
            double hfsum = 0.0;
            for (int i = 1; i < kFrame; ++i) {
                double dd = tmp_[i] - tmp_[i - 1];
                hfsum += dd * dd;
            }
            const double hf = (hfsum / (kFrame - 1)) / (sum2 / kFrame + 1e-12);

            // Low-frequency guard: the theta-PLL sees the ~500 Hz high-pass
            // envelope.  A frame may not OPEN the gate unless its high-band
            // (>=500 Hz) amplitude share is >=22% AND its spectrum above
            // 1021 Hz carries >=5% of the hop energy: low-band-only car rumble
            // / hum frames (share <20%, >1021 Hz <4.2%) are rejected.
            bool spectral_ok = true;
            double hp_share = 1.0;
            if (cfg_.lowfreq_guard) {
                hp_share = full_rms > 1e-9 ? rms / full_rms : 0.0;
                spectral_ok = hp_share >= 0.22 && have_hop_shape_ && hop_hi_share_ >= 0.05;
            }
            bool whisper_like = false;
            if (cfg_.whisper_onset && have_hop_shape_) whisper_like = hop_low300_share_ < 0.02;
            const auto o = det_.step(rms, zcr, hf, false, false, spectral_ok, whisper_like);

            ++frame_idx_;
            const int64_t fi = frame_idx_;
            const double t = fi * 0.02;
            cur_fi_ = fi;
            rms_ring_fi_[(int)(fi & 127)] = fi;
            rms_ring_val_[(int)(fi & 127)] = rms;

            if (!o.gate) gate_run_accepted_ = 0;

            if (o.boundary) {
                resonance_.rhythm();
                ++m_.raw_candidates;
                double valley = 1.0;
                if (last_raw_frame_ >= 0) {
                    double vr = 0.0;
                    if (rms_between(last_raw_frame_, fi, vr)) valley = vr;
                }
                // Flat (no-valley) low-band frame: a noise plateau, not a syllable
                // onset.  Only evaluated when the low-frequency guard is on.
                const bool noise_flat = cfg_.lowfreq_guard && valley > cfg_.valley_thr && hp_share < 0.5;
                const double period_s = std::min(std::max(o.period_ms / 1000.0, 0.125), 0.50);
                std::array<double, 8> desc{};
                if (has_be) desc = desc_from_energy(be);

                // Opt-in fingerprint scalars from the same 8-band energies (no extra FFT).
                std::array<double, 6> bc{};
                double vtl_est = 0.0;
                if (has_be) {
                    bc = bc_from_energy(be);
                    vtl_est = vtl_from_energy(be);
                }
                auto attach_fp = [&bc, vtl_est](WkEvent& e) {
                    for (int k = 0; k < 6; ++k) e.bc[k] = bc[(size_t)k];
                    e.vtl_est = vtl_est;
                };

                const double ev_t = r3(t);
                const double ev_valley = r4(valley);
                const double ev_period = r4(period_s);
                const double ev_rms = r6(rms);
                const double ev_env = r6(o.env);
                const double raw_valley_for_ghost = ev_valley;
                if (raw_valley_for_ghost > cfg_.valley_thr) ++m_.raw_ghost;

                const int64_t cand_id = m_.raw_candidates - 1;
                last_raw_frame_ = fi;
                last_raw_rms_ = rms;
                if (cfg_.collect_events) {
                    push_cap(raw_events_, AcceptedEv{ev_t, ev_valley, ev_period, ev_rms, ev_env, 0, false});
                }

                // Delta-tempo hint (1 B only when rhythm changes)
                {
                    const int iv = last_boundary_frame_ >= 0 ? (int)(fi - last_boundary_frame_) : -1;
                    const auto hint = hinter_.on_boundary(ev_t, iv);
                    last_boundary_frame_ = fi;
                    if (hint.fired) {
                        ++m_.n_tempo_hints;
                        const double ratio_est = r3(hint.ratio_est);
                        if (cfg_.collect_events) {
                            push_cap(tempo_hints_, TempoHintEv{ev_t, ratio_est, hint.direction});
                        }
                        WkEvent he;
                        he.kind = WK_EV_TEMPO_HINT;
                        he.lang = lang_;
                        he.time_s = ev_t;
                        he.ratio_est = ratio_est;
                        he.direction = hint.direction;
                        attach_fp(he);
                        emit(he);
                    }
                }

                if (cfg_.baseline) {
                    bool have_em = false;
                    EchoMatch em{};
                    int16_t snap[kBufLen];
                    if (cfg_.echo_shadow) {
                        std::memcpy(snap, buf_.data(), sizeof(snap));
                        expire(t);
                        have_em = echo_match(t, desc, (float)o.env, snap, total_samples_, em);
                    }
                    if (have_em) {
                        ++m_.echo_suppressed;
                        push_echo_event(ev_t, t, em, desc, bc, vtl_est);
                    } else if (noise_flat) {
                        ++m_.rejected_votes;
                        WkEvent ev;
                        ev.kind = WK_EV_REJECTED;
                        ev.lang = lang_;
                        ev.id = cand_id;
                        ev.frame = fi;
                        ev.time_s = ev_t;
                        ev.valley = ev_valley;
                        ev.period_s = ev_period;
                        ev.rms = ev_rms;
                        ev.env = ev_env;
                        ev.votes = 0;
                        attach_fp(ev);
                        emit(ev);
                    } else {
                        ++m_.accepted;
                        if (cfg_.collect_events) {
                            push_cap(votes_all_, 1);
                            push_cap(votes_accepted_, 1);
                            push_cap(accepted_events_, AcceptedEv{ev_t, ev_valley, ev_period, ev_rms, ev_env, 1, false});
                        }
                        if (ev_valley > cfg_.valley_thr) ++m_.accepted_ghost;
                        WkEvent ev;
                        ev.kind = WK_EV_SYLLABLE;
                        ev.lang = lang_;
                        ev.id = cand_id;
                        ev.frame = fi;
                        ev.time_s = ev_t;
                        ev.valley = ev_valley;
                        ev.period_s = ev_period;
                        ev.rms = ev_rms;
                        ev.env = ev_env;
                        ev.votes = 1;
                        ev.bootstrap = false;
                        attach_fp(ev);
                        if (cfg_.phase0) apply_phase0(ev);
                        emit(ev);
                        if (cfg_.echo_shadow) spawn_echo(t, desc, (float)o.env);
                    }
                } else {
                    // ---- Overlapping Per-Syllable Lattice ----
                    expire(t);
                    if (valley < 1.0) {
                        for (auto& tr : tracks_) {
                            if (valley < tr.vmin) tr.vmin = valley;
                        }
                    }
                    bool have_em = false;
                    EchoMatch em{};
                    int16_t snap[kBufLen];
                    if (cfg_.echo_shadow) {
                        std::memcpy(snap, buf_.data(), sizeof(snap));
                        have_em = echo_match(t, desc, (float)o.env, snap, total_samples_, em);
                    }
                    if (have_em) {
                        ++m_.echo_suppressed;
                        push_echo_event(ev_t, t, em, desc, bc, vtl_est);
                    } else {
                        int votes = 0;
                        int nv = 0;
                        const int nt = (int)tracks_.size();
                        for (int i = 0; i < nt; ++i) {
                            const Track& tr = tracks_[i];
                            const double dt_hit = t - tr.last_hit_t;
                            const bool interval_ok = (0.075 <= dt_hit && dt_hit <= std::max(0.55, 2.20 * tr.period));
                            if (interval_ok && tr.vmin <= cfg_.valley_thr) {
                                ++votes;
                                voters_[nv++] = i;
                            }
                        }
                        if (cfg_.collect_events) push_cap(votes_all_, votes);
                        bool bootstrap = false;
                        bool accept;
                        int min_votes_eff = cfg_.min_votes;
                        if (cfg_.whisper_onset && whisper_like && min_votes_eff > 1) min_votes_eff = 1;
                        if (gate_run_accepted_ == 0) {
                            if (noise_flat) {
                                accept = false;
                            } else {
                                accept = true;
                                bootstrap = true;
                            }
                        } else if (votes >= min_votes_eff) {
                            accept = true;
                        } else if (votes >= 1 && nt < cfg_.min_votes) {
                            accept = true;
                            bootstrap = true;
                        } else {
                            accept = false;
                        }
                        if (accept) {
                            ++m_.accepted;
                            if (cfg_.collect_events) {
                                push_cap(votes_accepted_, votes);
                                push_cap(accepted_events_, AcceptedEv{ev_t, ev_valley, ev_period, ev_rms, ev_env, votes, bootstrap});
                            }
                            if (ev_valley > cfg_.valley_thr) ++m_.accepted_ghost;
                            if (bootstrap) {
                                ++m_.bootstrap_accepts;
                            } else {
                                sum_acc_votes_nonboot_ += votes;
                                ++n_acc_nonboot_;
                            }
                            ++gate_run_accepted_;
                            WkEvent ev;
                            ev.kind = WK_EV_SYLLABLE;
                            ev.lang = lang_;
                            ev.id = cand_id;
                            ev.frame = fi;
                            ev.time_s = ev_t;
                            ev.valley = ev_valley;
                            ev.period_s = ev_period;
                            ev.rms = ev_rms;
                            ev.env = ev_env;
                            ev.votes = votes;
                            ev.bootstrap = bootstrap;
                            attach_fp(ev);
                            if (cfg_.phase0) apply_phase0(ev);
                            emit(ev);
                        } else {
                            ++m_.rejected_votes;
                            if (cfg_.collect_events) {
                                push_cap(votes_rejected_, votes);
                                push_cap(rejected_events_, RejectedEv{ev_t, ev_valley, votes});
                            }
                            WkEvent ev;
                            ev.kind = WK_EV_REJECTED;
                            ev.lang = lang_;
                            ev.id = cand_id;
                            ev.frame = fi;
                            ev.time_s = ev_t;
                            ev.valley = ev_valley;
                            ev.period_s = ev_period;
                            ev.rms = ev_rms;
                            ev.env = ev_env;
                            ev.votes = votes;
                            attach_fp(ev);
                            emit(ev);
                        }
                        // only accepted events update the voting tracks' phase/period
                        if (accept) {
                            for (int k = 0; k < nv; ++k) {
                                Track& tr = tracks_[voters_[k]];
                                const double obs = std::max(0.08, t - tr.last_hit_t);
                                tr.period = 0.85 * tr.period + 0.15 * obs;
                                tr.period = std::min(std::max(tr.period, 0.125), 0.50);
                                tr.last_hit_t = t;
                                tr.last_desc = desc;
                                tr.vmin = 1.0;
                                tr.next_pred = t + tr.period;
                                ++tr.hits;
                            }
                        }
                        // every raw syllable-start candidate (except an echo) spawns
                        // its own sliding track; TTL/cap bounds how many overlap.
                        const bool ttl_hit_cap = (cfg_.n_words * cfg_.word_unit) > cfg_.max_ttl;
                        spawn_track(t, desc, period_s, ttl_hit_cap);
                        if (accept) spawn_echo(t, desc, (float)o.env);
                    }
                }
            }

            // snapshot concurrent counts (once per theta frame)
            const int nt = (int)tracks_.size();
            const int ne = (int)echoes_.size();
            if (nt > m_.peak_tracks) m_.peak_tracks = nt;
            if (ne > m_.peak_echoes) m_.peak_echoes = ne;
            if (nt + ne > m_.peak_total) m_.peak_total = nt + ne;
            m_.sum_tracks_frames += nt;
            m_.sum_echo_frames += ne;
            ++m_.n_theta_frames;
        }
        resonance_.finish_hop();
    }

    // Feed a contiguous PCM buffer of arbitrary length (hops of 160 samples).
    // Leftover samples (<160) are kept in an internal carry buffer for the
    // next call.  Returns the number of hops processed.
    size_t feed(const int16_t* pcm, size_t n_samples) {
        size_t processed = 0;
        size_t i = 0;
        if (carry_len_ > 0) {
            while (carry_len_ < kHop && i < n_samples) carry_[carry_len_++] = pcm[i++];
            if (carry_len_ == kHop) {
                step(carry_.data(), 0);
                carry_len_ = 0;
                ++processed;
            }
        }
        while (i + kHop <= n_samples) {
            step(pcm, i);
            i += kHop;
            ++processed;
        }
        while (i < n_samples && carry_len_ < kHop) carry_[carry_len_++] = pcm[i++];
        return processed;
    }

    // Flush a final partial hop by zero-padding (used at end of a stream).
    bool flush_partial() {
        if (carry_len_ == 0) return false;
        for (int i = (int)carry_len_; i < kHop; ++i) carry_[i] = 0;
        carry_len_ = 0;
        step(carry_.data(), 0);
        return true;
    }

    // Compute derived statistics (idempotent).
    const LatticeMetrics& finalize() {
        auto& m = m_;
        const int64_t nf = m.n_theta_frames > 1 ? m.n_theta_frames : 1;
        m.mean_tracks = r3(m.sum_tracks_frames / (double)nf);
        m.mean_echoes = r3(m.sum_echo_frames / (double)nf);
        if (cfg_.baseline) {
            m.peak_tracks = 1;
            m.mean_tracks = 1.0;
            m.peak_total = 1;
        }
        if (cfg_.collect_events) {
            m.votes_all = vote_stats(votes_all_);
            m.votes_accepted = vote_stats(votes_accepted_);
            m.votes_rejected = vote_stats(votes_rejected_);
        }
        // non-bootstrap accepted votes: use the stored flags when available,
        // otherwise the running sums.
        if (n_acc_nonboot_ > 0) {
            m.has_mean_votes = true;
            m.mean_votes_accepted_nonbootstrap = r3(sum_acc_votes_nonboot_ / (double)n_acc_nonboot_);
        } else if (m.bootstrap_accepts < m.accepted) {
            m.has_mean_votes = true;
            m.mean_votes_accepted_nonbootstrap = 0.0;
        }
        if (m.raw_ghost > 0) {
            m.has_ghost_reduction = true;
            m.ghost_reduction_pct = r1(100.0 * (double)(m.raw_ghost - m.accepted_ghost) / (double)m.raw_ghost);
        }
        const int64_t non_echo = m.accepted + m.rejected_votes;
        m.rejected_share_pct = non_echo > 0 ? r1(100.0 * (double)m.rejected_votes / (double)non_echo) : 0.0;
        m.finalized = true;
        finalized_ = true;
        return m_;
    }

    // ---------------------------------------------------------- accessors
    const LatticeConfig& config() const { return cfg_; }
    const LatticeMetrics& metrics() const { return m_; }
    int64_t hop_index() const { return hop_idx_; }
    int64_t frame_index() const { return frame_idx_; }
    int64_t total_samples() const { return total_samples_; }
    size_t track_count() const { return tracks_.size(); }
    size_t echo_count() const { return echoes_.size(); }
    int64_t theta_overflow() const { return det_.overflow(); }
    int64_t theta_rebase_count() const { return det_.rebase_count(); }
    const std::vector<AcceptedEv>& accepted_events() const { return accepted_events_; }
    const std::vector<RejectedEv>& rejected_events() const { return rejected_events_; }
    const std::vector<EchoEv>& echo_events() const { return echo_events_; }
    const std::vector<AcceptedEv>& raw_events() const { return raw_events_; }
    const std::vector<TempoHintEv>& tempo_hints() const { return tempo_hints_; }
    const std::vector<int32_t>& votes_all() const { return votes_all_; }
    const std::vector<int32_t>& votes_accepted() const { return votes_accepted_; }
    const std::vector<int32_t>& votes_rejected() const { return votes_rejected_; }
    const std::vector<Track>& tracks() const { return tracks_; }
    const std::vector<EchoShadow>& echoes() const { return echoes_; }

    // Event output hook — override in a subclass or set_event_hook().
    virtual void on_event(const WkEvent& ev) {
        if (hook_) hook_(ev, hook_ctx_);
    }

private:
    // 4th-order Butterworth high-pass (two cascaded transposed-free biquads,
    // direct form I; zero allocation).  Used only when lowfreq_guard is on.
    struct HpfStage {
        double b0 = 1.0, b1 = 0.0, b2 = 0.0, a1 = 0.0, a2 = 0.0;
        double x1 = 0.0, x2 = 0.0, y1 = 0.0, y2 = 0.0;
        void set(double fc, double q, double sr) {
            const double w0 = kTwoPi * fc / sr;
            const double c = std::cos(w0), s = std::sin(w0);
            const double alpha = s / (2.0 * q);
            const double nb0 = (1.0 + c) / 2.0, nb1 = -(1.0 + c), nb2 = nb0;
            const double a0 = 1.0 + alpha, na1 = -2.0 * c, na2 = 1.0 - alpha;
            b0 = nb0 / a0;
            b1 = nb1 / a0;
            b2 = nb2 / a0;
            a1 = -na1 / a0;
            a2 = -na2 / a0;
            reset();
        }
        void reset() { x1 = x2 = y1 = y2 = 0.0; }
        double run(double x) {
            const double y = b0 * x + b1 * x1 + b2 * x2 + a1 * y1 + a2 * y2;
            x2 = x1;
            x1 = x;
            y2 = y1;
            y1 = y;
            return y;
        }
    };

    void init_hpf() {
        // 500 Hz 4th-order Butterworth HPF at 16 kHz (Q = 0.5412 / 1.3066):
        // the ~500 Hz wall that removes the 45-70 Hz hum and 320 Hz car rumble.
        hpf1_.set(500.0, 0.54119610, (double)kSR);
        hpf2_.set(500.0, 1.30656296, (double)kSR);
    }

    struct EchoMatch {
        int idx = -1;
        double parent_t = 0.0;
        double corr = 0.0;
        double lag_s = 0.0;
        double ratio = 0.0;
        double sim = 0.0;
        double env_ratio = 0.0;
    };

    static std::array<double, 8> desc_from_energy(const std::array<double, 8>& be) {
        std::array<double, 8> v{};
        double n2 = 0.0;
        for (int i = 0; i < 8; ++i) {
            double x = std::sqrt(be[i] > 0.0 ? be[i] : 0.0);
            v[i] = x;
            n2 += x * x;
        }
        const double n = std::sqrt(n2);
        if (n <= 1e-12) return v;
        for (int i = 0; i < 8; ++i) v[i] /= n;
        return v;
    }

    // bc[1..6]: 8-band log-energy DCT-II (same definition as the r10 vocoder
    // fingerprint): r_b = E_b / sum E, l_b = ln(r_b + 1e-6), remove the band
    // mean (c0/gain), c_k = sum_b l'_b cos(pi k (b + 0.5) / 8), k = 1..6.
    static std::array<double, 6> bc_from_energy(const std::array<double, 8>& be) {
        std::array<double, 6> out{};
        double sum = 0.0;
        for (int i = 0; i < 8; ++i) sum += be[i];
        if (sum <= 0.0) return out;
        double l[8];
        double mean = 0.0;
        for (int b = 0; b < 8; ++b) {
            l[b] = std::log(be[b] / sum + 1e-6);
            mean += l[b];
        }
        mean /= 8.0;
        for (int k = 1; k <= 6; ++k) {
            double c = 0.0;
            for (int b = 0; b < 8; ++b) {
                c += (l[b] - mean) * std::cos(kPi * (double)k * ((double)b + 0.5) / 8.0);
            }
            out[(size_t)(k - 1)] = c;
        }
        return out;
    }

    // vtl_est: uncalibrated vocal-tract-length proxy (cm) from the energy-weighted
    // spectral centroid c (Hz) over the 8 band geometric centres:
    //   vtl_est = clamp(17.0 * 1200.0 / c, 8.0, 32.0)
    // A spectral-envelope hint only: it is NOT a calibrated VTLN factor, a
    // medical measure or an identity estimate.
    static double vtl_from_energy(const std::array<double, 8>& be) {
        static constexpr double kEdges[9] = {70.0, 1021.0, 1397.0, 1699.0, 2647.0,
                                             3557.0, 4919.0, 7507.0, 11197.0};
        double num = 0.0, den = 0.0;
        for (int b = 0; b < 8; ++b) {
            const double fc = std::sqrt(kEdges[b] * kEdges[b + 1]);
            num += be[b] * fc;
            den += be[b];
        }
        if (den <= 0.0) return 0.0;
        double v = 17.0 * 1200.0 / (num / den);
        if (v < 8.0) v = 8.0;
        if (v > 32.0) v = 32.0;
        return v;
    }

    // Event-triggered precise onset FFT: one 512-pt full-band FFT on the onset
    // window (centered on the boundary theta frame), once per confirmed syllable.
    void apply_phase0(WkEvent& ev) {
        int16_t win[kNfft];
        int64_t wstart = total_samples_ - 736;  // 512-window centered on the boundary frame
        if (wstart < 0) wstart = 0;
        for (int i = 0; i < kNfft; ++i) {
            const int64_t s = wstart + i;
            if (s < 0 || s >= total_samples_) {
                win[i] = 0;
                continue;
            }
            int idx = (int)(s % kRingLen);
            if (idx < 0) idx += kRingLen;
            win[i] = audio_ring_[idx];
        }
        const Phase0Result r = phase0_.analyze(win, wstart);
        ++m_.onset_fft_count;
        ev.t0_ms = r1(r.t0_ms);
        ev.ipc = r3(r.ipc);
        ev.mixed_guard = r3(r.mixed_guard);
        ev.aligned_residual = r3(r.aligned_residual);
    }

    inline void emit(const WkEvent& ev) { on_event(ev); }

    template <class V, class T>
    static inline void push_cap(V& v, const T& x) {
        if (v.size() < v.capacity()) v.push_back(x);
    }

    void expire(double now) {
        if (!tracks_.empty()) {
            size_t w = 0;
            const size_t n = tracks_.size();
            for (size_t i = 0; i < n; ++i) {
                if (now >= tracks_[i].expiry_t) {
                    ++m_.expired_ttl;
                } else {
                    if (w != i) tracks_[w] = tracks_[i];
                    ++w;
                }
            }
            tracks_.resize(w);
        }
        if (!echoes_.empty()) {
            size_t w = 0;
            const size_t n = echoes_.size();
            for (size_t i = 0; i < n; ++i) {
                if (now >= echoes_[i].expiry_t) {
                    ++m_.expired_echo;
                } else {
                    if (w != i) echoes_[w] = echoes_[i];
                    ++w;
                }
            }
            echoes_.resize(w);
        }
    }

    inline bool rms_lookup(int64_t fr, double& out) const {
        if (fr < 0 || fr > cur_fi_) return false;
        if (cur_fi_ - fr > 110) return false;
        const int slot = (int)(fr & 127);
        if (rms_ring_fi_[slot] != fr) return false;
        out = rms_ring_val_[slot];
        return true;
    }

    bool rms_between(int64_t f0, int64_t f1, double& out) const {
        if (f0 < 0 || f1 <= f0) return false;
        double a, b;
        if (!rms_lookup(f0, a) || !rms_lookup(f1, b)) return false;
        bool found = false;
        double mn = 0.0;
        for (int64_t fr = f0 + 1; fr < f1; ++fr) {
            double v;
            if (rms_lookup(fr, v)) {
                if (!found || v < mn) { mn = v; found = true; }
            }
        }
        if (!found) {
            out = 1.0;
            return true;
        }
        const double denom = std::min(a, b) + 1e-12;
        out = mn / denom;
        return true;
    }

    void spawn_track(double t, const std::array<double, 8>& desc, double period_s, bool cap_applied) {
        if ((int)tracks_.size() >= cfg_.max_tracks) {
            tracks_.erase(tracks_.begin());
            ++m_.expired_cap;
            ++m_.cap_hit_events;
        }
        const double ttl = std::min(cfg_.n_words * cfg_.word_unit, cfg_.max_ttl);
        Track tr;
        tr.tid = next_tid_++;
        tr.born_t = t;
        tr.expiry_t = t + ttl;
        tr.period = period_s;
        tr.next_pred = t + period_s;
        tr.last_hit_t = t;
        tr.last_desc = desc;
        tr.vmin = 1.0;
        tr.hits = 1;
        tr.capped = cap_applied;
        tracks_.push_back(tr);
    }

    void spawn_echo(double t, const std::array<double, 8>& desc, float env) {
        if (!cfg_.echo_shadow) return;
        if ((int)echoes_.size() >= cfg_.max_echo_tracks) {
            echoes_.erase(echoes_.begin());
            ++m_.expired_cap;
        }
        EchoShadow sh;
        sh.sid = next_sid_++;
        sh.parent_t = t;
        sh.expiry_t = t + cfg_.echo_win_max;
        sh.desc = desc;
        sh.env = (double)env;
        echoes_.push_back(sh);
    }

    // Search recent past for a delayed, attenuated copy of the current snapshot.
    bool best_echo_lag(const int16_t* cand_snap, int64_t end_sample, double& out_corr,
                       double& out_lag_s, double& out_ratio) {
        const int len = kBufLen;
        double mean_a = 0.0;
        for (int i = 0; i < len; ++i) mean_a += (double)cand_snap[i];
        mean_a /= len;
        double na2 = 0.0;
        for (int i = 0; i < len; ++i) {
            const double da = (double)cand_snap[i] - mean_a;
            echo_a_[i] = da;
            na2 += da * da;
        }
        const double na = std::sqrt(na2);
        if (na <= 1e-9) return false;
        double s2 = 0.0;
        for (int i = 0; i < len; ++i) {
            const double xs = (double)cand_snap[i] / 32768.0;
            s2 += xs * xs;
        }
        const double cur_rms = std::sqrt(s2 / len);
        bool have_best = false;
        double best_corr = 0.0, best_lag_s = 0.0, best_ratio = 0.0;
        for (int li = 0; li < kEchoLags; ++li) {
            const double lag_s = echo_lag_s_[li];
            const long long lag_n = std::llround(lag_s * kSR);
            const int64_t end = end_sample - (int64_t)lag_n;
            if (end < len || end > total_samples_) continue;
            int p = (int)((end - len) % kRingLen);
            if (p < 0) p += kRingLen;
            double mean_b = 0.0;
            int pp = p;
            for (int i = 0; i < len; ++i) {
                const double v = (double)audio_ring_[pp];
                echo_b_[i] = v;
                mean_b += v;
                if (++pp == kRingLen) pp = 0;
            }
            mean_b /= len;
            double nb2 = 0.0, dot = 0.0;
            for (int i = 0; i < len; ++i) {
                const double db = echo_b_[i] - mean_b;
                nb2 += db * db;
                dot += echo_a_[i] * db;
            }
            const double nb = std::sqrt(nb2);
            if (nb <= 1e-9) continue;
            const double corr = dot / (na * nb + 1e-12);
            if (corr < cfg_.echo_wave_thr) continue;
            double p2 = 0.0;
            for (int i = 0; i < len; ++i) {
                const double xb = echo_b_[i] / 32768.0;
                p2 += xb * xb;
            }
            const double past_rms = std::sqrt(p2 / len);
            const double ratio = cur_rms / (past_rms + 1e-12);
            if (ratio < cfg_.echo_gain_min || ratio > cfg_.echo_gain_max) continue;
            if (!have_best || corr > best_corr) {
                have_best = true;
                best_corr = corr;
                best_lag_s = lag_s;
                best_ratio = ratio;
            }
        }
        if (!have_best) return false;
        out_corr = best_corr;
        out_lag_s = best_lag_s;
        out_ratio = best_ratio;
        return true;
    }

    bool echo_match(double t, const std::array<double, 8>& desc, float env,
                    const int16_t* snap, int64_t end_sample, EchoMatch& out) {
        if (echoes_.empty()) return false;
        int active_idx[kMaxTracksCap];
        int na = 0;
        const int ne = (int)echoes_.size();
        for (int i = 0; i < ne; ++i) {
            const double dt = t - echoes_[i].parent_t;
            if (cfg_.echo_win_min <= dt && dt <= cfg_.echo_win_max) {
                active_idx[na++] = i;
            }
        }
        if (na == 0) return false;
        double corr = 0.0, lag_s = 0.0, ratio = 0.0;
        if (snap != nullptr) {
            if (!best_echo_lag(snap, end_sample, corr, lag_s, ratio)) return false;
        }
        bool have_best = false;
        double best_key = -1e9;
        EchoMatch best{};
        for (int k = 0; k < na; ++k) {
            EchoShadow& sh = echoes_[active_idx[k]];
            double sim = 0.0;
            for (int d = 0; d < 8; ++d) sim += desc[d] * sh.desc[d];
            if (snap != nullptr) {
                const double parent_gap = std::abs((t - lag_s) - sh.parent_t);
                if (parent_gap > 0.16) continue;
                const double key = corr + 0.01 * sim - 0.1 * parent_gap;
                if (!have_best || key > best_key) {
                    have_best = true;
                    best_key = key;
                    best.idx = active_idx[k];
                    best.parent_t = sh.parent_t;
                    best.corr = corr;
                    best.lag_s = lag_s;
                    best.ratio = ratio;
                    best.sim = sim;
                    best.env_ratio = (double)env / (sh.env + 1e-12);
                    sh.match_sim = sim;
                    sh.match_wcorr = corr;
                    sh.match_ratio = ratio;
                    sh.match_env_ratio = (double)env / (sh.env + 1e-12);
                }
            } else {
                if (sim < cfg_.echo_sim_thr) continue;
                const double r = (double)env / (sh.env + 1e-12);
                if (r < cfg_.echo_gain_min || r > cfg_.echo_gain_max) continue;
                if (!have_best || sim > best_key) {
                    have_best = true;
                    best_key = sim;
                    best.idx = active_idx[k];
                    best.parent_t = sh.parent_t;
                    best.corr = 0.0;
                    best.lag_s = 0.0;
                    best.ratio = r;
                    best.sim = sim;
                    best.env_ratio = r;
                    sh.match_sim = sim;
                    sh.match_wcorr = 0.0;
                    sh.match_ratio = r;
                }
            }
        }
        if (!have_best) return false;
        out = best;
        return true;
    }

    void push_echo_event(double ev_t, double t, const EchoMatch& em, const std::array<double, 8>& desc,
                         const std::array<double, 6>& bc, double vtl_est) {
        double sim = 0.0;
        for (int i = 0; i < 8; ++i) sim += desc[i] * echoes_[em.idx].desc[i];
        const double parent_t = r3(em.parent_t);
        const double delay_ms = r1((t - em.parent_t) * 1000.0);
        const double sim_r = r3(sim);
        const double wcorr = r3(em.corr);
        const double gain = r3(em.ratio);
        const double env_ratio = r3(em.env_ratio);
        if (cfg_.collect_events) {
            push_cap(echo_events_, EchoEv{ev_t, parent_t, delay_ms, sim_r, wcorr, gain, env_ratio});
        }
        WkEvent ev;
        ev.kind = WK_EV_ECHO_SUPPRESSED;
        ev.lang = lang_;
        ev.time_s = ev_t;
        ev.parent_t = parent_t;
        ev.delay_ms = delay_ms;
        ev.sim = sim_r;
        ev.wcorr = wcorr;
        ev.gain = gain;
        ev.env_ratio = env_ratio;
        for (int k = 0; k < 6; ++k) ev.bc[k] = bc[(size_t)k];
        ev.vtl_est = vtl_est;
        emit(ev);
    }

    static VoteStats vote_stats(const std::vector<int32_t>& arr) {
        VoteStats s;
        if (arr.empty()) return s;
        std::vector<int32_t> v(arr.begin(), arr.end());
        std::sort(v.begin(), v.end());
        double sum = 0.0;
        for (int32_t x : v) sum += (double)x;
        auto quant = [&v](double q) {
            const double pos = (double)(v.size() - 1) * q;
            const size_t lo = (size_t)std::floor(pos);
            const size_t hi = (size_t)std::ceil(pos);
            const double frac = pos - (double)lo;
            return (double)v[lo] + ((double)v[hi] - (double)v[lo]) * frac;
        };
        s.valid = true;
        s.n = (int)v.size();
        s.mean = r3(sum / (double)v.size());
        s.median = r3(quant(0.5));
        s.p10 = r3(quant(0.1));
        s.p90 = r3(quant(0.9));
        s.minv = (double)v.front();
        s.maxv = (double)v.back();
        return s;
    }

    LatticeConfig cfg_;
    ThetaPLLBezierLong det_;
    TempoHinter hinter_;
    Phase0Analyzer phase0_;
    ResonanceCandidates resonance_;

    std::array<int16_t, kBufLen> buf_{};
    std::array<double, kBufLen> hpf_buf_{};
    HpfStage hpf1_, hpf2_;
    double hop_low300_share_ = 1.0;
    double hop_hi_share_ = 0.0;
    bool have_hop_shape_ = false;
    std::array<int16_t, kRingLen> audio_ring_{};
    int64_t total_samples_ = 0;
    int64_t hop_idx_ = -1;
    int64_t frame_idx_ = -1;
    int gate_run_accepted_ = 0;
    int64_t cur_fi_ = -1;
    std::array<int64_t, 128> rms_ring_fi_{};
    std::array<double, 128> rms_ring_val_{};
    int64_t last_raw_frame_ = -1;
    int64_t last_boundary_frame_ = -1;
    double last_raw_rms_ = 0.0;

    std::vector<Track> tracks_;
    std::vector<EchoShadow> echoes_;
    int64_t next_tid_ = 0;
    int64_t next_sid_ = 0;
    int voters_[kMaxTracksCap] = {0};

    // scratch (no allocation)
    double tmp_[kNfft] = {0.0};
    double re_[kNfft] = {0.0};
    double im_[kNfft] = {0.0};
    double echo_a_[kBufLen] = {0.0};
    double echo_b_[kBufLen] = {0.0};
    double echo_lag_s_[kEchoLags] = {0.0};

    // carry buffer for feed()
    std::array<int16_t, kHop> carry_{};
    int carry_len_ = 0;

    // event storage (collect_events)
    std::vector<int32_t> votes_all_, votes_accepted_, votes_rejected_;
    std::vector<AcceptedEv> accepted_events_, raw_events_;
    std::vector<RejectedEv> rejected_events_;
    std::vector<EchoEv> echo_events_;
    std::vector<TempoHintEv> tempo_hints_;
    double sum_acc_votes_nonboot_ = 0.0;
    int64_t n_acc_nonboot_ = 0;

    LatticeMetrics m_;
    bool finalized_ = false;
    int32_t lang_ = 0;
    WkEventHook hook_ = nullptr;
    void* hook_ctx_ = nullptr;
    bool lags_init_ = false;

public:
    // Initialise echo lag grid lazily-visible helper (called from init).
private:
    void init_lags() {
        for (int i = 0; i < kEchoLags; ++i) echo_lag_s_[i] = r3(0.035 + 0.005 * i);
        lags_init_ = true;
    }

public:
    // Small wrapper so init() stays readable: called at first use if needed.
    void ensure_lags() {
        if (!lags_init_) init_lags();
    }
};

}  // namespace wk
