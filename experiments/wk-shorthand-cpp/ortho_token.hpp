// ortho_token.hpp — opt-in per-syllable orthogonal token (coda 2b + hell 1b +
// voice 2b) for wkhush / WK Shorthand.
//
// Implements the measured winner of the #1630 v2 A/B separation study
// (/workspace/.token-ab-1136/REPORT.md, 74 syllables x 3 seeds x 11 conditions):
//
//   coda  2 bits  0 open | 1 plosive | 2 nasal | 3 liquid
//                 After the 100 ms lead noise floor is subtracted, the tail
//                 after the last active (>= 0.15 * peak) frame: >= 3 tail frames
//                 (>= 0.002 * peak) -> murmur, dominant 8-band >= 1 -> liquid,
//                 else nasal; 1-2 tail frames -> plosive; none -> open.
//   hell  1 bit   24 log-band (200-7800 Hz) Hellinger distance of the first vs
//                 the second half of the loud core (>= 0.25 * peak) >= 0.30
//                 (diphthong / formant transition).
//   voice 2 bits  noise-subtracted spectral ACF r(lag) * r(2 lag), lags 32..268
//                 (80-300 Hz), 64 ms window centred on the peak frame minus 2x
//                 the lead-noise periodogram (3 windows): 0 unvoiced < 0.22 |
//                 1 breathy 0.22-0.33 | 2 voiced >= 0.33.
//
// There is deliberately NO duration bit: the A/B report measured zero
// discrimination on the synth (duration was seed-determined) and a seed
// mismatch cost.  The existing 8-band Top-5 15-bit token code is untouched.
//
// The analysis is event-anchored and deferred: an accepted syllable registers
// a pending analysis at its theta boundary hop; the analyzer keeps a fixed
// 128-frame (1.28 s) hop-frame history (P, 8-band E, 24 log-band HE) and a
// 1.024 s audio ring, and finalizes when the activity has been quiet for 6
// hops below 1% of the syllable peak, after 400 ms of lookahead at the latest,
// or at wk_runner_flush_ortho() / end of stream.  Every buffer is fixed-size
// inside this struct: zero heap allocation inside the stream loop.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace wk {

struct OrthoToken {
    uint8_t coda = 0;   // 0 open | 1 plosive | 2 nasal | 3 liquid
    uint8_t hell = 0;   // 0 | 1
    uint8_t voice = 0;  // 0 unvoiced | 1 breathy | 2 voiced
    bool valid = false;
};

