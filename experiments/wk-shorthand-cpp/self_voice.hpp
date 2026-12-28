// self_voice.hpp — Self-Echo Suppressor for wkhush --speak.
//
// The --speak hook sends an approved syllable out of the device as the wkhush
// voice.  A microphone can pick that voice back up through room echo (20..400 ms
// delay, attenuation, a simple reflection).  This header recognises the
// returned self voice and tags it so the user transcript can drop it.
//
//   * Reference Marker ring: when the speak hook emits a token, its memory-only
//     PCM reference window (and its 8-band feature frames) is put in a fixed
//     ring buffer.  Nothing is written to disk, no file name, no PII, and the
//     reference window is overwritten as newer speaks arrive.
//   * Detection: for every active reference the incoming 10 ms feature history
//     is tested at lags 20..400 ms (delay-normalised correlation): envelope
//     (log-RMS trajectory) correlation, 8-band spectral cosines and a gain
//     bound, followed by a sample-accurate waveform contrast check on the PCM
//     ring (normalised cross-correlation at the best lag).  The waveform check
//     rejects overlapping/foreign speech: a match must be dominated by the
//     reference voice, not merely similar.
//   * Tagging: a confirmed match yields one Detection (speak onset, detected
//     lag, span start/end, scores).  The CLI turns that into a self_voice tag
//     row and drops user syllable events inside the span whose local audio is
//     dominated by that reference (classify_event()).
//
// Memory-only: the PCM ring is 2.048 s (32 KiB) of input plus the reference
// windows kept in the ring (the same audio the device just spoke).  Nothing is
// persisted.
#pragma once

#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

#include "lattice_runner.hpp"  // wk_tables() (8-band edges, Hann, FFT twiddles)

