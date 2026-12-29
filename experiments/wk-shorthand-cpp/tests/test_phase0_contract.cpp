// tests/test_phase0_contract.cpp — contract test for the Syllable T-zero
// (phase-0) onset analysis: event-triggered onset FFT + mixed guard band +
// zero-point phase alignment.
//
//   wk_phase0_contract_test [--out FILE] [--seconds N]
//
// No external files (the stimuli come from synth.hpp). Checks:
//   (1) pure synthetic impulse / onset click: IPC high, mixed_guard low,
//       aligned_residual low, t0_ms == the impulse sample time;
//   (2) impulse + delayed reflection / background sine / noise: mixed_guard
//       and the aligned residual rise;
//   (3) shift invariance (Syllable T-zero alignment): the same impulse moved
//       by +1 ms / +2 ms gives the same phi_aligned[k] = wrap(phi[k]+2*pi*k*t0/N)
//       across the band (t0 moves by exactly the shift);
//   (4) C ABI + pipe: --phase0 appends t0_ms, ipc, mixed_guard, aligned_residual,
//       and onset_fft_count == emitted syllables exactly; default OFF rows are
//       the exact eight-key schema v1 and byte-identical base values;
//   (5) 3,600 s continuous stream: 0 crashes, 0 heap allocations during steps,
//       0 theta overflow, onset_fft_count == accepted, us / onset measured.
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <new>
#include <string>
#include <vector>

// Allocation counters (same pattern as bench.cpp): count every operator new so
// the 3,600 s step loop can prove zero heap allocations.
static std::atomic<uint64_t> g_allocs{0};
static std::atomic<uint64_t> g_alloc_bytes{0};

void* operator new(std::size_t sz) {
    g_allocs.fetch_add(1, std::memory_order_relaxed);
    g_alloc_bytes.fetch_add(sz, std::memory_order_relaxed);
    void* p = std::malloc(sz ? sz : 1);
    if (!p) std::abort();
    return p;
}
void* operator new[](std::size_t sz) { return ::operator new(sz); }
void* operator new(std::size_t sz, const std::nothrow_t&) noexcept {
    g_allocs.fetch_add(1, std::memory_order_relaxed);
    g_alloc_bytes.fetch_add(sz, std::memory_order_relaxed);
    return std::malloc(sz ? sz : 1);
}
void* operator new[](std::size_t sz, const std::nothrow_t&) noexcept { return ::operator new(sz, std::nothrow); }
void operator delete(void* p) noexcept { std::free(p); }
void operator delete[](void* p) noexcept { std::free(p); }
void operator delete(void* p, std::size_t) noexcept { std::free(p); }
void operator delete[](void* p, std::size_t) noexcept { std::free(p); }
void operator delete(void* p, const std::nothrow_t&) noexcept { std::free(p); }
void operator delete[](void* p, const std::nothrow_t&) noexcept { std::free(p); }

#include "lattice_runner.hpp"
#include "synth.hpp"
#include "wk_shorthand_capi.h"
#include "wk_shorthand_pipe.h"