namespace ortho_detail {

inline constexpr double kTwoPi = 6.28318530717958647692;
inline constexpr int kN = 1024;        // 64 ms ACF window
inline constexpr int kN2 = 512;

struct Tables {
    double cos_w[kN2];
    double sin_w[kN2];
    int rev[kN];
    int8_t he_band512[kN2 / 2 + 1];  // 512-point hop FFT bin -> 24 log band (-1 = out)
    Tables() {
        for (int i = 0; i < kN2; ++i) {
            cos_w[i] = std::cos(kTwoPi * (double)i / (double)kN);
            sin_w[i] = -std::sin(kTwoPi * (double)i / (double)kN);
        }
        for (int i = 0; i < kN; ++i) {
            int rx = i, rr = 0;
            for (int b = 0; b < 10; ++b) {
                rr = (rr << 1) | (rx & 1);
                rx >>= 1;
            }
            rev[i] = rr;
        }
        // 24 log bands 200..7800 Hz (same family as the #1613 Hellinger metric)
        // on the 512-point hop frame: bin frequency = k * 16000 / 512.
        const double ratio = 7800.0 / 200.0;
        double edges[25];
        for (int k = 0; k <= 24; ++k) edges[k] = 200.0 * std::pow(ratio, (double)k / 24.0);
        for (int i = 0; i <= kN2 / 2; ++i) {
            const double f = (double)i * 16000.0 / 512.0;
            int8_t b = -1;
            for (int k = 0; k < 24; ++k) {
                if (f >= edges[k] && f < edges[k + 1]) {
                    b = (int8_t)k;
                    break;
                }
            }
            he_band512[i] = b;
        }
    }
};

inline const Tables& tables() {
    static const Tables t;
    return t;
}

// In-place radix-2 forward DFT of 1024 real/complex points (same sign
// convention as fft512 in lattice_runner.hpp: e^{-j 2 pi k n / N}).
inline void fft1024(double* re, double* im, const Tables& tb) {
    for (int i = 0; i < kN; ++i) {
        const int j = tb.rev[i];
        if (j > i) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    for (int size = 2; size <= kN; size <<= 1) {
        const int half = size >> 1;
        const int step = kN / size;
        for (int i = 0; i < kN; i += size) {
            for (int j = 0; j < half; ++j) {
                const int k = j * step;
                const double wr = tb.cos_w[k];
                const double wi = tb.sin_w[k];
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

}  // namespace ortho_detail

// Measured thresholds (from the #1630 v2 panel; see REPORT.md).
struct OrthoParams {
    static constexpr int kHop = 160;
    static constexpr int kWin = 512;
    static constexpr int kRate = 16000;
    static constexpr int kRingFrames = 128;       // 1.28 s hop-frame history
    static constexpr int kRingSamples = 16384;    // 1.024 s audio ring
    static constexpr int kMaxPending = 4;         // concurrent syllable analyses
    static constexpr int kLookback = 45;          // 450 ms before the event hop
    static constexpr int kMaxLookahead = 40;      // 400 ms after the event hop
    static constexpr int kQuietRun = 6;           // consecutive quiet hops
    static constexpr int kPeakLookback = 25;      // running-peak window lookback
    static constexpr double kQuietRel = 0.01;     // quiet < 1% of peak
    static constexpr double kSegRel = 0.01;       // activity walk-back threshold
    static constexpr double kLoud25Rel = 0.25;    // nucleus / loud core
    static constexpr double kLoud10Rel = 0.10;    // core fallback
    static constexpr double kLoud15Rel = 0.15;    // active frame (last active)
    static constexpr double kTailOnRel = 0.002;   // tail frame threshold
    static constexpr int kMurmurRun = 3;          // >= 3 tail frames -> murmur
    static constexpr double kHellThr = 0.30;      // Hellinger transition bit
    static constexpr double kVoiceLow = 0.22;     // unvoiced < 0.22
    static constexpr double kVoiceHigh = 0.33;    // breathy < 0.33, voiced >=
    static constexpr int kVecWin = 1024;          // 64 ms ACF window
    static constexpr int kVecLagLo = 32;          // 500 Hz (16000/32)
    static constexpr int kVecLagHi = 268;         // 59.7 Hz
    static constexpr int kLeadWindows[3] = {0, 288, 576};
    static constexpr int kLeadSpan = 1600;        // 100 ms lead
    static constexpr int kEndPad = 224;           // 14 ms trailing clip pad after the audio end
};

class OrthoAnalyzer {
public:
    static constexpr int kRingFrames = OrthoParams::kRingFrames;
    static constexpr int kRingSamples = OrthoParams::kRingSamples;
    static constexpr int kMaxPending = OrthoParams::kMaxPending;

    OrthoAnalyzer() { reset(); }

    void reset() {
        total_frames_ = 0;
        total_samples_ = 0;
        analyzed_ = 0;
        for (int i = 0; i < kRingFrames; ++i) {
            P_[i] = 0.0;
            for (int b = 0; b < 8; ++b) E_[i][b] = 0.0;
            for (int b = 0; b < 24; ++b) HE_[i][b] = 0.0;
        }
        for (int i = 0; i < kRingSamples; ++i) samp_[i] = 0;
        for (int i = 0; i < kMaxPending; ++i) pend_[i] = Pending{};
    }

    int64_t analyzed_count() const { return analyzed_; }
    int64_t frames_seen() const { return total_frames_; }

    // Feed one 10 ms hop.  hop_pcm: the 160 samples of this hop (stream order);
    // P: sum of squared samples of the 512-point Hann frame (0..1 units, the
    // same P as the A/B reference); E8: 8-band energies and re/im: 512-point
    // Hann FFT of that frame, both valid only when has_fft (P >= N*1e-6).
    void push_hop(int64_t hop_idx, const int16_t* hop_pcm, double P, const double* E8,
                  bool has_fft, const double* re512, const double* im512) {
        const int slot = (int)(hop_idx & (kRingFrames - 1));
        P_[slot] = P;
        if (has_fft && E8 != nullptr) {
            for (int b = 0; b < 8; ++b) E_[slot][b] = E8[b];
            const auto& tb = ortho_detail::tables();
            for (int b = 0; b < 24; ++b) HE_[slot][b] = 0.0;
            if (re512 != nullptr && im512 != nullptr) {
                for (int k = 0; k <= 256; ++k) {
                    const int8_t hb = tb.he_band512[k];
                    if (hb >= 0) HE_[slot][hb] += re512[k] * re512[k] + im512[k] * im512[k];
                }
            }
        } else {
            for (int b = 0; b < 8; ++b) E_[slot][b] = 0.0;
            for (int b = 0; b < 24; ++b) HE_[slot][b] = 0.0;
        }
        const int64_t s0 = hop_idx * (int64_t)OrthoParams::kHop;
        for (int i = 0; i < OrthoParams::kHop; ++i) {
            samp_[(s0 + i) & (kRingSamples - 1)] = hop_pcm[i];
        }
        total_frames_ = hop_idx + 1;
        total_samples_ = s0 + OrthoParams::kHop;
    }

    // Register an accepted syllable at boundary hop h_ev.  Returns the pending
    // slot (0..kMaxPending-1) or -1 when all slots are busy.
    int register_pending(int64_t h_ev) {
        int slot = -1;
        for (int i = 0; i < kMaxPending; ++i) {
            if (!pend_[i].active) {
                slot = i;
                break;
            }
        }        if (slot < 0) return -1;
        Pending& pd = pend_[slot];
        pd = Pending{};
        pd.active = true;
        pd.h_ev = h_ev;
        pd.p_noise = noise_floor_before(h_ev);
        return slot;
    }

    // Advance pending analyses to hop h_now; finalize when the activity has
    // been quiet for kQuietRun hops (below 1% of the running peak) or when the
    // 400 ms lookahead is exhausted.
    void progress(int64_t h_now) {
        for (int i = 0; i < kMaxPending; ++i) {
            Pending& pd = pend_[i];
            if (!pd.active || pd.ready) continue;
            bool fin = false;
            if (h_now - pd.h_ev >= OrthoParams::kMaxLookahead) {
                fin = true;
            } else if (h_now >= pd.h_ev + 4) {
                double peak = running_peak(pd, h_now);
                if (peak > 0.0) {
                    bool quiet = true;
                    for (int64_t f = h_now - OrthoParams::kQuietRun + 1; f <= h_now; ++f) {
                        if (f < 0) continue;
                        if (sig_power(f, pd.p_noise) >= OrthoParams::kQuietRel * peak) {
                            quiet = false;
                            break;
                        }
                    }
                    if (quiet) fin = true;
                }
            }
            if (fin) finalize_slot(pd, h_now);
        }
    }

    // Finalize every pending analysis with the frames seen so far (end of
    // stream / explicit flush).
    void finalize_all(int64_t h_now) {
        for (int i = 0; i < kMaxPending; ++i) {
            Pending& pd = pend_[i];
            if (pd.active && !pd.ready) finalize_slot(pd, h_now);
        }
    }

    // Finalize the oldest pending analysis (queue back-pressure safety).
    void finalize_oldest(int64_t h_now) {
        int best = -1;
        for (int i = 0; i < kMaxPending; ++i) {
            if (!pend_[i].active || pend_[i].ready) continue;
            if (best < 0 || pend_[i].h_ev < pend_[best].h_ev) best = i;
        }
        if (best >= 0) finalize_slot(pend_[best], h_now);
    }

    bool has_pending() const {
        for (int i = 0; i < kMaxPending; ++i) {
            if (pend_[i].active && !pend_[i].ready) return true;
        }
        return false;
    }

    // Pop a finalized token.  Returns false when nothing is ready.
    bool take_ready(int& slot, OrthoToken& out) {
        for (int i = 0; i < kMaxPending; ++i) {
            if (pend_[i].active && pend_[i].ready) {
                slot = i;
                out = pend_[i].tok;
                pend_[i] = Pending{};
                return true;
            }
        }
        return false;
    }

private:
    struct Pending {
        bool active = false;
        bool ready = false;
        int64_t h_ev = 0;
        double p_noise = 0.0;
        OrthoToken tok;
    };

    int64_t total_frames_ = 0;
    int64_t total_samples_ = 0;
    int64_t analyzed_ = 0;

    double P_[kRingFrames];
    double E_[kRingFrames][8];
    double HE_[kRingFrames][24];
    int16_t samp_[kRingSamples];

    Pending pend_[kMaxPending];

    // 1024-point FFT workspace (fixed).
    double fre_[ortho_detail::kN];
    double fim_[ortho_detail::kN];
    double fpow_[ortho_detail::kN2 + 1];
    double fnk_[ortho_detail::kN2 + 1];

    inline bool have_frame(int64_t f) const { return f >= 0 && f < total_frames_; }
    inline double frame_P(int64_t f) const { return have_frame(f) ? P_[f & (kRingFrames - 1)] : 0.0; }
    inline double sig_power(int64_t f, double p_noise) const {
        const double d = frame_P(f) - p_noise;
        return d > 0.0 ? d : 0.0;
    }
    inline const double* frame_E(int64_t f) const { return E_[f & (kRingFrames - 1)]; }
    inline const double* frame_HE(int64_t f) const { return HE_[f & (kRingFrames - 1)]; }

    inline int16_t sample_at(int64_t s) const {
        if (s < 0 || s >= total_samples_) return 0;
        return samp_[s & (kRingSamples - 1)];
    }

    // Lead noise floor: minimum median of every 6-frame block in
    // [max(0, h_ev - 450 ms), h_ev - 2] (the quietest 60 ms before the event,
    // i.e. the 100 ms lead / closure before the syllable).
    double noise_floor_before(int64_t h_ev) const {
        const int64_t lo = std::max<int64_t>(0, h_ev - OrthoParams::kLookback);
        const int64_t hi_last_start = h_ev - 1 - 6;  // s + 5 <= h_ev - 1
        bool any = false;
        double best = 0.0;
        for (int64_t s = lo; s <= hi_last_start; ++s) {
            if (!have_frame(s) || !have_frame(s + 5)) continue;
            if (s + 5 < total_frames_ - kRingFrames) continue;
            double blk[6];
            for (int i = 0; i < 6; ++i) blk[i] = frame_P(s + i);
            std::sort(blk, blk + 6);
            const double med = 0.5 * (blk[2] + blk[3]);
            if (!any || med < best) {
                best = med;
                any = true;
            }
        }
        return any ? best : 0.0;
    }

    double running_peak(const Pending& pd, int64_t h_now) const {
        const int64_t lo = std::max<int64_t>(0, pd.h_ev - OrthoParams::kPeakLookback);
        double peak = 0.0;
        for (int64_t f = lo; f <= h_now; ++f) {
            const double v = sig_power(f, pd.p_noise);
            if (v > peak) peak = v;
        }
        return peak;
    }

    void finalize_slot(Pending& pd, int64_t h_now) {
        pd.tok = compute(pd, h_now);
        pd.tok.valid = true;
        pd.ready = true;  // stays active until take_ready() pops it
        ++analyzed_;
    }

    OrthoToken compute(const Pending& pd, int64_t h_now) {
        OrthoToken tok;
        const int64_t h_ev = pd.h_ev;
        const int64_t ring_oldest = std::max<int64_t>(0, total_frames_ - kRingFrames);
        const int64_t r_lo = std::max<int64_t>(ring_oldest, std::max<int64_t>(0, h_ev - OrthoParams::kLookback));
        const int64_t r_hi = std::min<int64_t>(h_now, total_frames_ - 1);
        if (r_hi < r_lo) return tok;

        // Peak and its first frame in [r_lo, r_hi].
        double peak = 0.0;
        int64_t h_pk = r_lo;
        for (int64_t f = r_lo; f <= r_hi; ++f) {
            const double v = sig_power(f, pd.p_noise);
            if (v > peak) {
                peak = v;
                h_pk = f;
            }
        }
        if (peak <= 0.0) return tok;

        // Activity start: walk back from the peak while the frame stays at or
        // above 1% of the syllable peak (stops at the closure / gap / lead).
        int64_t seg_lo = h_pk;
        while (seg_lo > r_lo && sig_power(seg_lo - 1, pd.p_noise) >= OrthoParams::kSegRel * peak) --seg_lo;

        // Right edge: the reference clips end where the syllable audio ends
        // (with ~10 ms of trailing pad), so only frames whose 512-sample
        // window ends inside that audio + pad contribute.  A streaming tail of
        // silence would otherwise turn every vowel decay into a short
        // "plosive" tail.  The audio end is the last sample at or above 5% of
        // the peak frame RMS (≈ the 0.2% tail-power level).
        int64_t r_end = r_hi;
        {
            const int64_t from = std::max<int64_t>(0, (h_pk - 3) * (int64_t)OrthoParams::kHop);
            const double amp_thr = 0.05 * std::sqrt(peak / 512.0);
            int64_t e_end = 0;
            for (int64_t s = total_samples_ - 1; s >= from; --s) {
                const double v = std::fabs((double)sample_at(s) / 32768.0);
                if (v >= amp_thr) {
                    e_end = s + 1;
                    break;
                }
            }
            const int64_t limit = e_end + (int64_t)OrthoParams::kEndPad;
            while (r_end > h_pk &&
                   (int64_t)OrthoParams::kHop * r_end + 32 > limit) {
                --r_end;
            }
        }

        // ---- coda (2 bits) ----
        int64_t last15 = -1;
        for (int64_t f = r_end; f >= seg_lo; --f) {
            if (sig_power(f, pd.p_noise) >= OrthoParams::kLoud15Rel * peak) {
                last15 = f;
                break;
            }
        }
        int coda = 0;
        if (last15 >= 0 && last15 < r_end) {
            const double thr = OrthoParams::kTailOnRel * peak;
            double tail_max = 0.0;
            int tail_above = 0;
            int run = 0, best_run = 0;
            double tail_e[8] = {0, 0, 0, 0, 0, 0, 0, 0};
            for (int64_t f = last15 + 1; f <= r_end; ++f) {
                const double v = sig_power(f, pd.p_noise);
                if (v > tail_max) tail_max = v;
                const bool above = v >= thr;
                if (above) {
                    ++tail_above;
                    ++run;
                    if (run > best_run) best_run = run;
                    const double* e = frame_E(f);
                    for (int b = 0; b < 8; ++b) tail_e[b] += e[b];
                } else {
                    run = 0;
                }
            }
            const double tail_ratio = tail_max / peak;
            if (tail_ratio >= OrthoParams::kTailOnRel && tail_above > 0) {
                if (best_run >= OrthoParams::kMurmurRun) {
                    int dom = 0;
                    for (int b = 1; b < 8; ++b) {
                        if (tail_e[b] > tail_e[dom]) dom = b;
                    }
                    coda = dom >= 1 ? 3 : 2;
                } else {
                    coda = 1;
                }
            }
        }
        tok.coda = (uint8_t)coda;

        // ---- hell (1 bit): Hellinger distance between the first and second
        // half of the loud core over the 24 log bands ----
        {
            const double thr25 = OrthoParams::kLoud25Rel * peak;
            const double thr10 = OrthoParams::kLoud10Rel * peak;
            int64_t loud_idx[OrthoParams::kRingFrames];
            int n_loud = 0;
            for (int64_t f = seg_lo; f <= r_end && n_loud < OrthoParams::kRingFrames; ++f) {
                if (sig_power(f, pd.p_noise) >= thr25) loud_idx[n_loud++] = f;
            }
            if (n_loud == 0) {
                for (int64_t f = seg_lo; f <= r_end && n_loud < OrthoParams::kRingFrames; ++f) {
                    if (sig_power(f, pd.p_noise) >= thr10) loud_idx[n_loud++] = f;
                }
            }
            double hval = 0.0;
            if (n_loud >= 4) {
                const int mid = n_loud / 2;
                double p[24] = {0}, q[24] = {0};
                for (int i = 0; i < mid; ++i) {
                    const double* he = frame_HE(loud_idx[i]);
                    for (int b = 0; b < 24; ++b) p[b] += he[b];
                }
                for (int i = mid; i < n_loud; ++i) {
                    const double* he = frame_HE(loud_idx[i]);
                    for (int b = 0; b < 24; ++b) q[b] += he[b];
                }
                double sp = 0.0, sq = 0.0;
                for (int b = 0; b < 24; ++b) {
                    sp += p[b];
                    sq += q[b];
                }
                if (sp > 0.0 && sq > 0.0) {
                    double bc = 0.0;
                    for (int b = 0; b < 24; ++b) {
                        bc += std::sqrt((p[b] / sp) * (q[b] / sq));
                    }
                    double v = 1.0 - bc;
                    if (v < 0.0) v = 0.0;
                    hval = std::sqrt(v);
                }
            }
            tok.hell = hval >= OrthoParams::kHellThr ? 1 : 0;
        }

        // ---- voice (2 bits): noise-subtracted spectral ACF at the peak ----
        {
            const double score = voicing_score(pd, seg_lo, h_pk);
            tok.voice = score < OrthoParams::kVoiceLow ? 0
                        : (score < OrthoParams::kVoiceHigh ? 1 : 2);
        }
        return tok;
    }

    // |rfft(window)|^2 of 1024 samples starting at stream sample `start`
    // (out-of-stream samples are 0); mean removed.  Result in out[0..512].
    void power_spectrum_1024(int64_t start, double* out, const ortho_detail::Tables& tb) {
        double mean = 0.0;
        for (int i = 0; i < OrthoParams::kVecWin; ++i) {
            fre_[i] = (double)sample_at(start + i);
            mean += fre_[i];
        }
        mean /= (double)OrthoParams::kVecWin;
        for (int i = 0; i < OrthoParams::kVecWin; ++i) {
            fre_[i] -= mean;
            fim_[i] = 0.0;
        }
        ortho_detail::fft1024(fre_, fim_, tb);
        for (int k = 0; k <= ortho_detail::kN2; ++k) out[k] = fre_[k] * fre_[k] + fim_[k] * fim_[k];
    }

    double voicing_score(const Pending& pd, int64_t seg_lo, int64_t h_pk) {
        const auto& tb = ortho_detail::tables();
        // tokab frame j = hop - 3; 1024-sample window centred on the frame:
        // start = j_pk * 160 - 256.
        const int64_t j_pk = h_pk - 3;
        int64_t start = j_pk * (int64_t)OrthoParams::kHop - (int64_t)((OrthoParams::kVecWin - OrthoParams::kWin) / 2);
        if (start < 0) start = 0;
        const int64_t latest = total_samples_ - OrthoParams::kVecWin;
        if (latest >= 0 && start > latest) start = latest;

        power_spectrum_1024(start, fpow_, tb);

        for (int k = 0; k <= ortho_detail::kN2; ++k) fnk_[k] = 0.0;
        const int64_t s_on = (seg_lo - 3) * (int64_t)OrthoParams::kHop;
        const int64_t lead0 = std::max<int64_t>(0, s_on - OrthoParams::kLeadSpan);
        for (int w = 0; w < 3; ++w) {
            const int64_t s0 = lead0 + OrthoParams::kLeadWindows[w];
            if (s0 < 0 || s0 + OrthoParams::kVecWin > total_samples_) continue;
            // accumulate |rfft|^2 straight into fnk_
            double mean = 0.0;
            for (int i = 0; i < OrthoParams::kVecWin; ++i) {
                fre_[i] = (double)sample_at(s0 + i);
                mean += fre_[i];
            }
            mean /= (double)OrthoParams::kVecWin;
            for (int i = 0; i < OrthoParams::kVecWin; ++i) {
                fre_[i] -= mean;
                fim_[i] = 0.0;
            }
            ortho_detail::fft1024(fre_, fim_, tb);
            for (int k = 0; k <= ortho_detail::kN2; ++k) fnk_[k] += fre_[k] * fre_[k] + fim_[k] * fim_[k];
        }
        for (int k = 0; k <= ortho_detail::kN2; ++k) {
            fnk_[k] /= 3.0;
            const double v = fpow_[k] - 2.0 * fnk_[k];
            fpow_[k] = v > 0.0 ? v : 0.0;
        }

        // Inverse DFT of the (real, even) power spectrum -> autocorrelation.
        for (int k = 0; k <= ortho_detail::kN2; ++k) {
            fre_[k] = fpow_[k];
            fim_[k] = 0.0;
        }
        for (int k = ortho_detail::kN2 + 1; k < ortho_detail::kN; ++k) {
            fre_[k] = fpow_[ortho_detail::kN - k];
            fim_[k] = 0.0;
        }
        ortho_detail::fft1024(fre_, fim_, tb);
        const double ac0 = fre_[0];
        if (!(ac0 > 0.0)) return 0.0;

        double r1 = -1e30;
        int bl = OrthoParams::kVecLagLo;
        for (int lag = OrthoParams::kVecLagLo; lag <= OrthoParams::kVecLagHi; ++lag) {
            const double r = fre_[lag] / ac0;
            if (r > r1) {
                r1 = r;
                bl = lag;
            }
        }
        const int lag2 = bl * 2;
        const double r2 = (lag2 <= ortho_detail::kN - 32) ? (fre_[lag2] / ac0) : 0.0;
        const double a = r1 > 0.0 ? r1 : 0.0;
        const double b = r2 > 0.0 ? r2 : 0.0;
        return a * b;
    }
};

}  // namespace wk