namespace wk {
namespace sv {

inline constexpr int kSR = 16000;
inline constexpr int kHop = 160;            // 10 ms
inline constexpr int kFrameLen = 320;       // 20 ms feature frame
inline constexpr int kNfft = 512;
inline constexpr int kMaxRefFrames = 64;    // up to 640 ms reference utterance
inline constexpr int kRefRing = 64;         // in-memory reference ring (no disk)
inline constexpr int kHistHops = 200;       // 2.0 s input feature history
inline constexpr int kHistSamples = 32768;  // 2.048 s input PCM ring (memory only)
inline constexpr int kMinLagHops = 2;       // 20 ms
inline constexpr int kMaxLagHops = 40;      // 400 ms

struct BandFeat {
    float rms = 0.0f;
    float logrms = -9.2103f;  // ln(1e-4)
    std::array<float, 8> shape{};  // unit vector of sqrt(8-band energy)
    bool active = false;
};

struct Detection {
    int64_t ref_id = -1;
    int ref_slot = -1;
    double speak_onset_s = 0.0;  // reference onset (when wkhush spoke)
    int64_t start_sample = 0;    // detected self-voice start in the input stream
    double span_start_s = 0.0;
    double span_end_s = 0.0;
    double lag_ms = 0.0;         // detected loopback delay
    double env_corr = 0.0;       // log-RMS envelope correlation
    double spec_sim = 0.0;       // 8-band spectral cosine
    double wcorr = 0.0;          // sample-accurate waveform correlation
    double gain = 0.0;           // input/reference RMS ratio
    double resid = 0.0;          // 1 - wcorr^2 (unexplained energy share)
    double score = 0.0;          // combined feature match score (0..1)
    double rank = 0.0;           // best-lag selection key (wcorr + small feature bonus)
};

struct RefMarker {
    bool used = false;
    bool matched = false;
    int64_t id = -1;
    double onset_s = 0.0;        // time the wkhush voice starts playing
    int64_t onset_sample = 0;
    double dur_s = 0.0;
    int n_frames = 0;            // M feature frames over the utterance
    int n_samples = 0;           // L PCM reference samples
    double rms = 0.0;
    std::array<float, kMaxRefFrames> logrms{};
    std::array<std::array<float, 8>, kMaxRefFrames> shape{};
    std::vector<int16_t> pcm;    // memory-only reference window (never saved)
    double pcm_sum = 0.0;
    double pcm_sum2 = 0.0;
    bool has_cand = false;       // best lag candidate seen so far (decided at max lag)
    Detection best{};
};

inline void sv_fft512(double* re, double* im, const WkTables& tb) {
    // Same radix-2 tables/order as the core (wk_tables), no new math.
    for (int i = 0; i < kNfft; ++i) {
        const int j = tb.fft_rev[i];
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

// One 20 ms frame -> RMS + 8-band unit spectral shape (same band edges as the core).
inline BandFeat feat_from_frame(const int16_t* frame, int n) {
    const WkTables& tb = wk_tables();
    BandFeat f;
    double s2 = 0.0;
    for (int i = 0; i < kFrameLen; ++i) {
        const double x = (i < n) ? (double)frame[i] / 32768.0 : 0.0;
        s2 += x * x;
    }
    const double rms = std::sqrt(s2 / (double)kFrameLen);
    f.rms = (float)rms;
    f.logrms = (float)std::log(rms + 1e-4);
    if (rms < 1e-4) return f;
    double re[kNfft];
    double im[kNfft];
    for (int i = 0; i < kNfft; ++i) {
        const double x = (i < kFrameLen) ? (double)frame[i] / 32768.0 : 0.0;
        re[i] = x * tb.hann[i];
        im[i] = 0.0;
    }
    sv_fft512(re, im, tb);
    double be[8] = {0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0};
    for (int k = 0; k <= kNfft / 2; ++k) {
        const int band = tb.band_of_bin[k];
        if (band >= 0) be[band] += re[k] * re[k] + im[k] * im[k];
    }
    double n2 = 0.0;
    for (int b = 0; b < 8; ++b) {
        const double x = std::sqrt(be[b] > 0.0 ? be[b] : 0.0);
        f.shape[(size_t)b] = (float)x;
        n2 += x * x;
    }
    const double norm = std::sqrt(n2);
    if (norm > 1e-12) {
        for (int b = 0; b < 8; ++b) f.shape[(size_t)b] = (float)(f.shape[(size_t)b] / norm);
        f.active = true;
    }
    return f;
}

class SelfVoiceSuppressor {
public:
    struct Thresholds {
        double env_corr = 0.55;     // envelope correlation gate
        double spec_sim = 0.80;     // 8-band spectral cosine gate
        double wave_corr = 0.70;    // whole-window waveform correlation gate
        double resid_max = 0.50;    // 1 - wcorr^2 must be <= this (dominance)
        double gain_min = 0.04;     // attenuation bound (input/ref RMS)
        double gain_max = 1.50;
        double dom_wave_corr = 0.65;  // local event dominance gate
        double dom_resid_max = 0.55;
    };

    SelfVoiceSuppressor() { reset(); }

    void reset() {
        refs_.fill(RefMarker{});
        next_ref_slot_ = 0;
        hist_.fill(HistSlot{});
        pcm_ring_.fill(0);
        total_samples_ = 0;
        hop_idx_ = -1;
        carry_len_ = 0;
        carry_.fill(0);
        dets_.clear();
        n_refs_added_ = 0;
        n_refs_dropped_ = 0;
        n_refs_expired_ = 0;
        n_feature_candidates_ = 0;
        n_wave_rejected_ = 0;
    }

    void set_thresholds(const Thresholds& t) { thr_ = t; }
    const Thresholds& thresholds() const { return thr_; }

    double stream_time_s() const { return hop_idx_ < 0 ? 0.0 : (double)(hop_idx_ + 1) * 0.01; }
    int64_t hop_index() const { return hop_idx_; }
    int64_t total_samples() const { return total_samples_; }

    // ---- Reference Marker ring (memory only) -------------------------------
    // Registers a spoken self-voice PCM window that starts playing at onset_s.
    // Returns the slot index, or -1 when the window is empty/too long.
    int add_reference(int64_t id, double onset_s, const int16_t* pcm, size_t n_samples) {
        if (!pcm || n_samples < (size_t)kFrameLen) return -1;
        const int max_samples = kMaxRefFrames * kHop;  // 640 ms
        int L = (int)n_samples;
        if (L > max_samples) L = max_samples;
        const int M = (L + kHop - 1) / kHop;
        if (M > kMaxRefFrames) return -1;

        RefMarker r;
        r.used = true;
        r.matched = false;
        r.id = id;
        r.onset_s = onset_s;
        r.onset_sample = (int64_t)std::llround(onset_s * (double)kSR);
        r.n_samples = L;
        r.n_frames = M;
        r.pcm.assign(pcm, pcm + L);
        r.dur_s = (double)L / (double)kSR;

        double sx = 0.0, sx2 = 0.0;
        for (int i = 0; i < L; ++i) {
            const double x = (double)r.pcm[(size_t)i] / 32768.0;
            sx += x;
            sx2 += x * x;
        }
        r.rms = std::sqrt(sx2 / (double)L);
        r.pcm_sum = sx;
        r.pcm_sum2 = sx2;

        int16_t frame[kFrameLen];
        double ref_rms2 = 0.0;
        for (int j = 0; j < M; ++j) {
            // frame j covers reference samples [(j-1)*160, (j+1)*160) (zero padded)
            const int start = (j - 1) * kHop;
            for (int k = 0; k < kFrameLen; ++k) {
                const int idx = start + k;
                frame[k] = (idx >= 0 && idx < L) ? r.pcm[(size_t)idx] : (int16_t)0;
            }
            const BandFeat f = feat_from_frame(frame, kFrameLen);
            r.logrms[(size_t)j] = f.logrms;
            r.shape[(size_t)j] = f.shape;
            ref_rms2 += (double)f.rms * (double)f.rms;
        }
        if (ref_rms2 <= 0.0) return -1;

        const int slot = next_ref_slot_;
        next_ref_slot_ = (next_ref_slot_ + 1) % kRefRing;
        if (refs_[(size_t)slot].used) ++n_refs_dropped_;  // ring overwrite (oldest)
        refs_[(size_t)slot] = std::move(r);
        ++n_refs_added_;
        return slot;
    }

    // ---- Input stream (10 ms hops) -----------------------------------------
    void process_hop(const int16_t* hop, size_t offset = 0) {
        for (int i = 0; i < kHop; ++i) {
            pcm_ring_[(size_t)(total_samples_ % kHistSamples)] = hop[offset + i];
            ++total_samples_;
        }
        ++hop_idx_;
        const int64_t n = hop_idx_;

        int16_t frame[kFrameLen];
        const int64_t f_start = (n - 1) * kHop;
        for (int k = 0; k < kFrameLen; ++k) {
            int16_t v = 0;
            sample_at(f_start + k, &v);
            frame[k] = v;
        }
        HistSlot& hs = hist_[(size_t)(n % kHistHops)];
        hs.fi = n;
        hs.feat = feat_from_frame(frame, kFrameLen);

        for (RefMarker& r : refs_) {
            if (!r.used || r.matched) continue;
            const int64_t base_hop = (r.onset_sample + kHop / 2) / kHop;  // nearest 10 ms hop
            // Candidate delay whose aligned window ends one hop behind the current hop.
            const int64_t lag_hop = n - base_hop - r.n_frames;
            if (lag_hop >= kMinLagHops && lag_hop <= kMaxLagHops) {
                evaluate_candidate(r, base_hop, (int)lag_hop);
            }
            // The full 20..400 ms lag range has been scanned: promote the best
            // candidate (highest sample-accurate waveform correlation).
            if (r.has_cand && n >= base_hop + kMaxLagHops + r.n_frames) {
                finalize_ref(r);
            }
        }
        // Drop stale references far beyond the maximum delay window.
        for (RefMarker& r : refs_) {
            if (!r.used || r.matched) continue;
            if (n > (r.onset_sample + kHop / 2) / kHop + r.n_frames + kMaxLagHops + 2) {
                r.used = false;
                ++n_refs_expired_;
            }
        }
    }

    // End of stream: promote any pending best candidate without waiting for the
    // remaining lag window.
    void finalize_pending() {
        for (RefMarker& r : refs_) {
            if (r.used && !r.matched && r.has_cand) finalize_ref(r);
        }
    }

    // Feed an arbitrary PCM buffer; carry keeps the 10 ms hop alignment.
    size_t feed(const int16_t* pcm, size_t n_samples) {
        size_t processed = 0;
        size_t i = 0;
        if (carry_len_ > 0) {
            while (carry_len_ < kHop && i < n_samples) carry_[(size_t)carry_len_++] = pcm[i++];
            if (carry_len_ == kHop) {
                process_hop(carry_.data(), 0);
                carry_len_ = 0;
                ++processed;
            }
        }
        while (i + (size_t)kHop <= n_samples) {
            process_hop(pcm, i);
            i += (size_t)kHop;
            ++processed;
        }
        while (i < n_samples && carry_len_ < kHop) carry_[(size_t)carry_len_++] = pcm[i++];
        return processed;
    }
    int flush_partial() {
        if (carry_len_ == 0) return 0;
        for (int i = carry_len_; i < kHop; ++i) carry_[(size_t)i] = 0;
        carry_len_ = 0;
        process_hop(carry_.data(), 0);
        return 1;
    }

    // ---- Queries -----------------------------------------------------------
    const std::vector<Detection>& detections() const { return dets_; }

    // Is time_s inside any detected self-voice span (± tol_s)?  Pick the
    // detection whose local audio best matches its reference.
    int span_at(double time_s, double tol_s = 0.06) const {
        int best = -1;
        double best_w = -2.0;
        for (size_t i = 0; i < dets_.size(); ++i) {
            const Detection& d = dets_[i];
            if (time_s < d.span_start_s - tol_s || time_s > d.span_end_s + tol_s) continue;
            const double w = classify_local(d, time_s);
            if (w > best_w) {
                best_w = w;
                best = (int)i;
            }
        }
        return best;
    }

    // Returns the detection index when the event at time_s is dominated by that
    // self-voice reference (so the user syllable event is the self echo and is
    // dropped).  Returns -1 when the event is outside every detection or the
    // local audio around it is not dominated by the reference (e.g. a user voice
    // overlapping the echo) — never suppress a foreign voice.
    int classify_event(double time_s, double tol_s = 0.06) const {
        int best = -1;
        double best_w = -2.0;
        for (size_t i = 0; i < dets_.size(); ++i) {
            const Detection& d = dets_[i];
            if (time_s < d.span_start_s - tol_s || time_s > d.span_end_s + tol_s) continue;
            const double w = classify_local(d, time_s);
            if (w > best_w) {
                best_w = w;
                best = (int)i;
            }
        }
        if (best < 0) return -1;
        const double resid = std::max(0.0, 1.0 - best_w * best_w);
        if (best_w >= thr_.dom_wave_corr && resid <= thr_.dom_resid_max) return best;
        return -1;
    }

    // Local normalised waveform correlation around an event time (0 when the
    // window has no input/ref energy).
    double event_local_wcorr(double time_s, int det_index) const {
        if (det_index < 0 || det_index >= (int)dets_.size()) return 0.0;
        return classify_local(dets_[(size_t)det_index], time_s);
    }

    int64_t refs_added() const { return n_refs_added_; }
    int64_t refs_dropped() const { return n_refs_dropped_; }
    int64_t refs_expired() const { return n_refs_expired_; }
    int64_t feature_candidates() const { return n_feature_candidates_; }
    int64_t wave_rejected() const { return n_wave_rejected_; }
    int refs_in_ring() const {
        int n = 0;
        for (const RefMarker& r : refs_) {
            if (r.used) ++n;
        }
        return n;
    }

private:
    struct HistSlot {
        int64_t fi = -1;
        BandFeat feat{};
    };

    bool sample_at(int64_t idx, int16_t* out) const {
        if (idx < 0 || idx >= total_samples_) return false;
        if (idx < total_samples_ - kHistSamples) return false;
        *out = pcm_ring_[(size_t)(idx % kHistSamples)];
        return true;
    }

    const BandFeat* hist_at(int64_t idx) const {
        if (idx < 0 || idx > hop_idx_) return nullptr;
        if (idx < hop_idx_ - (kHistHops - 1)) return nullptr;
        const HistSlot& hs = hist_[(size_t)(idx % kHistHops)];
        if (hs.fi != idx) return nullptr;
        return &hs.feat;
    }

    // Reference-vs-input feature score at a frame alignment (env corr, spectral
    // cosine, gain).  Returns false when the candidate cannot pass the gates.
    bool feature_score(const RefMarker& r, int64_t idx0, double* out_env, double* out_spec,
                       double* out_gain, double* out_score) const {
        const int M = r.n_frames;
        double sr = 0.0, si = 0.0, srr = 0.0, sii = 0.0, sri = 0.0;
        double spec_sum = 0.0;
        int spec_n = 0;
        double e_ref = 0.0, e_in = 0.0;
        for (int j = 0; j < M; ++j) {
            const BandFeat* f = hist_at(idx0 + j);
            if (!f) return false;
            const double lr = (double)r.logrms[(size_t)j];
            const double li = (double)f->logrms;
            sr += lr;
            si += li;
            srr += lr * lr;
            sii += li * li;
            sri += lr * li;
            const double rr = std::exp(lr) - 1e-4;
            e_ref += rr * rr;
            e_in += (double)f->rms * (double)f->rms;
            if (r.logrms[(size_t)j] > -4.6f) {  // reference frame above noise floor (rms > 0.01)
                double dot = 0.0;
                for (int b = 0; b < 8; ++b) dot += (double)r.shape[(size_t)j][(size_t)b] * (double)f->shape[(size_t)b];
                spec_sum += dot;
                ++spec_n;
            }
        }
        if (spec_n < 3) return false;
        const double var_r = srr - sr * sr / (double)M;
        const double var_i = sii - si * si / (double)M;
        if (var_r <= 1e-6 || var_i <= 1e-6) return false;
        const double cov = sri - sr * si / (double)M;
        const double env_corr = cov / std::sqrt(var_r * var_i);
        const double spec_sim = spec_sum / (double)spec_n;

        const double gain = std::sqrt(e_in / (e_ref + 1e-12));
        if (env_corr < thr_.env_corr || spec_sim < thr_.spec_sim) return false;
        if (gain < thr_.gain_min || gain > thr_.gain_max) return false;
        *out_env = env_corr;
        *out_spec = spec_sim;
        *out_gain = gain;
        *out_score = 0.45 * env_corr + 0.55 * spec_sim;
        return true;
    }

    double wave_corr_at(const RefMarker& r, int64_t start, double* out_gain) const {
        const int L = r.n_samples;
        if (start < 0 || start + L > total_samples_) return -1.0;
        if (start < total_samples_ - kHistSamples) return -1.0;
        double sy = 0.0, sy2 = 0.0, sxy = 0.0;
        for (int i = 0; i < L; ++i) {
            int16_t v = 0;
            sample_at(start + i, &v);
            const double x = (double)r.pcm[(size_t)i] / 32768.0;
            const double y = (double)v / 32768.0;
            sy += y;
            sy2 += y * y;
            sxy += x * y;
        }
        const double sx = r.pcm_sum;
        const double sx2 = r.pcm_sum2;
        const double vx = (double)L * sx2 - sx * sx;
        const double vy = (double)L * sy2 - sy * sy;
        if (vx <= 1e-12 || vy <= 1e-12) return -1.0;
        const double cov = (double)L * sxy - sx * sy;
        const double wc = cov / std::sqrt(vx * vy);
        if (out_gain) *out_gain = std::sqrt((sy2 / (double)L) / (sx2 / (double)L + 1e-12));
        return wc;
    }

    // Sample-accurate search around the coarse-lag start position.
    double refine_wave(const RefMarker& r, int64_t approx_start, int64_t* out_start,
                       double* out_gain) const {
        double best = -1.0;
        int64_t best_start = approx_start;
        double best_gain = 0.0;
        for (int d = -kHop; d <= kHop; d += 4) {
            double g = 0.0;
            const double w = wave_corr_at(r, approx_start + d, &g);
            if (w > best) {
                best = w;
                best_start = approx_start + d;
                best_gain = g;
            }
        }
        // fine ±4 samples around the best coarse offset
        const int64_t coarse = best_start;
        for (int d = -4; d <= 4; ++d) {
            double g = 0.0;
            const double w = wave_corr_at(r, coarse + d, &g);
            if (w > best) {
                best = w;
                best_start = coarse + d;
                best_gain = g;
            }
        }
        if (out_start) *out_start = best_start;
        if (out_gain) *out_gain = best_gain;
        return best;
    }

    void evaluate_candidate(RefMarker& r, int64_t base_hop, int lag_hop) {
        (void)base_hop;
        // try the three frame shifts (10 ms grid alignment jitter)
        double best_score = -1.0, best_env = 0.0, best_spec = 0.0, best_gain = 0.0;
        int best_shift = 0;
        for (int shift = -1; shift <= 1; ++shift) {
            const int64_t idx0 = hop_idx_ - r.n_frames + shift;
            double env = 0.0, spec = 0.0, gain = 0.0, score = 0.0;
            if (!feature_score(r, idx0, &env, &spec, &gain, &score)) continue;
            if (score > best_score) {
                best_score = score;
                best_env = env;
                best_spec = spec;
                best_gain = gain;
                best_shift = shift;
            }
        }
        if (best_score < 0.0) return;
        ++n_feature_candidates_;

        // Coarse start sample of the reference voice in the input stream.
        const int64_t approx_start = r.onset_sample + (int64_t)(lag_hop + best_shift) * kHop;
        int64_t start_sample = 0;
        double wgain = 0.0;
        const double wcorr = refine_wave(r, approx_start, &start_sample, &wgain);
        const double resid = wcorr > 0.0 ? std::max(0.0, 1.0 - wcorr * wcorr) : 1.0;
        if (wcorr < thr_.wave_corr || resid > thr_.resid_max || wgain < thr_.gain_min ||
            wgain > thr_.gain_max) {
            ++n_wave_rejected_;
            return;
        }

        Detection d;
        d.ref_id = r.id;
        for (int si = 0; si < kRefRing; ++si) {
            if (&refs_[(size_t)si] == &r) {
                d.ref_slot = si;
                break;
            }
        }
        d.speak_onset_s = r.onset_s;
        d.start_sample = start_sample;
        d.span_start_s = (double)start_sample / (double)kSR;
        d.span_end_s = (double)(start_sample + r.n_samples) / (double)kSR;
        d.lag_ms = (double)(start_sample - r.onset_sample) * 1000.0 / (double)kSR;
        d.env_corr = best_env;
        d.spec_sim = best_spec;
        d.wcorr = wcorr;
        d.gain = wgain > 0.0 ? wgain : best_gain;
        d.resid = resid;
        d.score = best_score;
        d.rank = 0.6 * wcorr + 0.4 * best_score;
        if (!r.has_cand || d.rank > r.best.rank) {
            r.best = d;
            r.has_cand = true;
        }
    }

    void finalize_ref(RefMarker& r) {
        if (!r.used || r.matched || !r.has_cand) return;
        dets_.push_back(r.best);
        r.matched = true;
    }

    // Local waveform correlation between the input around time_s and the
    // detection's reference at the detected lag.  The window is NOT clipped to
    // the span: the reference is zero outside its span, so any extra energy
    // around the event (a user voice overlapping or following the echo) lowers
    // the correlation and keeps the event from being suppressed.
    double classify_local(const Detection& d, double time_s) const {
        if (d.ref_slot < 0 || d.ref_slot >= kRefRing) return 0.0;
        const RefMarker& cr = refs_[(size_t)d.ref_slot];
        if (!cr.used || cr.id != d.ref_id) return 0.0;
        const RefMarker* r = &cr;
        const double w0 = time_s - 0.06;
        const double w1 = time_s + 0.10;
        const int64_t a = (int64_t)std::llround(w0 * (double)kSR);
        const int64_t b = (int64_t)std::llround(w1 * (double)kSR);
        double sxx = 0.0, syy = 0.0, sxy = 0.0;
        int64_t cnt = 0;
        for (int64_t i = a; i < b; ++i) {
            const int64_t ridx = i - d.start_sample;
            const double x = (ridx >= 0 && ridx < r->n_samples) ? (double)r->pcm[(size_t)ridx] / 32768.0 : 0.0;
            int16_t v = 0;
            if (!sample_at(i, &v)) v = 0;
            const double y = (double)v / 32768.0;
            sxx += x * x;
            syy += y * y;
            sxy += x * y;
            ++cnt;
        }
        if (cnt <= 0 || sxx <= 1e-9 || syy <= 1e-9) return 0.0;
        const double wc = sxy / std::sqrt(sxx * syy);
        return wc < 0.0 ? 0.0 : wc;
    }

    Thresholds thr_{};
    std::array<RefMarker, kRefRing> refs_{};
    int next_ref_slot_ = 0;
    std::array<HistSlot, kHistHops> hist_{};
    std::array<int16_t, kHistSamples> pcm_ring_{};
    std::array<int16_t, kHop> carry_{};
    int carry_len_ = 0;
    int64_t total_samples_ = 0;
    int64_t hop_idx_ = -1;
    std::vector<Detection> dets_;
    int64_t n_refs_added_ = 0;
    int64_t n_refs_dropped_ = 0;
    int64_t n_refs_expired_ = 0;
    int64_t n_feature_candidates_ = 0;
    int64_t n_wave_rejected_ = 0;
};

}  // namespace sv
}  // namespace wk