namespace {

int g_checks = 0;
int g_failed = 0;

void check(bool ok, const char* what) {
    ++g_checks;
    if (!ok) {
        ++g_failed;
        std::printf("  FAIL: %s\n", what);
    }
}

// ---------- tiny flat-JSON row parser (scalar values only) -------------------
struct Row {
    std::vector<std::string> keys;
    std::vector<std::string> vals;
    bool ok = false;
    std::string raw;
};

Row parse_row(const std::string& line) {
    Row r;
    r.raw = line;
    const size_t n = line.size();
    if (n < 2 || line[0] != '{') return r;
    size_t i = 1;
    bool first = true;
    while (i < n && line[i] != '}') {
        if (!first) {
            if (line[i] != ',') return r;
            ++i;
        }
        first = false;
        if (i >= n || line[i] != '"') return r;
        const size_t kend = line.find('"', i + 1);
        if (kend == std::string::npos) return r;
        const std::string key = line.substr(i + 1, kend - i - 1);
        i = kend + 1;
        if (i >= n || line[i] != ':') return r;
        ++i;
        std::string val;
        if (i < n && line[i] == '"') {
            const size_t vend = line.find('"', i + 1);
            if (vend == std::string::npos) return r;
            val = line.substr(i, vend - i + 1);
            i = vend + 1;
        } else {
            const size_t start = i;
            while (i < n && line[i] != ',' && line[i] != '}') {
                if (line[i] == '{' || line[i] == '[') return r;
                ++i;
            }
            val = line.substr(start, i - start);
        }
        r.keys.push_back(key);
        r.vals.push_back(val);
    }
    r.ok = i + 2 == n && line[i] == '}' && line[n - 1] == '\n';
    return r;
}

std::string val_of(const Row& r, const char* key) {
    for (size_t k = 0; k < r.keys.size(); ++k) {
        if (r.keys[k] == key) return r.vals[k];
    }
    return "<missing>";
}

bool is_number(const std::string& s, double* out = nullptr) {
    if (s.empty()) return false;
    char* end = nullptr;
    const double v = std::strtod(s.c_str(), &end);
    if (!end || *end != '\0' || !std::isfinite(v)) return false;
    if (out) *out = v;
    return true;
}

const char* kBaseKeys[8] = {"seq", "ts_ms", "source", "kind", "track_id",
                            "echo_suppressed", "tempo_delta", "status"};
const char* kPhase0Keys[4] = {"t0_ms", "ipc", "mixed_guard", "aligned_residual"};

// ---------- synthetic 512-sample test windows --------------------------------
constexpr int kN = 512;

std::vector<int16_t> zero_window() { return std::vector<int16_t>((size_t)kN, 0); }

std::vector<int16_t> impulse_window(int d, double amp = 0.8) {
    std::vector<int16_t> w = zero_window();
    if (d >= 0 && d < kN) w[(size_t)d] = (int16_t)std::lround(amp * 32768.0);
    return w;
}

// A short broadband onset click: one cycle of a 2 kHz sine (8 samples).
std::vector<int16_t> onset_click_window(int d, double amp = 0.6) {
    std::vector<int16_t> w = zero_window();
    for (int n = 0; n < 8; ++n) {
        const double v = amp * std::sin(wk::kTwoPi * (double)n / 8.0);
        if (d + n < kN) w[(size_t)(d + n)] = (int16_t)std::lround(v * 32768.0);
    }
    return w;
}

double wrap_rad(double x) { return wk::wrap_pi(x); }

// ---------- stress run (3,600 s loop, same stimulus as bench stress) ---------
struct StressOut {
    double seconds = 0.0;
    double elapsed_s = 0.0;
    double elapsed_off_s = 0.0;
    double elapsed_on_s = 0.0;
    double us_per_onset = 0.0;      // extra compute / onset (phase0 on minus off)
    double us_per_onset_total = 0.0;
    double x_realtime = 0.0;
    int64_t hops = 0;
    int64_t hops_processed = 0;
    int64_t accepted = 0;
    int64_t onset_fft_count = 0;
    int64_t theta_overflow = 0;
    int64_t raw_candidates = 0;
    int64_t echo_suppressed = 0;
    uint64_t allocs_during_steps = 0;
    double ipc_mean = 0.0;
    double mixed_guard_mean = 0.0;
    double aligned_residual_mean = 0.0;
    double t0_ms_mean = 0.0;
    bool ok = false;
};

struct Phase0Agg {
    int64_t n = 0;
    double sum_ipc = 0.0;
    double sum_mg = 0.0;
    double sum_res = 0.0;
    double sum_t0 = 0.0;
};

void phase0_agg_hook(const wk::WkEvent& ev, void* ctx) {
    if (ev.kind != wk::WK_EV_SYLLABLE) return;
    Phase0Agg* a = static_cast<Phase0Agg*>(ctx);
    ++a->n;
    a->sum_ipc += ev.ipc;
    a->sum_mg += ev.mixed_guard;
    a->sum_res += ev.aligned_residual;
    a->sum_t0 += ev.t0_ms;
}

StressOut run_stress_3600(double seconds) {
    using Clock = std::chrono::steady_clock;
    StressOut out;
    out.seconds = seconds;
    const auto loop = wk::synth::make_syllable_train(5, 0.34, 5, {{140.0, 0.55}}, 0.24);
    const size_t loop_hops = loop.pcm.size() / (size_t)wk::kHop;
    const size_t total_hops = (size_t)std::llround(seconds * 100.0);
    out.hops = (int64_t)total_hops;

    wk::LatticeConfig cfg;
    cfg.baseline = false;
    cfg.n_words = 5;
    cfg.echo_shadow = true;
    cfg.echo_win_max = 0.22;
    cfg.echo_wave_thr = 0.90;

    // phase0 off (reference time)
    {
        wk::LatticeConfig off = cfg;
        off.phase0 = false;
        wk::LatticeRunner r(off);
        const uint64_t a0 = g_allocs.load(std::memory_order_relaxed);
        const auto t0 = Clock::now();
        for (size_t h = 0; h < total_hops; ++h) {
            const size_t lh = h % loop_hops;
            r.step(loop.pcm.data(), lh * (size_t)wk::kHop);
        }
        const auto t1 = Clock::now();
        const uint64_t a1 = g_allocs.load(std::memory_order_relaxed);
        r.finalize();
        out.elapsed_off_s = std::chrono::duration<double>(t1 - t0).count();
        out.allocs_during_steps += (a1 - a0);
        if (r.hop_index() + 1 != (int64_t)total_hops) out.ok = false;
        if (r.theta_overflow() != 0) out.ok = false;
    }

    // phase0 on (default experiment metrics)
    {
        wk::LatticeConfig on = cfg;
        on.phase0 = true;
        wk::LatticeRunner r(on);
        Phase0Agg agg;
        r.set_event_hook(&phase0_agg_hook, &agg);
        const uint64_t a0 = g_allocs.load(std::memory_order_relaxed);
        const auto t0 = Clock::now();
        for (size_t h = 0; h < total_hops; ++h) {
            const size_t lh = h % loop_hops;
            r.step(loop.pcm.data(), lh * (size_t)wk::kHop);
        }
        const auto t1 = Clock::now();
        const uint64_t a1 = g_allocs.load(std::memory_order_relaxed);
        r.finalize();
        const auto& m = r.metrics();
        out.elapsed_on_s = std::chrono::duration<double>(t1 - t0).count();
        out.elapsed_s = out.elapsed_on_s;
        out.allocs_during_steps += (a1 - a0);
        out.hops_processed = r.hop_index() + 1;
        out.accepted = m.accepted;
        out.onset_fft_count = m.onset_fft_count;
        out.theta_overflow = r.theta_overflow();
        out.raw_candidates = m.raw_candidates;
        out.echo_suppressed = m.echo_suppressed;
        if (agg.n > 0) {
            out.ipc_mean = agg.sum_ipc / (double)agg.n;
            out.mixed_guard_mean = agg.sum_mg / (double)agg.n;
            out.aligned_residual_mean = agg.sum_res / (double)agg.n;
            out.t0_ms_mean = agg.sum_t0 / (double)agg.n;
        }
        if (out.elapsed_s > 0.0) out.x_realtime = seconds / out.elapsed_s;
        if (out.onset_fft_count > 0) {
            out.us_per_onset = (out.elapsed_on_s - out.elapsed_off_s) * 1e6 / (double)out.onset_fft_count;
            out.us_per_onset_total = out.elapsed_on_s * 1e6 / (double)out.onset_fft_count;
        }
        out.ok = out.hops_processed == (int64_t)total_hops && out.theta_overflow == 0 &&
                 out.allocs_during_steps == 0 && out.onset_fft_count == out.accepted && out.accepted > 0;
    }
    return out;
}

// ---------- runner + pipe replay (C ABI) -------------------------------------
struct Replay {
    std::vector<std::string> rows;
    WkRunnerStats stats{};
    int64_t hops = 0;
};

void sink_collect(const char* line, size_t len, void* user) {
    static_cast<std::vector<std::string>*>(user)->emplace_back(line, len);
}

Replay replay(const std::vector<int16_t>& pcm, bool phase0_runner, bool phase0_pipe, bool fingerprints) {
    Replay out;
    WkRunnerConfig rc;
    wk_config_default(&rc);
    rc.mode_baseline = 0;
    rc.n_words = 5;
    rc.echo_shadow = 1;
    rc.collect_events = 1;
    rc.phase0 = phase0_runner ? 1 : 0;
    WkRunnerHandle* h = wk_runner_create(&rc);
    WkPipeConfig pc;
    wk_pipe_config_default(&pc);
    wk_runner_enable_pipe(h, &pc, &sink_collect, &out.rows);
    if (fingerprints) wk_runner_set_pipe_fingerprints(h, 1);
    if (phase0_pipe) wk_runner_set_pipe_phase0(h, 1);
    size_t off = 0;
    while (off < pcm.size()) {
        const size_t n = (pcm.size() - off < 4096) ? (pcm.size() - off) : 4096;
        out.hops += (int64_t)wk_runner_feed(h, pcm.data() + off, n);
        off += n;
    }
    wk_runner_flush_partial(h);
    wk_runner_finish_pipe(h);
    wk_runner_get_stats(h, &out.stats);
    wk_runner_destroy(h);
    return out;
}

// JSON number for the --out report.
std::string jnum(double x) {
    if (!std::isfinite(x)) return "null";
    char b[64];
    std::snprintf(b, sizeof(b), "%.9g", x);
    return std::string(b);
}

}  // namespace

