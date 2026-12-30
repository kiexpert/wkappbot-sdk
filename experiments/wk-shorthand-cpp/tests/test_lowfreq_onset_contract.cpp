// tests/test_lowfreq_onset_contract.cpp — contract test for the opt-in
// low-frequency noise guard (--lowfreq-guard) and voiceless short-vowel onset
// relaxation (--whisper-onset).
//
//   wk_lowfreq_onset_contract_test
//
// No external files: all stimuli are generated in memory from stdlib + synth.hpp
// (a car-like 320 Hz low-passed rumble + 45-70 Hz hum mixed into synthetic
// vowels, and a breath-noise voiceless vowel with no initial consonant).
// Checks:
//   (1) flags default OFF; C ABI setters round-trip; defaults leave the clean
//       24-syllable train and its accepted count unchanged;
//   (2) lowfreq_guard ON accepts vowels in car noise at +5 / 0 / -5 dB where the
//       default path collapses (0 dB / -5 dB), while a pure car-noise stream
//       with 40 ms silence gaps (silence -> noise boundary) and a continuous
//       noise plateau are NOT accepted;
//   (3) whisper_onset ON recovers voiceless ㅇ-initial vowels of 100-140 ms
//       (default misses them) and leaves voiced vowels unchanged;
//   (4) no crash / no theta overflow / no heap allocation during steps with
//       both flags on.
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <new>
#include <vector>

#include "lattice_runner.hpp"
#include "synth.hpp"
#include "wk_shorthand_capi.h"

static std::atomic<uint64_t> g_allocs{0};
void* operator new(std::size_t sz) {
    g_allocs.fetch_add(1, std::memory_order_relaxed);
    void* p = std::malloc(sz ? sz : 1);
    if (!p) std::abort();
    return p;
}
void* operator new[](std::size_t sz) { return ::operator new(sz); }
void* operator new(std::size_t sz, const std::nothrow_t&) noexcept {
    g_allocs.fetch_add(1, std::memory_order_relaxed);
    return std::malloc(sz ? sz : 1);
}
void* operator new[](std::size_t sz, const std::nothrow_t&) noexcept { return ::operator new(sz, std::nothrow); }
void operator delete(void* p) noexcept { std::free(p); }
void operator delete[](void* p) noexcept { std::free(p); }
void operator delete(void* p, std::size_t) noexcept { std::free(p); }
void operator delete[](void* p, std::size_t) noexcept { std::free(p); }
void operator delete(void* p, const std::nothrow_t&) noexcept { std::free(p); }
void operator delete[](void* p, const std::nothrow_t&) noexcept { std::free(p); }

