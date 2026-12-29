// self_voice_scenarios.hpp — silent synthetic loopback scenarios for the
// Self-Echo Suppressor.  No speaker or microphone is touched: the device's own
// output is simulated as a delayed, attenuated, simply-reflected copy of a
// deterministic synthetic "wkhush voice" token mixed into the input PCM.
//
// Scenarios (ground truth is carried alongside the input):
//   self_loop_060 / self_loop_140 / self_loop_250
//       clean self-voice loopback only: tau = 60 / 140 / 250 ms, attenuation
//       plus one simple reflection (6..10 ms, +18..22%).
//   self_mix_alternate
//       self-voice loopback alternating with a different (user) voice.
//   self_mix_overlap
//       the user voice starts while the self-voice loopback is still sounding.
//   self_user_only
//       pure user speech, zero self voice in the input, but reference markers
//       are present (wkhush spoke earlier and nothing came back) -> false
//       suppress probe.
#pragma once

#include <cmath>
#include <cstdint>
#include <string>
#include <vector>

#include "synth.hpp"

namespace wk {
namespace sv {
namespace scenario {

struct SelfSpeak {
    int64_t id = 0;
    double onset_s = 0.0;
    std::vector<int16_t> pcm;
};

struct UserSyl {
    double onset_s = 0.0;
    double dur_s = 0.22;
};

struct Scenario {
    std::string name;
    std::vector<int16_t> input;     // mixed microphone signal (s16le 16 kHz mono)
    std::vector<SelfSpeak> speaks;  // wkhush voice reference markers (speak timeline)
    std::vector<UserSyl> user;      // ground-truth user syllables in the input
    double tau_ms = 0.0;
    double gain = 0.0;
    double refl_ms = 0.0;
    double refl_gain = 0.0;
    double duration_s = 0.0;
};

inline uint64_t splitmix64(uint64_t x) {
    x += 0x9E3779B97F4A7C15ULL;
    x = (x ^ (x >> 30)) * 0xBF58476D1CE4E5B9ULL;
    x = (x ^ (x >> 27)) * 0x94D049BB133111EBULL;
    return x ^ (x >> 31);
}

inline const std::vector<std::vector<wk::synth::Formant>>& self_forms() {
    return wk::synth::train_forms();
}

// A distinct speaker (different formant sets and higher pitch) for the user voice.
inline const std::vector<std::vector<wk::synth::Formant>>& user_forms() {
    static const std::vector<std::vector<wk::synth::Formant>> f = {
        {{500, 200, 0.65}, {1700, 300, 0.45}, {2900, 400, 0.20}},
        {{700, 230, 0.60}, {1500, 280, 0.50}, {2500, 400, 0.20}},
        {{320, 180, 0.70}, {2100, 320, 0.45}, {3100, 400, 0.15}},
        {{600, 210, 0.60}, {2000, 330, 0.40}, {2800, 400, 0.20}},
    };
    return f;
}

// Deterministic 220 ms voice token.  voice 0 = wkhush self voice, voice 1 = user.
inline std::vector<int16_t> make_token(int64_t id, int voice, double token_len_s = 0.22,
                                       double amp = 0.22) {
    constexpr int SR = 16000;
    const int len = (int)std::llround(token_len_s * SR);
    const uint64_t h = splitmix64((uint64_t)id * 7919ULL + (uint64_t)(voice + 1) * 104729ULL);
    wk::synth::Rng rng(h);
    const auto& forms = (voice == 0) ? self_forms() : user_forms();
    const auto& form = forms[(size_t)(h % forms.size())];
    const double f0 = (voice == 0) ? (150.0 + 30.0 * rng.next()) : (215.0 + 65.0 * rng.next());
    struct Harm {
        double f, w, ph;
    };
    std::vector<Harm> hs;
    for (int k = 1; k < 30; ++k) {
        const double f = k * f0;
        if (f > 7000.0) break;
        double w = 0.04;
        for (const auto& fm : form) w += fm.g * std::exp(-0.5 * std::pow((f - fm.fc) / fm.bw, 2));
        hs.push_back(Harm{f, w, rng.uniform(0.0, wk::synth::kTwoPi)});
    }
    std::vector<double> y((size_t)len);
    double max_abs = 1e-9;
    for (int j = 0; j < len; ++j) {
        const double t = j / (double)SR;
        double s = 0.0;
        for (const auto& hh : hs) s += hh.w * std::sin(wk::synth::kTwoPi * hh.f * t + hh.ph);
        y[(size_t)j] = s;
        max_abs = std::max(max_abs, std::abs(s));
    }
    std::vector<double> env((size_t)len, 1.0);
    int att = (int)std::max(8.0, std::floor(std::min(0.035, token_len_s * 0.25) * SR));
    int dec = (int)std::max(8.0, std::floor(std::min(0.075, token_len_s * 0.35) * SR));
    if (att > len) att = len;
    if (dec > len) dec = len;
    for (int j = 0; j < att; ++j) {
        const double th = (att > 1) ? (0.5 * wk::synth::kPi_ * (double)j / (double)(att - 1)) : 0.0;
        env[(size_t)j] = std::pow(std::sin(th), 2.0);
    }
    for (int j = 0; j < dec; ++j) {
        const double th = (dec > 1) ? (0.5 * wk::synth::kPi_ * (1.0 - (double)j / (double)(dec - 1))) : 0.0;
        env[(size_t)(len - dec + j)] = std::pow(std::sin(th), 2.0);
    }
    std::vector<int16_t> out((size_t)len);
    for (int j = 0; j < len; ++j) {
        const double v = (y[(size_t)j] / max_abs) * env[(size_t)j] * amp;
        long iv = std::lround(std::max(-1.0, std::min(1.0, v)) * 32768.0);
        if (iv > 32767) iv = 32767;
        if (iv < -32768) iv = -32768;
        out[(size_t)j] = (int16_t)iv;
    }
    return out;
}

// The wkhush self voice token used by the --speak hook prototype.
inline std::vector<int16_t> make_self_token(int64_t id) { return make_token(id, 0, 0.22, 0.22); }

inline void mix_into(std::vector<double>& y, const std::vector<int16_t>& tok, int64_t pos, double g) {
    for (size_t j = 0; j < tok.size(); ++j) {
        const int64_t k = pos + (int64_t)j;
        if (k < 0 || k >= (int64_t)y.size()) continue;
        y[(size_t)k] += g * (double)tok[j] / 32768.0;
    }
}

inline std::vector<int16_t> finish(const std::vector<double>& y, uint64_t seed, double noise) {
    wk::synth::Rng rng(seed);
    std::vector<int16_t> out(y.size());
    for (size_t i = 0; i < y.size(); ++i) {
        const double v = y[i] + noise * rng.gaussian();
        long iv = std::lround(std::max(-1.0, std::min(1.0, v)) * 32768.0);
        if (iv > 32767) iv = 32767;
        if (iv < -32768) iv = -32768;
        out[i] = (int16_t)iv;
    }
    return out;
}

inline bool exists(const std::string& name) {
    return name == "self_loop_060" || name == "self_loop_140" || name == "self_loop_250" ||
           name == "self_mix_alternate" || name == "self_mix_overlap" || name == "self_user_only";
}

inline Scenario build(const std::string& name) {
    constexpr int SR = 16000;
    Scenario sc;
    sc.name = name;
    sc.speaks.clear();
    sc.user.clear();
    sc.input.clear();
    sc.duration_s = 0.0;

    if (name == "self_loop_060" || name == "self_loop_140" || name == "self_loop_250") {
        const int tau = (name == "self_loop_060") ? 60 : (name == "self_loop_140") ? 140 : 250;
        const double gain = (tau == 60) ? 0.55 : (tau == 140) ? 0.52 : 0.48;
        const double refl_ms = (tau == 60) ? 6.0 : (tau == 140) ? 8.0 : 10.0;
        const double refl_gain = (tau == 60) ? 0.18 : (tau == 140) ? 0.20 : 0.22;
        const int n = 12;
        const double first = 0.30;
        const double spacing = 0.42;
        const double total_s = first + n * spacing + 0.9;
        std::vector<double> y((size_t)std::llround(total_s * SR), 0.0);
        const int tau_s = (int)std::llround(tau / 1000.0 * SR);
        const int refl_s = (int)std::llround(refl_ms / 1000.0 * SR);
        for (int i = 0; i < n; ++i) {
            const int64_t id = 1000 + i;
            const double onset = first + i * spacing;
            auto tok = make_token(id, 0, 0.22, 0.22);
            sc.speaks.push_back(SelfSpeak{id, onset, tok});
            const int64_t pos = (int64_t)std::llround(onset * SR) + tau_s;
            mix_into(y, tok, pos, gain);
            mix_into(y, tok, pos + refl_s, gain * refl_gain);
        }
        sc.input = finish(y, 9001ULL, 0.0004);
        sc.tau_ms = tau;
        sc.gain = gain;
        sc.refl_ms = refl_ms;
        sc.refl_gain = refl_gain;
        sc.duration_s = total_s;
        return sc;
    }

    if (name == "self_mix_alternate") {
        const int tau = 140;
        const double gain = 0.55;
        const double refl_ms = 8.0;
        const double refl_gain = 0.20;
        const int n = 10;
        const double first = 0.30;
        const double slot = 0.84;
        const double total_s = first + n * slot + 0.9;
        std::vector<double> y((size_t)std::llround(total_s * SR), 0.0);
        const int tau_s = (int)std::llround(tau / 1000.0 * SR);
        const int refl_s = (int)std::llround(refl_ms / 1000.0 * SR);
        for (int i = 0; i < n; ++i) {
            const double self_on = first + i * slot;
            const int64_t sid = 1000 + i;
            auto tok = make_token(sid, 0, 0.22, 0.22);
            sc.speaks.push_back(SelfSpeak{sid, self_on, tok});
            const int64_t pos = (int64_t)std::llround(self_on * SR) + tau_s;
            mix_into(y, tok, pos, gain);
            mix_into(y, tok, pos + refl_s, gain * refl_gain);
            // user syllable in the gap after the self-voice loopback has ended
            const double user_on = self_on + 0.46;
            auto utok = make_token(2000 + i, 1, 0.22, 0.20);
            sc.user.push_back(UserSyl{user_on, 0.22});
            mix_into(y, utok, (int64_t)std::llround(user_on * SR), 1.0);
        }
        sc.input = finish(y, 9002ULL, 0.0004);
        sc.tau_ms = tau;
        sc.gain = gain;
        sc.refl_ms = refl_ms;
        sc.refl_gain = refl_gain;
        sc.duration_s = total_s;
        return sc;
    }

    if (name == "self_mix_overlap") {
        const int tau = 140;
        const double gain = 0.68;
        const double refl_ms = 8.0;
        const double refl_gain = 0.18;
        const int n = 10;
        const double first = 0.30;
        const double slot = 0.86;
        const double total_s = first + n * slot + 0.9;
        std::vector<double> y((size_t)std::llround(total_s * SR), 0.0);
        const int tau_s = (int)std::llround(tau / 1000.0 * SR);
        const int refl_s = (int)std::llround(refl_ms / 1000.0 * SR);
        for (int i = 0; i < n; ++i) {
            const double self_on = first + i * slot;
            const int64_t sid = 1000 + i;
            auto tok = make_token(sid, 0, 0.22, 0.22);
            sc.speaks.push_back(SelfSpeak{sid, self_on, tok});
            const int64_t pos = (int64_t)std::llround(self_on * SR) + tau_s;
            mix_into(y, tok, pos, gain);
            mix_into(y, tok, pos + refl_s, gain * refl_gain);
            // user syllable starts near the tail of the looped self voice, so the
            // user boundary lands inside the detected self-voice span while the
            // local audio around the boundary is user-dominated.
            const double user_on = self_on + 0.01;
            auto utok = make_token(2000 + i, 1, 0.22, 0.16);
            sc.user.push_back(UserSyl{user_on, 0.22});
            mix_into(y, utok, (int64_t)std::llround(user_on * SR), 1.0);
        }
        sc.input = finish(y, 9003ULL, 0.0004);
        sc.tau_ms = tau;
        sc.gain = gain;
        sc.refl_ms = refl_ms;
        sc.refl_gain = refl_gain;
        sc.duration_s = total_s;
        return sc;
    }

    if (name == "self_user_only") {
        const int n = 12;
        const double first = 0.25;
        const double spacing = 0.34;
        const double total_s = first + n * spacing + 0.9;
        std::vector<double> y((size_t)std::llround(total_s * SR), 0.0);
        for (int i = 0; i < n; ++i) {
            const double on = first + i * spacing;
            auto utok = make_token(2000 + i, 1, 0.22, 0.20);
            sc.user.push_back(UserSyl{on, 0.22});
            mix_into(y, utok, (int64_t)std::llround(on * SR), 1.0);
        }
        // Reference markers exist (wkhush spoke earlier) but none returns in the input.
        for (int i = 0; i < 6; ++i) {
            const int64_t sid = 1000 + i;
            sc.speaks.push_back(SelfSpeak{sid, 0.30 + i * 0.55, make_token(sid, 0, 0.22, 0.22)});
        }
        sc.input = finish(y, 9004ULL, 0.0004);
        sc.duration_s = total_s;
        return sc;
    }

    return sc;
}

}  // namespace scenario
}  // namespace sv
}  // namespace wk