int main(int argc, char** argv) {
    std::string out_path;
    double stress_seconds = 3600.0;
    for (int i = 1; i < argc; ++i) {
        const std::string a = argv[i];
        if (a == "--out" && i + 1 < argc) {
            out_path = argv[++i];
        } else if (a == "--seconds" && i + 1 < argc) {
            stress_seconds = std::atof(argv[++i]);
        } else {
            std::fprintf(stderr, "usage: wk_phase0_contract_test [--out FILE] [--seconds N]\n");
            return 2;
        }
    }

    const double t0ms_base = 1000.0 / 16.0;  // window_start_sample = 1000 samples
    (void)t0ms_base;
    wk::Phase0Analyzer an;

    // =====================================================================
    // (1) pure synthetic impulse / onset click: IPC high, mixed_guard low
    // =====================================================================
    std::printf("== [1] pure synthetic impulse / onset click\n");
    double ipc_clean = 0.0, mg_clean = 1.0, res_clean = 1.0;
    for (int d : {100, 255, 300, 400}) {
        const std::vector<int16_t> w = impulse_window(d);
        const wk::Phase0Result r = an.analyze(w.data(), 1000);
        check(r.valid, "impulse: t0 estimate exists");
        check(r.ipc >= 0.99, "impulse: IPC >= 0.99");
        check(r.mixed_guard <= 0.01, "impulse: mixed_guard <= 0.01");
        check(r.aligned_residual <= 0.01, "impulse: aligned_residual <= 0.01 rad");
        check(std::fabs(r.t0_ms - (1000.0 + (double)d) / 16.0) <= 0.02,
              "impulse: t0_ms equals the impulse sample time");
        if (d == 255) {
            ipc_clean = r.ipc;
            mg_clean = r.mixed_guard;
            res_clean = r.aligned_residual;
        }
        std::printf("  impulse d=%d: valid=%d t0_ms=%.3f ipc=%.3f mixed_guard=%.3f aligned_residual=%.3f\n", d,
                    r.valid ? 1 : 0, r.t0_ms, r.ipc, r.mixed_guard, r.aligned_residual);
    }
    {
        // The aligned phases of an ideal impulse collapse onto one common phase
        // offset phi0 over every high-energy bin: phi_aligned[k] == phi0.
        const std::vector<int16_t> w = impulse_window(255);
        const wk::Phase0Result r = an.analyze(w.data(), 1000);
        double max_dev = 0.0;
        const double mx = an.max_mag();
        for (int k = 2; k < 250; ++k) {
            if (an.bin_mag(k) < 0.08 * mx) continue;
            const double dev = std::fabs(wrap_rad(an.aligned_phase(k) - an.phi0()));
            if (dev > max_dev) max_dev = dev;
        }
        check(r.valid && max_dev <= 1e-9, "impulse: phi_aligned[k] collapses to phi0 over the band");
        std::printf("  impulse aligned phase max |wrap(phi_aligned - phi0)| = %.3e rad\n", max_dev);
    }
    {
        const std::vector<int16_t> w = onset_click_window(256);
        const wk::Phase0Result r = an.analyze(w.data(), 0);
        check(r.valid, "onset click: t0 estimate exists");
        check(r.ipc >= 0.99, "onset click: IPC >= 0.99");
        check(r.mixed_guard <= 0.05, "onset click: mixed_guard <= 0.05");
        check(r.aligned_residual <= 0.1, "onset click: aligned_residual <= 0.1 rad");
        check(std::fabs(r.t0_ms - (256.0 + 4.0) / 16.0) <= 0.15, "onset click: t0_ms at the burst centroid");
        std::printf("  onset click d=256: valid=%d t0_ms=%.3f ipc=%.3f mixed_guard=%.3f aligned_residual=%.3f\n",
                    r.valid ? 1 : 0, r.t0_ms, r.ipc, r.mixed_guard, r.aligned_residual);
    }
    {
        // Silence and a single pure tone give no coherent t0 estimate.
        const std::vector<int16_t> z = zero_window();
        const wk::Phase0Result rz = an.analyze(z.data(), 0);
        check(!rz.valid && rz.ipc == 0.0 && rz.mixed_guard == 1.0 && rz.aligned_residual == wk::kPi,
              "silence: no estimate (invalid, ipc 0, mixed_guard 1, residual pi)");
        std::vector<int16_t> tone = zero_window();
        for (int i = 0; i < kN; ++i) {
            tone[(size_t)i] = (int16_t)std::lround(0.4 * 32768.0 * std::sin(wk::kTwoPi * 440.0 * i / 16000.0));
        }
        const wk::Phase0Result rt = an.analyze(tone.data(), 0);
        check(!rt.valid && rt.ipc == 0.0 && rt.mixed_guard == 1.0,
              "single pure tone: no coherent origin (invalid, ipc 0, mixed_guard 1)");
    }

    // =====================================================================
    // (2) impulse + delayed reflection / background sine / noise: mixed_guard rises
    // =====================================================================
    std::printf("== [2] mixed guard band (reflection / background sine / noise)\n");
    double mg_refl = 0.0, res_refl = 0.0, ipc_refl = 0.0;
    {
        std::vector<int16_t> w = impulse_window(256);
        w[256 + 80] = (int16_t)std::lround(0.6 * 0.8 * 32768.0);  // +5 ms reflection, 0.6 amplitude
        const wk::Phase0Result r = an.analyze(w.data(), 0);
        mg_refl = r.mixed_guard;
        res_refl = r.aligned_residual;
        ipc_refl = r.ipc;
        check(r.valid, "reflection: estimate exists");
        check(r.mixed_guard > 0.30, "impulse + 5 ms reflection: mixed_guard > 0.30");
        check(r.mixed_guard > mg_clean + 0.25, "reflection raises mixed_guard over the clean impulse");
        check(r.aligned_residual > 0.30, "reflection: aligned_residual rises");
        check(r.ipc < ipc_clean - 0.05, "reflection: IPC drops below the clean impulse");
        std::printf("  impulse + 5 ms reflection (0.6): ipc=%.3f mixed_guard=%.3f aligned_residual=%.3f\n", r.ipc,
                    r.mixed_guard, r.aligned_residual);
    }
    double mg_sine = 0.0, res_sine = 0.0;
    {
        std::vector<int16_t> w = impulse_window(256);
        for (int i = 0; i < kN; ++i) {
            const double s = 0.06 * 32768.0 * std::sin(wk::kTwoPi * 440.0 * i / 16000.0);
            w[(size_t)i] = (int16_t)std::lround((double)w[(size_t)i] + s);
        }
        const wk::Phase0Result r = an.analyze(w.data(), 0);
        mg_sine = r.mixed_guard;
        res_sine = r.aligned_residual;
        check(r.valid, "background sine: estimate exists");
        check(r.mixed_guard > 0.25, "impulse + 440 Hz background sine: mixed_guard > 0.25");
        check(r.mixed_guard > mg_clean + 0.20, "background sine raises mixed_guard");
        check(r.aligned_residual > 0.20, "background sine: aligned_residual rises");
        std::printf("  impulse + 440 Hz sine (0.06): ipc=%.3f mixed_guard=%.3f aligned_residual=%.3f\n", r.ipc,
                    r.mixed_guard, r.aligned_residual);
    }
    double mg_noise = 0.0, ipc_noise = 0.0, res_noise = 0.0;
    {
        // Deterministic white noise (xorshift64*) at 0.2 RMS.
        std::vector<int16_t> w = zero_window();
        uint64_t s = 0x9E3779B97F4A7C15ULL;
        for (int i = 0; i < kN; ++i) {
            s ^= s >> 12;
            s ^= s << 25;
            s ^= s >> 27;
            const uint64_t u = s * 2685821657736338717ULL;
            const double g = ((double)(u >> 11) / 9007199254740992.0) * 2.0 - 1.0;  // uniform -1..1
            w[(size_t)i] = (int16_t)std::lround(g * 0.35 * 32768.0);
        }
        const wk::Phase0Result r = an.analyze(w.data(), 0);
        mg_noise = r.mixed_guard;
        ipc_noise = r.ipc;
        res_noise = r.aligned_residual;
        check(!r.valid || r.ipc < 0.5, "white noise: IPC stays low");
        check(!r.valid || r.mixed_guard > 0.5, "white noise: mixed_guard high");
        check(r.valid == false || (res_noise > 0.5 && mg_noise > 0.5), "white noise: scattered residual");
        std::printf("  white noise: valid=%d ipc=%.3f mixed_guard=%.3f aligned_residual=%.3f\n", r.valid ? 1 : 0,
                    r.ipc, r.mixed_guard, r.aligned_residual);
    }

    // =====================================================================
    // (3) Syllable T-zero alignment: the same impulse shifted by +1 ms / +2 ms
    //     converges to the same origin after t0 alignment
    // =====================================================================
    std::printf("== [3] Syllable T-zero shift invariance (phi_aligned = wrap(phi + 2*pi*k*t0/N))\n");
    double shift_max_diff = 0.0;   // worst aligned-phase difference over shifts
    double shift_t0_err = 0.0;     // worst t0 shift error (ms)
    double raw_diff_1ms = 0.0;     // raw phases do differ before alignment
    {
        const int d0 = 200;
        const int64_t W0 = 0;
        const std::vector<int16_t> w0 = impulse_window(d0);
        const wk::Phase0Result r0 = an.analyze(w0.data(), W0);
        check(r0.valid, "shift test: base impulse estimate exists");
        const double base_t0 = r0.t0_ms;
        const double base_res = r0.aligned_residual;
        const double base_ipc = r0.ipc;
        std::vector<double> base_phi((size_t)wk::Phase0Analyzer::kBins, 0.0);
        for (int k = 0; k < wk::Phase0Analyzer::kBins; ++k) base_phi[(size_t)k] = an.aligned_phase(k);

        for (int dt : {16, 32}) {  // +1 ms and +2 ms at 16 kHz
            const std::vector<int16_t> w1 = impulse_window(d0 + dt);
            const wk::Phase0Result r1 = an.analyze(w1.data(), W0);
            check(r1.valid, "shift test: shifted impulse estimate exists");
            const double expected = (double)dt / 16.0;
            const double t0_err = std::fabs((r1.t0_ms - base_t0) - expected);
            if (t0_err > shift_t0_err) shift_t0_err = t0_err;
            check(t0_err <= 1e-3, "shift: t0_ms moves by exactly the time shift");
            // phi_aligned[k] across the band must be identical to the base window.
            double max_diff = 0.0;
            for (int k = 2; k < 250; ++k) {
                if (an.bin_mag(k) < 0.08 * an.max_mag()) continue;
                const double dph = std::fabs(wrap_rad(an.aligned_phase(k) - base_phi[(size_t)k]));
                if (dph > max_diff) max_diff = dph;
            }
            if (max_diff > shift_max_diff) shift_max_diff = max_diff;
            check(max_diff <= 1e-6, "shift: phi_aligned[k] converges to the same origin across the band");
            check(std::fabs(r1.aligned_residual - base_res) <= 1e-6, "shift: aligned_residual identical");
            check(std::fabs(r1.ipc - base_ipc) <= 1e-6, "shift: IPC identical");
            if (dt == 16) {
                // raw phase at a high bin differs before alignment: -2*pi*k*dt/N
                const double raw_expected = wrap_rad(-wk::kTwoPi * 100.0 * (double)dt / (double)kN);
                raw_diff_1ms = std::fabs(raw_expected);
            }
            std::printf("  shift +%d samples (%+.0f ms): dt0=%.6f ms (err %.2e) max|d phi_aligned|=%.3e rad "
                        "aligned_residual=%.3f\n",
                        dt, expected, r1.t0_ms - base_t0, t0_err, max_diff, r1.aligned_residual);
        }
        check(raw_diff_1ms > 0.1, "shift: raw phases differ by 2*pi*k*dt/N before alignment");
    }

    // =====================================================================
    // (4) C ABI + pipe: onset_fft_count == emitted syllables, --phase0 keys
    // =====================================================================
    std::printf("== [4] C ABI + pipe: onset_fft_count == emitted syllables\n");
    const auto clean = wk::synth::make_syllable_train(24, 0.34, 1, {}, 0.22);
    const auto echo = wk::synth::make_syllable_train(24, 0.34, 1, {{140.0, 0.55}}, 0.22);

    int64_t run_clean_fft = 0, run_clean_syl = 0, run_clean_hops = 0;
    {
        const Replay off_rep = replay(clean.pcm, false, false, false);
        const Replay on_rep = replay(clean.pcm, true, true, false);
        check(off_rep.stats.onset_fft_count == 0, "default OFF: onset_fft_count == 0");
        check(on_rep.stats.accepted == 24, "train_clean: 24 accepted syllables");
        check(on_rep.stats.onset_fft_count == on_rep.stats.accepted,
              "train_clean: onset_fft_count == accepted syllables");
        check(on_rep.rows.size() == off_rep.rows.size(), "phase0 keeps the same row count");
        size_t active = 0, viol = 0;
        for (size_t i = 0; i < on_rep.rows.size(); ++i) {
            const Row r = parse_row(on_rep.rows[i]);
            const Row b = parse_row(off_rep.rows[i]);
            bool ok = r.ok && r.keys.size() == 12;
            for (int k = 0; ok && k < 8; ++k) ok = r.keys[(size_t)k] == kBaseKeys[k];
            for (int k = 0; ok && k < 4; ++k) ok = r.keys[8 + (size_t)k] == kPhase0Keys[k];
            // the 8 base key values are byte-identical to the default OFF run
            for (int k = 0; ok && k < 8; ++k) {
                if (val_of(r, kBaseKeys[k]) != val_of(b, kBaseKeys[k])) ok = false;
            }
            double t0 = 0, ipc = 0, mg = 0, res = 0;
            const bool is_active = val_of(r, "kind") == "\"syllable\"" && val_of(r, "status") == "\"active\"";
            if (is_active) {
                ++active;
                if (!(is_number(val_of(r, "t0_ms"), &t0) && t0 >= 0.0)) ok = false;
                if (!(is_number(val_of(r, "ipc"), &ipc) && ipc >= 0.0 && ipc <= 1.0)) ok = false;
                if (!(is_number(val_of(r, "mixed_guard"), &mg) && mg >= 0.0 && mg <= 1.0)) ok = false;
                if (!(is_number(val_of(r, "aligned_residual"), &res) && res >= 0.0 && res <= 3.142)) ok = false;
            } else {
                if (val_of(r, "t0_ms") != "0.0" || val_of(r, "ipc") != "0.000" ||
                    val_of(r, "mixed_guard") != "0.000" || val_of(r, "aligned_residual") != "0.000")
                    ok = false;
            }
            if (!ok) ++viol;
        }
        check(viol == 0, "train_clean: every phase0 row is 8 base + 4 phase0 scalar keys in range");
        check((int64_t)active == on_rep.stats.onset_fft_count,
              "train_clean: active syllable rows == onset_fft_count");
        run_clean_fft = on_rep.stats.onset_fft_count;
        run_clean_syl = (int64_t)active;
        run_clean_hops = on_rep.hops;
        std::printf("  train_clean: hops=%lld onset_fft_count=%lld active_syllable_rows=%zu ratio=%.3f\n",
                    (long long)on_rep.hops, (long long)run_clean_fft, active, (double)run_clean_fft / (double)active);
    }
    {
        // Echo stimulus: echoes and rejected candidates do NOT trigger an onset FFT.
        const Replay off_rep = replay(echo.pcm, false, false, false);
        const Replay on_rep = replay(echo.pcm, true, true, false);
        check(on_rep.stats.echo_suppressed > 0, "train_tau140: echoes are suppressed");
        check(on_rep.stats.onset_fft_count == on_rep.stats.accepted,
              "train_tau140: onset_fft_count == accepted syllables (not raw, not echoes)");
        size_t active = 0, echo_rows = 0, viol = 0;
        for (size_t i = 0; i < on_rep.rows.size(); ++i) {
            const Row r = parse_row(on_rep.rows[i]);
            const Row b = parse_row(off_rep.rows[i]);
            if (!r.ok) { ++viol; continue; }
            for (int k = 0; k < 8; ++k) {
                if (val_of(r, kBaseKeys[k]) != val_of(b, kBaseKeys[k])) ++viol;
            }
            const bool is_active = val_of(r, "kind") == "\"syllable\"" && val_of(r, "status") == "\"active\"";
            if (is_active) ++active;
            if (val_of(r, "kind") == "\"echo_suppressed\"") {
                ++echo_rows;
                if (val_of(r, "t0_ms") != "0.0" || val_of(r, "ipc") != "0.000" ||
                    val_of(r, "mixed_guard") != "0.000" || val_of(r, "aligned_residual") != "0.000")
                    ++viol;
            }
        }
        check(viol == 0, "train_tau140: phase0 rows keep base values; echo rows carry zero phase0 scalars");
        check((int64_t)active == on_rep.stats.accepted && echo_rows == (size_t)on_rep.stats.echo_suppressed,
              "train_tau140: active rows == accepted and echo rows == echo_suppressed");
        std::printf("  train_tau140: accepted=%lld onset_fft_count=%lld echo_rows=%zu ratio=%.3f\n",
                    (long long)on_rep.stats.accepted, (long long)on_rep.stats.onset_fft_count, echo_rows,
                    (double)on_rep.stats.onset_fft_count / (double)std::max<int64_t>(1, on_rep.stats.accepted));
    }
    {
        // --fingerprints combination: 8 base + 12 fp + 4 phase0 keys.
        const Replay fp = replay(clean.pcm, true, true, true);
        bool keys_ok = true;
        for (const std::string& line : fp.rows) {
            const Row r = parse_row(line);
            if (!r.ok || r.keys.size() != 24) { keys_ok = false; break; }
        }
        check(keys_ok, "phase0 + fingerprints: rows carry 8 base + 12 fp + 4 phase0 keys");
        check(fp.stats.onset_fft_count == fp.stats.accepted, "phase0 + fingerprints: onset_fft_count == accepted");
    }
    {
        // reset(): a new stream restarts the onset FFT counter.
        WkRunnerConfig rc;
        wk_config_default(&rc);
        rc.n_words = 5;
        rc.echo_shadow = 1;
        rc.phase0 = 1;
        WkRunnerHandle* h = wk_runner_create(&rc);
        size_t off = 0;
        while (off < clean.pcm.size()) {
            const size_t n = (clean.pcm.size() - off < 4096) ? (clean.pcm.size() - off) : 4096;
            wk_runner_feed(h, clean.pcm.data() + off, n);
            off += n;
        }
        WkRunnerStats s1{};
        wk_runner_get_stats(h, &s1);
        wk_runner_reset(h, nullptr);
        size_t off2 = 0;
        while (off2 + 4096 <= clean.pcm.size()) {
            wk_runner_feed(h, clean.pcm.data() + off2, 4096);
            off2 += 4096;
        }
        WkRunnerStats s2{};
        wk_runner_get_stats(h, &s2);
        wk_runner_destroy(h);
        check(s1.onset_fft_count == s1.accepted && s2.onset_fft_count == s2.accepted,
              "reset: onset_fft_count restarts with the new stream and matches accepted");
        std::printf("  reset: before accepted=%lld onset_fft=%lld; after accepted=%lld onset_fft=%lld\n",
                    (long long)s1.accepted, (long long)s1.onset_fft_count, (long long)s2.accepted,
                    (long long)s2.onset_fft_count);
    }

    // =====================================================================
    // (5) 3,600 s stress: crash 0, heap alloc 0, us / onset
    // =====================================================================
    std::printf("== [5] 3,600 s stress (phase0 default experiment metrics)\n");
    const StressOut st = run_stress_3600(stress_seconds);
    check(st.hops_processed == st.hops, "stress: every hop processed (crash 0)");
    check(st.theta_overflow == 0, "stress: theta deque overflow 0");
    check(st.allocs_during_steps == 0, "stress: zero heap allocations during steps");
    check(st.onset_fft_count == st.accepted, "stress: onset_fft_count == accepted syllables");
    check(st.accepted > 0, "stress: syllables accepted");
    // Judge the total cost per onset: on-minus-off is a difference of two timings, noise can make it negative (printed only).
    check(st.us_per_onset_total > 0.0 && st.us_per_onset_total < 5000.0, "stress: total us/onset is a sane positive number");
    std::printf("  stress %.0fs: hops=%lld accepted=%lld onset_fft=%lld allocs=%llu overflow=%lld "
                "elapsed_on=%.3fs (%.0fx realtime) elapsed_off=%.3fs us/onset=%.1f (total %.1f)\n",
                st.seconds, (long long)st.hops_processed, (long long)st.accepted, (long long)st.onset_fft_count,
                (unsigned long long)st.allocs_during_steps, (long long)st.theta_overflow, st.elapsed_on_s,
                st.x_realtime, st.elapsed_off_s, st.us_per_onset, st.us_per_onset_total);
    std::printf("  stress metrics: ipc_mean=%.3f mixed_guard_mean=%.3f aligned_residual_mean=%.3f t0_ms_mean=%.1f\n",
                st.ipc_mean, st.mixed_guard_mean, st.aligned_residual_mean, st.t0_ms_mean);

    if (!out_path.empty()) {
        std::string j = "{";
        j += "\"schema\":\"wk-phase0-contract-v1\"";
        j += ",\"abi_version\":" + std::to_string((int)wk_shorthand_abi_version());
        j += ",\"unit\":{";
        j += "\"impulse\":{\"ipc\":" + jnum(ipc_clean) + ",\"mixed_guard\":" + jnum(mg_clean) +
             ",\"aligned_residual\":" + jnum(res_clean) + "}";
        j += ",\"reflection\":{\"ipc\":" + jnum(ipc_refl) + ",\"mixed_guard\":" + jnum(mg_refl) +
             ",\"aligned_residual\":" + jnum(res_refl) + "}";
        j += ",\"sine\":{\"mixed_guard\":" + jnum(mg_sine) + ",\"aligned_residual\":" + jnum(res_sine) + "}";
        j += ",\"noise\":{\"ipc\":" + jnum(ipc_noise) + ",\"mixed_guard\":" + jnum(mg_noise) +
             ",\"aligned_residual\":" + jnum(res_noise) + "}";
        j += ",\"shift\":{\"max_d_phi_aligned_rad\":" + jnum(shift_max_diff) +
             ",\"max_t0_shift_err_ms\":" + jnum(shift_t0_err) + "}}";
        j += ",\"runner\":{\"train_clean\":{\"hops\":" + std::to_string(run_clean_hops) +
             ",\"onset_fft_count\":" + std::to_string(run_clean_fft) +
             ",\"emitted_syllables\":" + std::to_string(run_clean_syl) +
             ",\"ratio\":" + jnum(run_clean_syl > 0 ? (double)run_clean_fft / (double)run_clean_syl : 0.0) + "}}";
        j += ",\"stress\":{\"seconds\":" + jnum(st.seconds) + ",\"hops\":" + std::to_string(st.hops_processed) +
             ",\"accepted\":" + std::to_string(st.accepted) +
             ",\"onset_fft_count\":" + std::to_string(st.onset_fft_count) +
             ",\"echo_suppressed\":" + std::to_string(st.echo_suppressed) +
             ",\"heap_allocs_during_steps\":" + std::to_string(st.allocs_during_steps) +
             ",\"theta_overflow\":" + std::to_string(st.theta_overflow) +
             ",\"elapsed_on_s\":" + jnum(st.elapsed_on_s) + ",\"elapsed_off_s\":" + jnum(st.elapsed_off_s) +
             ",\"x_realtime\":" + jnum(st.x_realtime) + ",\"us_per_onset\":" + jnum(st.us_per_onset) +
             ",\"us_per_onset_total\":" + jnum(st.us_per_onset_total) +
             ",\"ipc_mean\":" + jnum(st.ipc_mean) + ",\"mixed_guard_mean\":" + jnum(st.mixed_guard_mean) +
             ",\"aligned_residual_mean\":" + jnum(st.aligned_residual_mean) +
             ",\"t0_ms_mean\":" + jnum(st.t0_ms_mean) + "}";
        j += ",\"checks\":" + std::to_string(g_checks) + ",\"failed\":" + std::to_string(g_failed);
        j += "}\n";
        FILE* f = std::fopen(out_path.c_str(), "wb");
        if (f) {
            std::fwrite(j.data(), 1, j.size(), f);
            std::fclose(f);
            std::printf("phase0 contract JSON written: %s (%zu bytes)\n", out_path.c_str(), j.size());
        } else {
            std::printf("  WARN: cannot write --out %s\n", out_path.c_str());
        }
    }

    std::printf("wk_phase0_contract_test: checks=%d failed=%d -> %s\n", g_checks, g_failed,
                g_failed == 0 ? "PASS" : "FAIL");
    return g_failed == 0 ? 0 : 1;
}