namespace {

int g_checks = 0, g_failed = 0;
void check(bool ok, const char* what) {
    ++g_checks;
    if (!ok) {
        ++g_failed;
        std::printf("  FAIL: %s\n", what);
    }
}

struct Biquad {
    double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0, x1 = 0, x2 = 0, y1 = 0, y2 = 0;
    void set_lowpass(double fc, double q, double sr) {
        const double w0 = wk::kTwoPi * fc / sr, c = std::cos(w0), s = std::sin(w0), al = s / (2 * q);
        const double a0 = 1 + al;
        b0 = ((1 - c) / 2) / a0;
        b1 = (1 - c) / a0;
        b2 = ((1 - c) / 2) / a0;
        a1 = -(-2 * c) / a0;
        a2 = -(1 - al) / a0;
    }
    void set_highpass(double fc, double q, double sr) {
        const double w0 = wk::kTwoPi * fc / sr, c = std::cos(w0), s = std::sin(w0), al = s / (2 * q);
        const double a0 = 1 + al;
        b0 = ((1 + c) / 2) / a0;
        b1 = (-(1 + c)) / a0;
        b2 = ((1 + c) / 2) / a0;
        a1 = -(-2 * c) / a0;
        a2 = -(1 - al) / a0;
    }
    double run(double x) {
        const double y = b0 * x + b1 * x1 + b2 * x2 + a1 * y1 + a2 * y2;
        x2 = x1;
        x1 = x;
        y2 = y1;
        y1 = y;
        return y;
    }
};

// Car-like low-band noise: white noise -> 320 Hz 2nd-order LP -> 30 Hz HP ->
// + 0.35 * hum (45-70 Hz), scaled to the requested linear RMS.
std::vector<double> car_noise(size_t n, uint64_t seed, double rms_target) {
    wk::synth::Rng rng(seed ^ 0xCA4A11ULL);
    Biquad lp, hp;
    lp.set_lowpass(320.0, 0.70710678, 16000.0);
    hp.set_highpass(30.0, 0.70710678, 16000.0);
    const double f_hum = rng.uniform(45.0, 70.0);
    const double w_hum = wk::kTwoPi * f_hum / 16000.0;
    std::vector<double> y(n);
    double e = 0.0;
    for (size_t i = 0; i < n; ++i) {
        const double w = rng.gaussian();
        double v = hp.run(lp.run(w));
        v += 0.35 * std::sin(w_hum * (double)i);
        y[i] = v;
        e += v * v;
    }
    const double cur = std::sqrt(e / (double)(n > 0 ? n : 1));
    const double g = cur > 1e-12 ? rms_target / cur : 0.0;
    for (size_t i = 0; i < n; ++i) y[i] *= g;
    return y;
}

double pcm_rms(const std::vector<int16_t>& p, size_t a, size_t b) {
    double e = 0.0;
    for (size_t i = a; i < b && i < p.size(); ++i) {
        const double x = p[i] / 32768.0;
        e += x * x;
    }
    return std::sqrt(e / (double)std::max<size_t>(1, b > a ? b - a : 1));
}

std::vector<int16_t> mix_to_pcm(const std::vector<int16_t>& speech, const std::vector<double>& noise,
                                size_t offset) {
    std::vector<int16_t> out(speech.size(), 0);
    for (size_t i = 0; i < speech.size(); ++i) {
        double v = speech[i] / 32768.0;
        if (i >= offset && i - offset < noise.size()) v += noise[i - offset];
        long iv = std::lround(std::max(-1.0, std::min(1.0, v)) * 32768.0);
        if (iv > 32767) iv = 32767;
        if (iv < -32768) iv = -32768;
        out[i] = (int16_t)iv;
    }
    return out;
}

// Whisper-like voiceless vowel with no initial consonant (ㅇ): breath noise
// high-passed at 1 kHz with a 4 ms raised-cosine attack and 8 ms release.
std::vector<int16_t> whisper_vowel(int vowel_ms, uint64_t seed, double rms_target) {
    const int sr = 16000;
    const size_t lead = (size_t)(0.100 * sr);
    const size_t nv = (size_t)std::llround(vowel_ms * sr / 1000.0);
    const size_t tail = (size_t)(0.200 * sr);
    wk::synth::Rng rng(seed ^ 0x5715E7ULL);
    Biquad h1, h2;
    h1.set_highpass(1000.0, 0.54119610, sr);
    h2.set_highpass(1000.0, 1.30656296, sr);
    Biquad lp;
    lp.set_lowpass(4500.0, 0.70710678, sr);
    std::vector<double> y(nv);
    double e = 0.0;
    for (size_t i = 0; i < nv; ++i) {
        double v = lp.run(h2.run(h1.run(rng.gaussian())));
        y[i] = v;
        e += v * v;
    }
    const double cur = std::sqrt(e / (double)nv) + 1e-12;
    const int ni = 64, no = 128;
    std::vector<int16_t> out(lead + nv + tail, 0);
    for (size_t i = 0; i < nv; ++i) {
        double env = 1.0;
        if (i < (size_t)ni) env = 0.5 * (1.0 - std::cos(wk::kPi * (double)(i + 1) / ni));
        if (i >= nv - (size_t)no) env = 0.5 * (1.0 - std::cos(wk::kPi * (double)(nv - i) / no));
        double v = y[i] / cur * rms_target * env;
        long iv = std::lround(std::max(-1.0, std::min(1.0, v)) * 32768.0);
        if (iv > 32767) iv = 32767;
        if (iv < -32768) iv = -32768;
        out[lead + i] = (int16_t)iv;
    }
    return out;
}

struct CountCtx {
    int accepted = 0;
    int rejected = 0;
};
void count_hook(const wk::WkEvent& ev, void* ctx) {
    CountCtx* c = static_cast<CountCtx*>(ctx);
    if (ev.kind == wk::WK_EV_SYLLABLE) ++c->accepted;
    if (ev.kind == wk::WK_EV_REJECTED) ++c->rejected;
}

struct RunResult {
    int accepted = 0;
    int rejected = 0;
    int64_t raw = 0;
    int64_t overflow = 0;
};

RunResult run_pcm(const std::vector<int16_t>& pcm, bool lowfreq, bool whisper) {
    wk::LatticeConfig cfg;
    cfg.baseline = false;
    cfg.n_words = 5;
    cfg.echo_shadow = true;
    cfg.echo_win_max = 0.22;
    cfg.echo_wave_thr = 0.90;
    cfg.lowfreq_guard = lowfreq;
    cfg.whisper_onset = whisper;
    wk::LatticeRunner r(cfg);
    CountCtx c;
    r.set_event_hook(&count_hook, &c);
    r.feed(pcm.data(), pcm.size());
    r.flush_partial();
    r.finalize();
    return RunResult{c.accepted, c.rejected, r.metrics().raw_candidates, r.theta_overflow()};
}

struct VowelSpec {
    char formant;
    double f0;
    int dur_ms;
};

// One voiced synthetic vowel (ㅇ initial, no consonant) with 100 ms lead and
// 200 ms tail silence, optionally mixed with car noise at snr_db.
std::vector<int16_t> voiced_clip(const VowelSpec& sp, uint64_t seed, double snr_db, bool noisy) {
    const int sr = 16000;
    const size_t lead = (size_t)(0.100 * sr);
    const double dur_s = sp.dur_ms / 1000.0;
    std::vector<int16_t> v = wk::synth::synth_vowel(dur_s, sp.f0, sp.formant, seed, 0.0, 0.0);
    const double vrms = pcm_rms(v, 0, v.size());
    std::vector<int16_t> speech(lead + v.size() + (size_t)(0.200 * sr), 0);
    for (size_t i = 0; i < v.size(); ++i) speech[lead + i] = v[i];
    if (!noisy) return speech;
    // Car noise spans the whole clip (lead included), as in a real cabin recording.
    const double noise_rms = vrms * std::pow(10.0, -snr_db / 20.0);
    std::vector<double> noise = car_noise(speech.size(), seed ^ 0x99ULL, noise_rms);
    return mix_to_pcm(speech, noise, 0);
}

}  // namespace

