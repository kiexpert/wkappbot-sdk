// synth.hpp — deterministic in-memory synthetic stimuli for the WK Shorthand bench.
// No files, no external deps: used for the 3 built-in stimuli and the 3,600 s loop.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <utility>
#include <vector>

namespace wk {
namespace synth {

inline constexpr int kSR = 16000;
inline constexpr double kPi_ = 3.14159265358979323846;
inline constexpr double kTwoPi = 6.28318530717958647692;

struct Rng {
    uint64_t s;
    explicit Rng(uint64_t seed) : s(seed ? seed : 0x9E3779B97F4A7C15ULL) {}
    uint64_t next_u64() {
        uint64_t x = s;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        s = x;
        return x * 2685821657736338717ULL;
    }
    double next() { return (double)(next_u64() >> 11) * (1.0 / 9007199254740992.0); }
    double uniform(double a, double b) { return a + (b - a) * next(); }
    double gaussian() {
        double u1 = next();
        if (u1 < 1e-12) u1 = 1e-12;
        double u2 = next();
        return std::sqrt(-2.0 * std::log(u1)) * std::cos(kTwoPi * u2);
    }
};

struct Formant {
    double fc, bw, g;
};

inline const std::vector<std::vector<Formant>>& train_forms() {
    static const std::vector<std::vector<Formant>> f = {
        {{800, 250, 0.6}, {1300, 300, 0.4}, {2600, 400, 0.2}},
        {{300, 200, 0.7}, {2300, 350, 0.5}, {3000, 400, 0.2}},
        {{350, 200, 0.6}, {800, 300, 0.4}, {2400, 450, 0.15}},
        {{550, 220, 0.6}, {1800, 320, 0.45}, {2700, 420, 0.2}}};
    return f;
}

inline std::vector<int16_t> synth_vowel(double dur_s, double f0, char formant, uint64_t seed,
                                        double tremolo_hz = 0.0, double tremolo_depth = 0.0) {
    const std::vector<Formant> forms = (formant == 'i')
        ? std::vector<Formant>{{300, 200, 0.7}, {2300, 350, 0.5}, {3000, 400, 0.2}}
        : (formant == 'u')
              ? std::vector<Formant>{{350, 200, 0.6}, {800, 300, 0.4}, {2400, 450, 0.15}}
              : std::vector<Formant>{{800, 250, 0.6}, {1300, 300, 0.4}, {2600, 400, 0.2}};
    const int n = (int)std::llround(dur_s * kSR);
    Rng rng(seed);
    struct Harm { double f, w, ph; };
    std::vector<Harm> hs;
    for (int k = 1; k < 28; ++k) {
        const double f = k * f0;
        if (f > 7000.0) break;
        double w = 0.04;
        for (const auto& fm : forms) w += fm.g * std::exp(-0.5 * std::pow((f - fm.fc) / fm.bw, 2));
        hs.push_back(Harm{f, w, rng.uniform(0.0, kTwoPi)});
    }
    std::vector<double> y((size_t)n);
    double max_abs = 1e-9;
    for (int i = 0; i < n; ++i) {
        const double t = i / (double)kSR;
        double s = 0.0;
        for (const auto& h : hs) s += h.w * std::sin(kTwoPi * h.f * t + h.ph);
        y[(size_t)i] = s;
        max_abs = std::max(max_abs, std::abs(s));
    }
    std::vector<int16_t> out((size_t)n);
    const int fade = (int)std::floor(0.03 * kSR);
    for (int i = 0; i < n; ++i) {
        const double tt = i / (double)kSR;
        double env = 1.0;
        if (tremolo_depth > 0.0) {
            env *= 1.0 - tremolo_depth + tremolo_depth * (0.5 + 0.5 * std::sin(kTwoPi * tremolo_hz * tt));
        }
        if (i < fade) env *= (double)i / (double)(fade - 1);
        if (i >= n - fade) env *= 1.0 - (double)(i - (n - fade)) / (double)(fade - 1);
        double v = (y[(size_t)i] / max_abs) * env * 0.25 * 32768.0;
        long iv = std::lround(v);
        if (iv > 32767) iv = 32767;
        if (iv < -32768) iv = -32768;
        out[(size_t)i] = (int16_t)iv;
    }
    return out;
}

struct TrainSample {
    std::vector<int16_t> pcm;
    std::vector<double> onsets;
};

inline std::vector<int16_t> apply_rir(const std::vector<int16_t>& pcm,
                                      const std::vector<std::pair<double, double>>& taps) {
    const size_t n = pcm.size();
    std::vector<double> x(n);
    std::vector<double> y(n);
    for (size_t i = 0; i < n; ++i) { x[i] = pcm[i]; y[i] = pcm[i]; }
    for (const auto& tap : taps) {
        if (tap.first <= 0.0) continue;
        const long d = std::llround(tap.first * kSR / 1000.0);
        if (d <= 0) continue;
        for (size_t i = (size_t)d; i < n; ++i) y[i] += tap.second * x[i - (size_t)d];
    }
    std::vector<int16_t> out(n);
    for (size_t i = 0; i < n; ++i) {
        long iv = std::lround(y[i]);
        if (iv > 32767) iv = 32767;
        if (iv < -32768) iv = -32768;
        out[i] = (int16_t)iv;
    }
    return out;
}

inline TrainSample make_syllable_train(int n_syl = 24, double spacing = 0.34, uint64_t seed = 1,
                                       const std::vector<std::pair<double, double>>& rir = {},
                                       double token_len_s = 0.22) {
    Rng rng(seed * 7919ULL + 17ULL);
    const int total = (int)std::llround((n_syl * spacing + 0.5) * kSR);
    std::vector<double> y((size_t)total, 0.0);
    std::vector<double> onsets;
    const int token_len = (int)std::llround(token_len_s * kSR);
    const auto& forms = train_forms();
    for (int i = 0; i < n_syl; ++i) {
        const double onset = 0.25 + i * spacing + rng.uniform(-0.012, 0.012);
        onsets.push_back(std::round(onset * 10000.0) / 10000.0);
        const long a = std::lround(onset * kSR);
        const double f0 = rng.uniform(115.0, 215.0);
        const auto& form = forms[(size_t)(i % (int)forms.size())];
        struct Harm { double f, w, ph; };
        std::vector<Harm> hs;
        for (int k = 1; k < 30; ++k) {
            const double f = k * f0;
            if (f > 7000.0) break;
            double w = 0.04;
            for (const auto& fm : form) w += fm.g * std::exp(-0.5 * std::pow((f - fm.fc) / fm.bw, 2));
            hs.push_back(Harm{f, w, rng.uniform(0.0, kTwoPi)});
        }
        std::vector<double> tok((size_t)token_len);
        double max_abs = 1e-9;
        for (int j = 0; j < token_len; ++j) {
            const double t = j / (double)kSR;
            double s = 0.0;
            for (const auto& h : hs) s += h.w * std::sin(kTwoPi * h.f * t + h.ph);
            tok[(size_t)j] = s;
            max_abs = std::max(max_abs, std::abs(s));
        }
        std::vector<double> env((size_t)token_len, 1.0);
        int att = (int)std::max(8.0, std::floor(std::min(0.035, token_len_s * 0.25) * kSR));
        int dec = (int)std::max(8.0, std::floor(std::min(0.075, token_len_s * 0.35) * kSR));
        if (att > token_len) att = token_len;
        if (dec > token_len) dec = token_len;
        for (int j = 0; j < att; ++j) {
            const double th = (att > 1) ? (0.5 * kPi_ * (double)j / (double)(att - 1)) : 0.0;
            env[(size_t)j] = std::pow(std::sin(th), 2.0);
        }
        for (int j = 0; j < dec; ++j) {
            const double th = (dec > 1) ? (0.5 * kPi_ * (1.0 - (double)j / (double)(dec - 1))) : 0.0;
            env[(size_t)(token_len - dec + j)] = std::pow(std::sin(th), 2.0);
        }
        const double amp = rng.uniform(0.14, 0.24);
        const long b = std::min<long>(total, a + token_len);
        for (long j = 0; j < b - a; ++j) {
            y[(size_t)(a + j)] += (tok[(size_t)j] / max_abs) * env[(size_t)j] * amp;
        }
    }
    for (int j = 0; j < total; ++j) y[(size_t)j] += 0.0008 * rng.gaussian();
    std::vector<int16_t> pcm((size_t)total);
    for (int j = 0; j < total; ++j) {
        const double c = std::max(-1.0, std::min(1.0, y[(size_t)j]));
        long iv = std::lround(c * 32768.0);
        if (iv > 32767) iv = 32767;
        if (iv < -32768) iv = -32768;
        pcm[(size_t)j] = (int16_t)iv;
    }
    if (!rir.empty()) pcm = apply_rir(pcm, rir);
    return TrainSample{pcm, onsets};
}

}  // namespace synth
}  // namespace wk