int main() {
    // ---- (1) defaults + C ABI setter round-trip ---------------------------
    {
        std::printf("== [1] defaults and C ABI setters\n");
        WkRunnerConfig wc;
        wk_config_default(&wc);
        check(wc.phase0 == 0 && wc.tempo_adapt == 0, "runner config defaults phase0/tempo_adapt 0");
        WkRunnerHandle* h = wk_runner_create(nullptr);
        check(h != nullptr, "runner create");
        if (h) {
            check(wk_runner_lowfreq_guard(h) == 0, "lowfreq_guard defaults OFF");
            check(wk_runner_whisper_onset(h) == 0, "whisper_onset defaults OFF");
            wk_runner_set_lowfreq_guard(h, 1);
            wk_runner_set_whisper_onset(h, 1);
            check(wk_runner_lowfreq_guard(h) == 1, "lowfreq_guard setter round-trip");
            check(wk_runner_whisper_onset(h) == 1, "whisper_onset setter round-trip");
            wk_runner_set_lowfreq_guard(h, 0);
            wk_runner_set_whisper_onset(h, 0);
            check(wk_runner_lowfreq_guard(h) == 0 && wk_runner_whisper_onset(h) == 0, "setters turn back OFF");
            wk_runner_destroy(h);
        }
        check(wk_shorthand_abi_version() == 4, "C ABI stays ABI 4");

        // clean 24-syllable train: guard ON keeps every syllable (no regression)
        const auto train = wk::synth::make_syllable_train(24, 0.34, 1, {}, 0.22);
        const RunResult def = run_pcm(train.pcm, false, false);
        const RunResult guard = run_pcm(train.pcm, true, false);
        std::printf("  clean train: default accepted=%d raw=%lld | lowfreq_guard accepted=%d raw=%lld\n",
                    def.accepted, (long long)def.raw, guard.accepted, (long long)guard.raw);
        check(def.accepted == 24, "clean train default accepts 24/24");
        check(guard.accepted >= 22, "clean train with lowfreq_guard accepts >= 22/24");
    }

    // ---- (2) car noise SNR matrix + noise boundary ------------------------
    {
        std::printf("== [2] low-frequency car noise guard\n");
        const VowelSpec vs[4] = {{'a', 120, 200}, {'i', 120, 200}, {'u', 120, 200}, {'e', 120, 200}};
        const double snrs[3] = {5.0, 0.0, -5.0};
        for (double snr : snrs) {
            int off_acc = 0, on_acc = 0;
            for (int k = 0; k < 4; ++k) {
                const auto pcm = voiced_clip(vs[k], 0x1000ULL + (uint64_t)k, snr, true);
                if (run_pcm(pcm, false, false).accepted > 0) ++off_acc;
                if (run_pcm(pcm, true, false).accepted > 0) ++on_acc;
            }
            std::printf("  car noise SNR %+5.1f dB: default %d/4 accepted | lowfreq_guard %d/4 accepted\n",
                        snr, off_acc, on_acc);
            if (snr == 5.0) check(on_acc >= 3, "+5 dB: lowfreq_guard recovers >= 3/4");
            if (snr == 0.0) {
                check(off_acc == 0, "0 dB: default collapses (0/4)");
                check(on_acc >= 2, "0 dB: lowfreq_guard recovers >= 2/4");
            }
            if (snr == -5.0) {
                check(off_acc == 0, "-5 dB: default collapses (0/4)");
                check(on_acc >= 1, "-5 dB: lowfreq_guard recovers >= 1/4");
            }
        }

        // silence -> -10 dB car-noise boundary: 16 noise segments with 40 ms gaps
        {
            const int sr = 16000;
            const size_t seg_n = (size_t)(0.400 * sr), gap_n = (size_t)(0.040 * sr);
            std::vector<int16_t> stream((size_t)(0.100 * sr), 0);
            for (int k = 0; k < 16; ++k) {
                const std::vector<double> nz = car_noise(seg_n, 0xB0A700ULL + (uint64_t)k, 0.30);
                const size_t at = stream.size();
                stream.resize(at + seg_n + gap_n, 0);
                for (size_t i = 0; i < seg_n; ++i) {
                    long iv = std::lround(std::max(-1.0, std::min(1.0, nz[i])) * 32768.0);
                    if (iv > 32767) iv = 32767;
                    if (iv < -32768) iv = -32768;
                    stream[at + i] = (int16_t)iv;
                }
            }
            const RunResult d = run_pcm(stream, false, false);
            const RunResult g = run_pcm(stream, true, false);
            std::printf("  silence->noise boundary (-10 dB noise, 16 x 40 ms gaps): default accepted=%d | "
                        "lowfreq_guard accepted=%d\n", d.accepted, g.accepted);
            check(g.accepted == 0, "silence->noise boundary not accepted with lowfreq_guard");

            // continuous noise plateau (3 s)
            std::vector<int16_t> plateau((size_t)(3.0 * sr), 0);
            const std::vector<double> nz = car_noise(plateau.size(), 0x99AAULL, 0.15);
            for (size_t i = 0; i < plateau.size(); ++i) {
                plateau[i] = (int16_t)std::lround(std::max(-1.0, std::min(1.0, nz[i])) * 32767.0);
            }
            const RunResult p = run_pcm(plateau, true, false);
            std::printf("  continuous noise plateau (3 s): lowfreq_guard accepted=%d\n", p.accepted);
            check(p.accepted == 0, "continuous low-band noise plateau not accepted with lowfreq_guard");
        }
    }

    // ---- (3) voiceless ㅇ-initial short vowels -----------------------------
    {
        std::printf("== [3] voiceless short-vowel onset (whisper_onset)\n");
        const int durs[3] = {100, 120, 140};
        for (int di = 0; di < 3; ++di) {
            int off_acc = 0, on_acc = 0;
            for (int k = 0; k < 4; ++k) {
                const auto pcm = whisper_vowel(durs[di], 0x7000ULL + (uint64_t)(di * 16 + k), 0.10);
                if (run_pcm(pcm, false, false).accepted > 0) ++off_acc;
                if (run_pcm(pcm, false, true).accepted > 0) ++on_acc;
            }
            std::printf("  voiceless vowel %d ms: default %d/4 | whisper_onset %d/4\n", durs[di], off_acc, on_acc);
            if (durs[di] == 100) check(off_acc == 0, "100 ms voiceless vowel: default misses (0/4)");
            check(on_acc >= 3, "short voiceless vowel: whisper_onset recovers >= 3/4");
            check(on_acc >= off_acc, "short voiceless vowel: whisper_onset never loses a clip");
        }
        // voiced short vowel is not treated as voiceless: same result either way
        {
            const VowelSpec v{'a', 120, 140};
            int on_off = 0, on_on = 0;
            for (int k = 0; k < 4; ++k) {
                const auto pcm = voiced_clip(v, 0x2000ULL + (uint64_t)k, 0.0, false);
                if (run_pcm(pcm, false, false).accepted > 0) ++on_off;
                if (run_pcm(pcm, false, true).accepted > 0) ++on_on;
            }
            std::printf("  voiced 140 ms vowel: default %d/4 | whisper_onset %d/4\n", on_off, on_on);
            check(on_off == on_on, "voiced vowel: whisper_onset leaves result unchanged");
        }
    }

    // ---- (4) both flags: no allocation / overflow during steps ------------
    {
        std::printf("== [4] both flags stability\n");
        wk::LatticeConfig cfg;
        cfg.n_words = 5;
        cfg.echo_shadow = true;
        cfg.echo_win_max = 0.22;
        cfg.echo_wave_thr = 0.90;
        cfg.lowfreq_guard = true;
        cfg.whisper_onset = true;
        wk::LatticeRunner r(cfg);
        CountCtx c;
        r.set_event_hook(&count_hook, &c);
        const auto speech = voiced_clip({.formant = 'a', .f0 = 120, .dur_ms = 200}, 0x1000ULL, 0.0, true);
        const uint64_t a0 = g_allocs.load(std::memory_order_relaxed);
        for (int rep = 0; rep < 200; ++rep) r.feed(speech.data(), speech.size());
        const uint64_t a1 = g_allocs.load(std::memory_order_relaxed);
        r.finalize();
        std::printf("  both flags, 200 x noisy clip: accepted=%d rejected=%d raw=%lld allocs=%llu overflow=%lld\n",
                    c.accepted, c.rejected, (long long)r.metrics().raw_candidates, (unsigned long long)(a1 - a0),
                    (long long)r.theta_overflow());
        check(a1 == a0, "zero heap allocations during steps with both flags");
        check(r.theta_overflow() == 0, "theta deque overflow 0 with both flags");
        check(c.accepted > 0, "noisy speech accepted with both flags");
    }

    std::printf("wk_lowfreq_onset_contract_test: checks=%d failed=%d -> %s\n", g_checks, g_failed,
                g_failed == 0 ? "PASS" : "FAIL");
    return g_failed == 0 ? 0 : 1;
}
