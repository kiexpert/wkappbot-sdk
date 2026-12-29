// bench.cpp — WK Shorthand C++ core bench:
//   * synth   : 3 built-in synthetic stimuli (clean syllable train, vowel vibrato, tau=140ms wall echo)
//   * parity  : 6 samples x 6 configs (train_clean/train_tau140/vowel_a170/train_long70/2 real clips)
//               -> JSON compared field-by-field against the confirmed Python reference (972 checks)
//   * stress  : 3,600 s continuous stream at 100 hops/s -> RTF, us/hop, peak RSS, heap allocs, crash 0
//   * multi   : N-track (e.g. 100 = 50 ko+en pairs) multi-threaded fan-out engine bench
//   * capi    : self-test of the extern "C" ABI (P/Invoke / JNI entry points), chunked feed parity
//
// Usage: wk_shorthand_bench <command> [options]
//   commands: all | synth | parity | stress | multi | capi | version
//   options : --dir <parity raw/json dir>  --out <json path>  --seconds <s>
//             --tracks <n>  --threads <n>  --n <N>  --echo <0|1>  --baseline <0|1>
#include <algorithm>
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

#include "lattice_runner.hpp"
#ifndef WK_NO_MULTI
#include "multi_track_engine.hpp"
#endif
#include "synth.hpp"
#include "wk_shorthand_capi.h"

// ---------------------------------------------------------------- allocation counters
static std::atomic<uint64_t> g_allocs{0};
static std::atomic<uint64_t> g_alloc_bytes{0};

void* operator new(std::size_t sz) {
    g_allocs.fetch_add(1, std::memory_order_relaxed);
    g_alloc_bytes.fetch_add(sz, std::memory_order_relaxed);
    void* p = std::malloc(sz ? sz : 1);
#if defined(__wasm__)
    if (!p) std::abort();   // wasm32-wasi libc++ has no exception runtime
#else
    if (!p) throw std::bad_alloc();
#endif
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

using namespace wk;
using Clock = std::chrono::steady_clock;

// ---------------------------------------------------------------- helpers
static double ms_between(Clock::time_point a, Clock::time_point b) {
    return std::chrono::duration<double, std::milli>(b - a).count();
}

static std::string jnum(double x) {
    if (!std::isfinite(x)) return "null";
    char b[64];
    std::snprintf(b, sizeof(b), "%.15g", x);
    return std::string(b);
}

static long read_status_kb(const char* key) {
#if defined(__wasm__)
    (void)key;
    return 0;  // no /proc in wasm32-wasi (RSS is measured by the JS host instead)
#else
    FILE* f = std::fopen("/proc/self/status", "r");
    if (!f) return -1;
    char line[256];
    const size_t klen = std::strlen(key);
    long val = -1;
    while (std::fgets(line, sizeof(line), f)) {
        if (std::strncmp(line, key, klen) == 0 && line[klen] == ':') {
            val = std::strtol(line + klen + 1, nullptr, 10);
            break;
        }
    }
    std::fclose(f);
    return val;
#endif
}

static uint64_t read_peak_rss_kb() { return (uint64_t)read_status_kb("VmHWM"); }
static uint64_t read_rss_kb() { return (uint64_t)read_status_kb("VmRSS"); }

static bool write_text(const std::string& path, const std::string& text) {
    FILE* f = std::fopen(path.c_str(), "wb");
    if (!f) return false;
    std::fwrite(text.data(), 1, text.size(), f);
    std::fclose(f);
    return true;
}

static bool load_raw(const std::string& path, std::vector<int16_t>& out) {
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) return false;
    std::fseek(f, 0, SEEK_END);
    const long sz = std::ftell(f);
    std::fseek(f, 0, SEEK_SET);
    if (sz < 0) { std::fclose(f); return false; }
    out.resize((size_t)sz / 2);
    const size_t got = std::fread(out.data(), 2, out.size(), f);
    std::fclose(f);
    return got == out.size();
}

static void count_hook(const WkEvent&, void* ctx) {
    ++(*reinterpret_cast<uint64_t*>(ctx));
}

struct RunOut {
    double compute_ms = 0.0;
    uint64_t hook_events = 0;
    double audio_s = 0.0;
};

static RunOut run_pcm(LatticeRunner& r, const std::vector<int16_t>& pcm) {
    RunOut ro;
    uint64_t hk = 0;
    r.set_event_hook(&count_hook, &hk);
    const size_t hops = pcm.size() / (size_t)kHop;
    const auto t0 = Clock::now();
    for (size_t h = 0; h < hops; ++h) r.step(pcm.data(), h * (size_t)kHop);
    const auto t1 = Clock::now();
    r.finalize();
    ro.compute_ms = ms_between(t0, t1);
    ro.hook_events = hk;
    ro.audio_s = (double)(hops * kHop) / (double)kSR;
    return ro;
}

// ---------------------------------------------------------------- parity configs
struct NamedConfig {
    const char* name;
    LatticeConfig cfg;
};

static std::vector<NamedConfig> parity_configs() {
    std::vector<NamedConfig> v;
    LatticeConfig base;
    base.baseline = true;
    base.echo_shadow = false;
    v.push_back({"baseline_echo_off", base});

    LatticeConfig base_e = base;
    base_e.echo_shadow = true;
    base_e.echo_win_max = 0.22;
    base_e.echo_wave_thr = 0.90;
    v.push_back({"baseline_echo_on", base_e});

    LatticeConfig l2;
    l2.n_words = 2;
    l2.echo_shadow = false;
    v.push_back({"lattice2_echo_off", l2});

    LatticeConfig l3 = l2;
    l3.n_words = 3;
    v.push_back({"lattice3_echo_off", l3});

    LatticeConfig l5 = l2;
    l5.n_words = 5;
    v.push_back({"lattice5_echo_off", l5});

    LatticeConfig l5e = l5;
    l5e.echo_shadow = true;
    l5e.echo_win_max = 0.22;
    l5e.echo_wave_thr = 0.90;
    v.push_back({"lattice5_echo_on", l5e});
    return v;
}

static void write_int_array(std::string& o, const std::vector<int32_t>& a) {
    o += "[";
    for (size_t i = 0; i < a.size(); ++i) {
        if (i) o += ",";
        o += std::to_string(a[i]);
    }
    o += "]";
}

// Writes the parity fields (same names as py_ref.json config entries) + timing.
static void write_metrics_json(std::string& o, const LatticeRunner& r, const RunOut& ro) {
    const auto& m = r.metrics();
    o += "{";
    auto I = [&o](const char* k, int64_t v) {
        o += "\"";
        o += k;
        o += "\":";
        o += std::to_string(v);
        o += ",";
    };
    auto D = [&o](const char* k, double v) {
        o += "\"";
        o += k;
        o += "\":";
        o += jnum(v);
        o += ",";
    };
    I("raw_candidates", m.raw_candidates);
    I("accepted", m.accepted);
    I("rejected_votes", m.rejected_votes);
    I("echo_suppressed", m.echo_suppressed);
    I("bootstrap_accepts", m.bootstrap_accepts);
    I("expired_ttl", m.expired_ttl);
    I("expired_cap", m.expired_cap);
    I("expired_echo", m.expired_echo);
    I("cap_hit_events", m.cap_hit_events);
    I("peak_tracks", m.peak_tracks);
    D("mean_tracks", m.mean_tracks);
    I("peak_echoes", m.peak_echoes);
    D("mean_echoes", m.mean_echoes);
    I("peak_total", m.peak_total);
    I("n_theta_frames", m.n_theta_frames);

    o += "\"accepted_times\":[";
    for (size_t i = 0; i < r.accepted_events().size(); ++i) {
        if (i) o += ",";
        o += jnum(r.accepted_events()[i].time_s);
    }
    o += "],\"rejected_times\":[";
    for (size_t i = 0; i < r.rejected_events().size(); ++i) {
        if (i) o += ",";
        o += jnum(r.rejected_events()[i].time_s);
    }
    o += "],\"echo_times\":[";
    for (size_t i = 0; i < r.echo_events().size(); ++i) {
        if (i) o += ",";
        o += jnum(r.echo_events()[i].time_s);
    }
    o += "],\"echo_delay_ms\":[";
    for (size_t i = 0; i < r.echo_events().size(); ++i) {
        if (i) o += ",";
        o += jnum(r.echo_events()[i].delay_ms);
    }
    o += "],\"echo_parent_t\":[";
    for (size_t i = 0; i < r.echo_events().size(); ++i) {
        if (i) o += ",";
        o += jnum(r.echo_events()[i].parent_t);
    }
    o += "],";
    o += "\"votes_all\":";
    write_int_array(o, r.votes_all());
    o += ",\"votes_accepted\":";
    write_int_array(o, r.votes_accepted());
    o += ",\"votes_rejected\":";
    write_int_array(o, r.votes_rejected());
    o += ",\"accepted_votes\":[";
    for (size_t i = 0; i < r.accepted_events().size(); ++i) {
        if (i) o += ",";
        o += std::to_string(r.accepted_events()[i].votes);
    }
    o += "],\"accepted_bootstrap\":[";
    for (size_t i = 0; i < r.accepted_events().size(); ++i) {
        if (i) o += ",";
        o += r.accepted_events()[i].bootstrap ? "true" : "false";
    }
    o += "],";
    I("nl_raw_ghost", m.raw_ghost);
    I("nl_acc_ghost", m.accepted_ghost);
    // extras (not part of the 27 parity fields)
    I("n_tempo_hints", m.n_tempo_hints);
    D("mean_votes_accepted_nonbootstrap", m.mean_votes_accepted_nonbootstrap);
    D("rejected_share_pct", m.rejected_share_pct);
    D("compute_ms", ro.compute_ms);
    D("audio_s", ro.audio_s);
    D("rtf", ro.audio_s > 0.0 ? ro.compute_ms / 1000.0 / ro.audio_s : 0.0);
    I("hook_events", (int64_t)ro.hook_events);
    I("theta_overflow", r.theta_overflow());
    I("theta_rebase_count", r.theta_rebase_count());
    // strip trailing comma
    if (!o.empty() && o.back() == ',') o.pop_back();
    o += "}";
}

// ---------------------------------------------------------------- command: parity
static int cmd_parity(const std::string& dir, const std::string& out_path) {
    static const char* kSamples[6] = {"train_clean", "train_tau140", "vowel_a170",
                                      "train_long70", "real_clip_0", "real_clip_1"};
    const auto cfgs = parity_configs();
    std::string o;
    o += "{\"schema\":\"wk-shorthand-cpp-parity-v1\",\"samples\":{";
    bool first_sample = true;
    int failures = 0;
    for (const char* name : kSamples) {
        const std::string path = dir + "/" + name + ".raw";
        std::vector<int16_t> pcm;
        if (!load_raw(path, pcm)) {
            std::fprintf(stderr, "parity: missing raw %s\n", path.c_str());
            return 2;
        }
        if (!first_sample) o += ",";
        first_sample = false;
        o += "\"";
        o += name;
        o += "\":{\"n_samples\":";
        o += std::to_string(pcm.size());
        o += ",\"configs\":{";
        bool first_cfg = true;
        for (const auto& nc : cfgs) {
            if (!first_cfg) o += ",";
            first_cfg = false;
            LatticeRunner r(nc.cfg);
            const RunOut ro = run_pcm(r, pcm);
            o += "\"";
            o += nc.name;
            o += "\":";
            write_metrics_json(o, r, ro);
            const auto& m = r.metrics();
            const int64_t non_echo_events = m.accepted + m.rejected_votes + m.echo_suppressed;
            if (m.finalized == false) ++failures;
            std::printf("  %-13s %-19s acc=%4lld rej=%4lld echo=%4lld raw=%4lld  %8.3f ms  rtf=%.6f\n",
                        name, nc.name, (long long)m.accepted, (long long)m.rejected_votes,
                        (long long)m.echo_suppressed, (long long)m.raw_candidates, ro.compute_ms,
                        ro.audio_s > 0 ? ro.compute_ms / 1000.0 / ro.audio_s : 0.0);
            (void)non_echo_events;
        }
        o += "}}";
    }
    o += "},\"configs\":[\"baseline_echo_off\",\"baseline_echo_on\",\"lattice2_echo_off\","
         "\"lattice3_echo_off\",\"lattice5_echo_off\",\"lattice5_echo_on\"]}";
    if (!out_path.empty()) {
        if (!write_text(out_path, o)) {
            std::fprintf(stderr, "parity: cannot write %s\n", out_path.c_str());
            return 2;
        }
        std::printf("parity JSON written: %s (%zu bytes)\n", out_path.c_str(), o.size());
    }
    return failures ? 1 : 0;
}

// ---------------------------------------------------------------- command: synth (3 stimuli)
static void match_truth(const std::vector<AcceptedEv>& acc, const std::vector<double>& onsets,
                        double tol, int& matched, int& extra) {
    std::vector<char> used(acc.size(), 0);
    matched = 0;
    for (double truth : onsets) {
        int best = -1;
        double best_d = 1e18;
        for (size_t i = 0; i < acc.size(); ++i) {
            if (used[i]) continue;
            const double d = std::abs(acc[i].time_s - truth);
            if (d <= tol && d < best_d) {
                best_d = d;
                best = (int)i;
            }
        }
        if (best >= 0) {
            used[(size_t)best] = 1;
            ++matched;
        }
    }
    extra = (int)acc.size() - matched;
}

static int cmd_synth(std::string& out_json) {
    const auto s_clean = synth::make_syllable_train(24, 0.34, 1, {}, 0.22);
    const auto s_echo = synth::make_syllable_train(24, 0.34, 1, {{140.0, 0.55}}, 0.22);
    const auto s_vowel = synth::synth_vowel(3.2, 170.0, 'a', 103, 5.0, 0.3);
    const std::vector<double> vowel_onsets = {0.10};

    struct SItem {
        const char* name;
        const std::vector<int16_t>* pcm;
        const std::vector<double>* onsets;
        double dur_s;
    };
    const SItem items[3] = {
        {"train_clean", &s_clean.pcm, &s_clean.onsets, 0.0},
        {"vowel_a170", &s_vowel, &vowel_onsets, 0.0},
        {"train_tau140", &s_echo.pcm, &s_echo.onsets, 0.0},
    };

    std::vector<NamedConfig> cfgs;
    {
        LatticeConfig base;
        base.baseline = true;
        base.echo_shadow = false;
        cfgs.push_back({"baseline_echo_off", base});
        LatticeConfig base_e = base;
        base_e.echo_shadow = true;
        base_e.echo_win_max = 0.22;
        base_e.echo_wave_thr = 0.90;
        cfgs.push_back({"baseline_echo_on", base_e});
        for (int n : {1, 2, 3, 5}) {
            LatticeConfig c;
            c.n_words = n;
            c.echo_shadow = false;
            char nm[64];
            std::snprintf(nm, sizeof(nm), "lattice%d_echo_off", n);
            static std::string names[4];
            names[(n == 1) ? 0 : (n == 2) ? 1 : (n == 3) ? 2 : 3] = nm;
            cfgs.push_back({names[(n == 1) ? 0 : (n == 2) ? 1 : (n == 3) ? 2 : 3].c_str(), c});
        }
        LatticeConfig l5e;
        l5e.n_words = 5;
        l5e.echo_shadow = true;
        l5e.echo_win_max = 0.22;
        l5e.echo_wave_thr = 0.90;
        cfgs.push_back({"lattice5_echo_on", l5e});
    }

    std::string o;
    o += "{\"schema\":\"wk-shorthand-cpp-synth-v1\",\"samples\":{";
    bool fs = true;
    for (const auto& it : items) {
        if (!fs) o += ",";
        fs = false;
        const size_t hops = it.pcm->size() / (size_t)kHop;
        const double dur = (double)(hops * kHop) / (double)kSR;
        std::printf("[synth] %s  samples=%zu  dur=%.2fs  onsets=%zu\n", it.name, it.pcm->size(), dur,
                    it.onsets->size());
        o += "\"";
        o += it.name;
        o += "\":{\"n_samples\":";
        o += std::to_string(it.pcm->size());
        o += ",\"duration_s\":";
        o += jnum(dur);
        o += ",\"configs\":{";
        bool fc = true;
        for (const auto& nc : cfgs) {
            if (!fc) o += ",";
            fc = false;
            LatticeRunner r(nc.cfg);
            const RunOut ro = run_pcm(r, *it.pcm);
            const auto& m = r.metrics();
            int matched = 0, extra = 0;
            match_truth(r.accepted_events(), *it.onsets, 0.22, matched, extra);
            o += "\"";
            o += nc.name;
            o += "\":";
            o += "{\"accepted\":";
            o += std::to_string(m.accepted);
            o += ",\"rejected\":";
            o += std::to_string(m.rejected_votes);
            o += ",\"echo_suppressed\":";
            o += std::to_string(m.echo_suppressed);
            o += ",\"raw\":";
            o += std::to_string(m.raw_candidates);
            o += ",\"matched_true\":";
            o += std::to_string(matched);
            o += ",\"extra\":";
            o += std::to_string(extra);
            o += ",\"raw_ghost\":";
            o += std::to_string(m.raw_ghost);
            o += ",\"acc_ghost\":";
            o += std::to_string(m.accepted_ghost);
            o += ",\"ghost_reduction_pct\":";
            o += jnum(m.ghost_reduction_pct);
            o += ",\"mean_votes_nonbootstrap\":";
            o += jnum(m.mean_votes_accepted_nonbootstrap);
            o += ",\"peak_tracks\":";
            o += std::to_string(m.peak_tracks);
            o += ",\"compute_ms\":";
            o += jnum(ro.compute_ms);
            o += ",\"rtf\":";
            o += jnum(ro.compute_ms / 1000.0 / (dur > 0 ? dur : 1.0));
            o += ",\"hook_events\":";
            o += std::to_string(ro.hook_events);
            o += "}";
            std::printf("  %-19s acc=%4lld rej=%4lld echo=%3lld match=%2d extra=%2d ghost=%lld->%lld (%5.1f%%) rtf=%.6f\n",
                        nc.name, (long long)m.accepted, (long long)m.rejected_votes,
                        (long long)m.echo_suppressed, matched, extra,
                        (long long)m.raw_ghost, (long long)m.accepted_ghost,
                        m.has_ghost_reduction ? m.ghost_reduction_pct : -1.0,
                        ro.compute_ms / 1000.0 / (dur > 0 ? dur : 1.0));
        }
        o += "}}";
    }
    o += "}}";
    out_json = o;
    return 0;
}

// ---------------------------------------------------------------- command: stress (3,600 s)
// Default experiment metrics (promoted to default ON): Syllable T-zero phase-0
// analysis (t0_ms / IPC / mixed_guard / aligned_residual / onset_fft_count).
struct StressHook {
    uint64_t events = 0;
    int64_t n_syl = 0;
    double sum_ipc = 0.0;
    double sum_mg = 0.0;
    double sum_res = 0.0;
    double sum_t0 = 0.0;
};
static void stress_hook(const WkEvent& ev, void* ctx) {
    auto* h = static_cast<StressHook*>(ctx);
    ++h->events;
    if (ev.kind != WK_EV_SYLLABLE) return;
    ++h->n_syl;
    h->sum_ipc += ev.ipc;
    h->sum_mg += ev.mixed_guard;
    h->sum_res += ev.aligned_residual;
    h->sum_t0 += ev.t0_ms;
}

struct StressResult {
    std::string json;
    bool ok = true;
};

static StressResult run_stress(const LatticeConfig& cfg, double seconds, int seed, bool echo_rir) {
    StressResult sr;
    std::vector<std::pair<double, double>> rir;
    if (echo_rir) rir.push_back({140.0, 0.55});
    const auto loop = synth::make_syllable_train(5, 0.34, (uint64_t)seed, rir, 0.24);
    const size_t loop_hops = loop.pcm.size() / (size_t)kHop;
    const size_t total_hops = (size_t)std::llround(seconds * 100.0);

    const uint64_t rss_before = read_rss_kb();
    const uint64_t hwm_before = read_peak_rss_kb();
    LatticeRunner r(cfg);
    StressHook sh;
    r.set_event_hook(&stress_hook, &sh);

    const uint64_t alloc0 = g_allocs.load();
    const uint64_t bytes0 = g_alloc_bytes.load();
    bool crashed = false;
    const auto t0 = Clock::now();
    for (size_t h = 0; h < total_hops; ++h) {
        const size_t lh = h % loop_hops;
        r.step(loop.pcm.data(), lh * (size_t)kHop);
    }
    const auto t1 = Clock::now();
    const uint64_t alloc1 = g_allocs.load();
    const uint64_t bytes1 = g_alloc_bytes.load();
    r.finalize();
    const uint64_t hwm_after = read_peak_rss_kb();
    const double elapsed_s = ms_between(t0, t1) / 1000.0;
    const auto& m = r.metrics();
    const uint64_t d_allocs = alloc1 - alloc0;
    const uint64_t d_bytes = bytes1 - bytes0;
    const bool all_hops = (r.hop_index() + 1) == (int64_t)total_hops;

    sr.ok = (!crashed) && all_hops && (r.theta_overflow() == 0) && (d_allocs == 0);
    const uint64_t hook_events = sh.events;
    const double ipc_mean = sh.n_syl > 0 ? sh.sum_ipc / (double)sh.n_syl : 0.0;
    const double mg_mean = sh.n_syl > 0 ? sh.sum_mg / (double)sh.n_syl : 0.0;
    const double res_mean = sh.n_syl > 0 ? sh.sum_res / (double)sh.n_syl : 0.0;
    const double t0_mean = sh.n_syl > 0 ? sh.sum_t0 / (double)sh.n_syl : 0.0;
    const double fft_ratio = m.accepted > 0 ? (double)m.onset_fft_count / (double)m.accepted
                                            : (m.onset_fft_count == 0 ? 1.0 : 0.0);
    std::string& o = sr.json;
    o = "{";
    o += "\"mode\":\"";
    o += cfg.baseline ? "baseline" : "lattice";
    o += "\",\"n_words\":" + std::to_string(cfg.n_words);
    o += ",\"echo_shadow\":" + std::to_string(cfg.echo_shadow ? 1 : 0);
    o += ",\"seconds\":" + jnum(seconds);
    o += ",\"hops\":" + std::to_string(total_hops);
    o += ",\"hops_processed\":" + std::to_string(r.hop_index() + 1);
    o += ",\"theta_frames\":" + std::to_string(m.n_theta_frames);
    o += ",\"elapsed_s\":" + jnum(elapsed_s);
    o += ",\"rtf\":" + jnum(elapsed_s / (seconds > 0 ? seconds : 1.0));
    o += ",\"x_realtime\":" + jnum(seconds / (elapsed_s > 0 ? elapsed_s : 1.0));
    o += ",\"us_per_hop\":" + jnum(elapsed_s * 1e6 / (double)total_hops);
    o += ",\"ns_per_theta_frame\":" + jnum(elapsed_s * 1e9 / (double)std::max<int64_t>(1, m.n_theta_frames));
    o += ",\"peak_rss_kb\":" + std::to_string(hwm_after);
    o += ",\"rss_before_kb\":" + std::to_string(rss_before);
    o += ",\"hwm_before_kb\":" + std::to_string(hwm_before);
    o += ",\"peak_rss_delta_kb\":" + std::to_string((long long)hwm_after - (long long)hwm_before);
    o += ",\"heap_allocs_during_steps\":" + std::to_string(d_allocs);
    o += ",\"heap_bytes_during_steps\":" + std::to_string(d_bytes);
    o += ",\"crashed\":" + std::string(crashed ? "true" : "false");
    o += ",\"overflow\":" + std::to_string(r.theta_overflow());
    o += ",\"theta_rebase_count\":" + std::to_string(r.theta_rebase_count());
    o += ",\"raw_candidates\":" + std::to_string(m.raw_candidates);
    o += ",\"accepted\":" + std::to_string(m.accepted);
    o += ",\"rejected_votes\":" + std::to_string(m.rejected_votes);
    o += ",\"echo_suppressed\":" + std::to_string(m.echo_suppressed);
    o += ",\"bootstrap_accepts\":" + std::to_string(m.bootstrap_accepts);
    o += ",\"expired_ttl\":" + std::to_string(m.expired_ttl);
    o += ",\"expired_cap\":" + std::to_string(m.expired_cap);
    o += ",\"expired_echo\":" + std::to_string(m.expired_echo);
    o += ",\"cap_hit_events\":" + std::to_string(m.cap_hit_events);
    o += ",\"peak_tracks\":" + std::to_string(m.peak_tracks);
    o += ",\"mean_tracks\":" + jnum(m.mean_tracks);
    o += ",\"peak_echoes\":" + std::to_string(m.peak_echoes);
    o += ",\"mean_echoes\":" + jnum(m.mean_echoes);
    o += ",\"peak_total\":" + std::to_string(m.peak_total);
    o += ",\"tracks_end\":" + std::to_string(r.track_count());
    o += ",\"echoes_end\":" + std::to_string(r.echo_count());
    o += ",\"n_tempo_hints\":" + std::to_string(m.n_tempo_hints);
    o += ",\"hook_events\":" + std::to_string(hook_events);
    o += ",\"phase0\":" + std::string(cfg.phase0 ? "true" : "false");
    o += ",\"onset_fft_count\":" + std::to_string(m.onset_fft_count);
    o += ",\"onset_fft_ratio\":" + jnum(fft_ratio);
    o += ",\"ipc_mean\":" + jnum(ipc_mean);
    o += ",\"mixed_guard_mean\":" + jnum(mg_mean);
    o += ",\"aligned_residual_mean\":" + jnum(res_mean);
    o += ",\"t0_ms_mean\":" + jnum(t0_mean);
    o += ",\"ok\":" + std::string(sr.ok ? "true" : "false");
    o += "}";
    std::printf("[stress] %s N=%d echo=%d  %.0fs stream: %zu hops in %.3f s  RTF=%.6f  (%.2fx realtime, %.2f us/hop)  RSS=%llu kB (delta %+lld)  allocs=%llu  crash=0 overflow=%lld accepted=%lld  onset_fft=%lld ratio=%.3f  ipc=%.3f mixed_guard=%.3f aligned_residual=%.3f t0_ms=%.1f\n",
                cfg.baseline ? "baseline" : "lattice", cfg.n_words, cfg.echo_shadow ? 1 : 0, seconds,
                total_hops, elapsed_s, elapsed_s / seconds, seconds / elapsed_s,
                elapsed_s * 1e6 / (double)total_hops, (unsigned long long)hwm_after,
                (long long)hwm_after - (long long)hwm_before, (unsigned long long)d_allocs,
                (long long)r.theta_overflow(), (long long)m.accepted, (long long)m.onset_fft_count, fft_ratio,
                ipc_mean, mg_mean, res_mean, t0_mean);
    return sr;
}

static int cmd_stress(double seconds, int n_words, int echo, int baseline, std::string& out_json) {
    LatticeConfig cfg;
    cfg.baseline = baseline != 0;
    cfg.n_words = n_words;
    cfg.echo_shadow = echo != 0;
    cfg.echo_win_max = 0.22;
    cfg.echo_wave_thr = 0.90;
    cfg.phase0 = true;  // default experiment metrics (Syllable T-zero)
    auto main_res = run_stress(cfg, seconds, 5, true);
    std::string o;
    o = "{\"schema\":\"wk-shorthand-cpp-stress-v1\",\"main\":";
    o += main_res.json;
    // also record the canonical baseline on the same stream
    {
        LatticeConfig bcfg;
        bcfg.baseline = true;
        bcfg.echo_shadow = false;
        bcfg.phase0 = true;
        auto bres = run_stress(bcfg, seconds, 5, true);
        o += ",\"baseline\":";
        o += bres.json;
    }
    o += "}";
    out_json = o;
    return main_res.ok ? 0 : 1;
}

// ---------------------------------------------------------------- command: phase0 (Syllable T-zero bench)
// Default experiment metrics: t0_ms / IPC / mixed_guard / aligned_residual /
// onset_fft_count + us per onset (phase0 ON minus OFF) on the 3,600 s stream.
static int cmd_phase0(double seconds, std::string& out_json) {
    const auto loop = synth::make_syllable_train(5, 0.34, 5, {{140.0, 0.55}}, 0.24);
    const size_t loop_hops = loop.pcm.size() / (size_t)kHop;
    const size_t total_hops = (size_t)std::llround(seconds * 100.0);
    LatticeConfig off;
    off.n_words = 5;
    off.echo_shadow = true;
    off.echo_win_max = 0.22;
    off.echo_wave_thr = 0.90;
    off.phase0 = false;
    LatticeConfig on = off;
    on.phase0 = true;

    double elapsed_off = 0.0, elapsed_on = 0.0;
    int64_t accepted = 0, onset_fft = 0, overflow = 0;
    uint64_t allocs_during = 0;
    StressHook sh;
    {
        LatticeRunner r(off);
        const uint64_t a0 = g_allocs.load();
        const auto t0 = Clock::now();
        for (size_t h = 0; h < total_hops; ++h) {
            const size_t lh = h % loop_hops;
            r.step(loop.pcm.data(), lh * (size_t)kHop);
        }
        const auto t1 = Clock::now();
        allocs_during += g_allocs.load() - a0;
        r.finalize();
        elapsed_off = ms_between(t0, t1) / 1000.0;
        overflow += r.theta_overflow();
    }
    {
        LatticeRunner r(on);
        r.set_event_hook(&stress_hook, &sh);
        const uint64_t a0 = g_allocs.load();
        const auto t0 = Clock::now();
        for (size_t h = 0; h < total_hops; ++h) {
            const size_t lh = h % loop_hops;
            r.step(loop.pcm.data(), lh * (size_t)kHop);
        }
        const auto t1 = Clock::now();
        allocs_during += g_allocs.load() - a0;
        r.finalize();
        elapsed_on = ms_between(t0, t1) / 1000.0;
        accepted = r.metrics().accepted;
        onset_fft = r.metrics().onset_fft_count;
        overflow += r.theta_overflow();
    }
    const double ratio = accepted > 0 ? (double)onset_fft / (double)accepted : (onset_fft == 0 ? 1.0 : 0.0);
    const double us_per_onset = onset_fft > 0 ? (elapsed_on - elapsed_off) * 1e6 / (double)onset_fft : 0.0;
    const double us_total = onset_fft > 0 ? elapsed_on * 1e6 / (double)onset_fft : 0.0;
    const double ipc_mean = sh.n_syl > 0 ? sh.sum_ipc / (double)sh.n_syl : 0.0;
    const double mg_mean = sh.n_syl > 0 ? sh.sum_mg / (double)sh.n_syl : 0.0;
    const double res_mean = sh.n_syl > 0 ? sh.sum_res / (double)sh.n_syl : 0.0;
    const double t0_mean = sh.n_syl > 0 ? sh.sum_t0 / (double)sh.n_syl : 0.0;
    const bool ok = overflow == 0 && allocs_during == 0 && onset_fft == accepted && accepted > 0;
    std::string o = "{\"schema\":\"wk-phase0-bench-v1\"";
    o += ",\"seconds\":" + jnum(seconds);
    o += ",\"hops\":" + std::to_string(total_hops);
    o += ",\"accepted\":" + std::to_string(accepted);
    o += ",\"onset_fft_count\":" + std::to_string(onset_fft);
    o += ",\"onset_fft_ratio\":" + jnum(ratio);
    o += ",\"heap_allocs_during_steps\":" + std::to_string(allocs_during);
    o += ",\"theta_overflow\":" + std::to_string(overflow);
    o += ",\"elapsed_on_s\":" + jnum(elapsed_on);
    o += ",\"elapsed_off_s\":" + jnum(elapsed_off);
    o += ",\"x_realtime\":" + jnum(seconds / (elapsed_on > 0 ? elapsed_on : 1.0));
    o += ",\"us_per_onset\":" + jnum(us_per_onset);
    o += ",\"us_per_onset_total\":" + jnum(us_total);
    o += ",\"ipc_mean\":" + jnum(ipc_mean);
    o += ",\"mixed_guard_mean\":" + jnum(mg_mean);
    o += ",\"aligned_residual_mean\":" + jnum(res_mean);
    o += ",\"t0_ms_mean\":" + jnum(t0_mean);
    o += ",\"ok\":" + std::string(ok ? "true" : "false");
    o += "}";
    std::printf("[phase0] %.0fs: accepted=%lld onset_fft=%lld ratio=%.3f allocs=%llu overflow=%lld "
                "on=%.3fs off=%.3fs (%.0fx realtime) us/onset=%.1f (total %.1f)  ipc_mean=%.3f mixed_guard_mean=%.3f "
                "aligned_residual_mean=%.3f t0_ms_mean=%.1f -> %s\n",
                seconds, (long long)accepted, (long long)onset_fft, ratio, (unsigned long long)allocs_during,
                (long long)overflow, elapsed_on, elapsed_off, seconds / (elapsed_on > 0 ? elapsed_on : 1.0),
                us_per_onset, us_total, ipc_mean, mg_mean, res_mean, t0_mean, ok ? "PASS" : "FAIL");
    out_json = o;
    return ok ? 0 : 1;
}

// ---------------------------------------------------------------- command: multi (N-track fan-out)
#ifndef WK_NO_MULTI
static int cmd_multi(int n_tracks, int n_threads, double seconds, std::string& out_json) {
    LatticeConfig cfg;
    cfg.baseline = false;
    cfg.n_words = 5;
    cfg.echo_shadow = true;
    cfg.echo_win_max = 0.22;
    cfg.echo_wave_thr = 0.90;
    cfg.collect_events = false;

    const auto loop = synth::make_syllable_train(5, 0.34, 5, {{140.0, 0.55}}, 0.24);
    const size_t loop_hops = loop.pcm.size() / (size_t)kHop;
    const size_t total_hops = (size_t)std::llround(seconds * 100.0);

    const uint64_t hwm_before = read_peak_rss_kb();
    const uint64_t alloc0 = g_allocs.load();
    MultiTrackEngine eng(cfg, n_tracks, n_threads);
    const uint64_t alloc_after_ctor = g_allocs.load();
    eng.start();
    const uint64_t alloc_after_start = g_allocs.load();
    const auto t0 = Clock::now();
    for (size_t h = 0; h < total_hops; ++h) {
        const size_t lh = h % loop_hops;
        eng.push_hop(loop.pcm.data(), lh * (size_t)kHop);
    }
    eng.drain();
    const auto t1 = Clock::now();
    eng.stop();
    const uint64_t alloc1 = g_allocs.load();

    uint64_t total_accepted = 0, total_raw = 0, total_echo = 0, total_rejected = 0;
    int64_t min_acc = -1, max_acc = 0, max_peak_tracks = 0;
    uint64_t processed_min = UINT64_MAX, processed_max = 0, hooks_total = 0;
    for (size_t i = 0; i < eng.track_count(); ++i) {
        EngineTrack& t = eng.track(i);
        const auto& m = t.runner.finalize();
        total_accepted += (uint64_t)m.accepted;
        total_raw += (uint64_t)m.raw_candidates;
        total_echo += (uint64_t)m.echo_suppressed;
        total_rejected += (uint64_t)m.rejected_votes;
        if (min_acc < 0 || (int64_t)m.accepted < min_acc) min_acc = (int64_t)m.accepted;
        if ((int64_t)m.accepted > max_acc) max_acc = (int64_t)m.accepted;
        if (m.peak_tracks > max_peak_tracks) max_peak_tracks = m.peak_tracks;
        const uint64_t pr = t.processed.load();
        processed_min = std::min(processed_min, pr);
        processed_max = std::max(processed_max, pr);
    }
    const double wall_s = ms_between(t0, t1) / 1000.0;
    const double total_audio_s = (double)n_tracks * seconds;
    const double throughput_x = total_audio_s / wall_s;
    const double avg_rtf_per_track = wall_s / seconds;
    const uint64_t hwm_after = read_peak_rss_kb();
    const bool ok = (processed_min == total_hops) && (processed_max == total_hops) &&
                    (processed_min == processed_max) && (min_acc == max_acc);
    std::printf("[multi] %d tracks (%d threads): %.0fs/track = %.0fs audio in %.3f s wall -> %.1fx aggregate, "
                "per-track RTF=%.6f, backpressure=%llu, processed=%llu..%llu, accepted/track=%lld..%lld, "
                "allocs(ctor)=%llu, allocs(loop)=%llu, RSS=%llu kB\n",
                n_tracks, eng.thread_count(), seconds, total_audio_s, wall_s, throughput_x,
                avg_rtf_per_track, (unsigned long long)eng.backpressure(),
                (unsigned long long)processed_min, (unsigned long long)processed_max, (long long)min_acc,
                (long long)max_acc, (unsigned long long)(alloc_after_ctor - alloc0),
                (unsigned long long)(alloc1 - alloc_after_start), (unsigned long long)hwm_after);

    std::string o;
    o = "{";
    o += "\"schema\":\"wk-shorthand-cpp-multi-v1\"";
    o += ",\"tracks\":" + std::to_string(n_tracks);
    o += ",\"ko_en_pairs\":" + std::to_string(n_tracks / 2);
    o += ",\"threads\":" + std::to_string(eng.thread_count());
    o += ",\"seconds_per_track\":" + jnum(seconds);
    o += ",\"hops_per_track\":" + std::to_string(total_hops);
    o += ",\"total_track_audio_s\":" + jnum(total_audio_s);
    o += ",\"wall_s\":" + jnum(wall_s);
    o += ",\"aggregate_throughput_x\":" + jnum(throughput_x);
    o += ",\"avg_rtf_per_track\":" + jnum(avg_rtf_per_track);
    o += ",\"us_per_hop_per_track\":" + jnum(wall_s * 1e6 / (double)total_hops);
    o += ",\"backpressure_events\":" + std::to_string(eng.backpressure());
    o += ",\"processed_per_track_min\":" + std::to_string(processed_min);
    o += ",\"processed_per_track_max\":" + std::to_string(processed_max);
    o += ",\"accepted_per_track_min\":" + std::to_string(min_acc);
    o += ",\"accepted_per_track_max\":" + std::to_string(max_acc);
    o += ",\"total_accepted\":" + std::to_string(total_accepted);
    o += ",\"total_raw\":" + std::to_string(total_raw);
    o += ",\"total_echo_suppressed\":" + std::to_string(total_echo);
    o += ",\"total_rejected\":" + std::to_string(total_rejected);
    o += ",\"max_peak_tracks\":" + std::to_string(max_peak_tracks);
    o += ",\"peak_rss_kb\":" + std::to_string(hwm_after);
    o += ",\"peak_rss_before_kb\":" + std::to_string(hwm_before);
    o += ",\"allocs_ctor\":" + std::to_string(alloc_after_ctor - alloc0);
    o += ",\"allocs_loop\":" + std::to_string(alloc1 - alloc_after_start);
    o += ",\"ok\":" + std::string(ok ? "true" : "false");
    o += "}";
    (void)hooks_total;
    out_json = o;
    return ok ? 0 : 1;
}
#else
static int cmd_multi(int, int, double, std::string& out_json) {
    out_json = "{\"schema\":\"wk-shorthand-cpp-multi-v1\",\"ok\":false,\"error\":\"multi (std::thread) is not available in the WK_NO_MULTI wasm build\"}";
    std::fprintf(stderr, "multi: built with WK_NO_MULTI (no std::thread in wasm32-wasi)\n");
    return 2;
}
#endif

// ---------------------------------------------------------------- command: capi self-test
struct CapiCbCtx {
    uint64_t events = 0;
    uint64_t syllables = 0;
    uint64_t echoes = 0;
    uint64_t rejects = 0;
    uint64_t hints = 0;
    int32_t last_lang = -1;
    uint64_t phase0_ok = 0;
    double sum_ipc = 0.0;
    double sum_mg = 0.0;
    double sum_res = 0.0;
};
static void capi_cb(const WkCapiEvent* ev, void* user) {
    auto* c = static_cast<CapiCbCtx*>(user);
    ++c->events;
    c->last_lang = ev->lang;
    switch (ev->kind) {
        case WK_CAPI_EV_SYLLABLE:
            ++c->syllables;
            if (std::isfinite(ev->t0_ms) && ev->t0_ms >= 0.0 && ev->ipc >= 0.0 && ev->ipc <= 1.0 &&
                ev->mixed_guard >= 0.0 && ev->mixed_guard <= 1.0 && ev->aligned_residual >= 0.0 &&
                ev->aligned_residual <= 3.142)
                ++c->phase0_ok;
            c->sum_ipc += ev->ipc;
            c->sum_mg += ev->mixed_guard;
            c->sum_res += ev->aligned_residual;
            break;
        case WK_CAPI_EV_ECHO_SUPPRESSED: ++c->echoes; break;
        case WK_CAPI_EV_REJECTED: ++c->rejects; break;
        case WK_CAPI_EV_TEMPO_HINT: ++c->hints; break;
        default: break;
    }
}

static int cmd_capi(std::string& out_json) {
    const auto tr = synth::make_syllable_train(24, 0.34, 11, {{140.0, 0.55}}, 0.22);
    LatticeConfig cfg;
    cfg.n_words = 5;
    cfg.echo_shadow = true;
    cfg.echo_win_max = 0.22;
    cfg.echo_wave_thr = 0.90;
    cfg.phase0 = true;  // default experiment metrics (Syllable T-zero)
    LatticeRunner direct(cfg);
    const RunOut ro = run_pcm(direct, tr.pcm);
    const auto& dm = direct.metrics();

    WkRunnerConfig wc;
    wk_config_default(&wc);
    wc.mode_baseline = 0;
    wc.n_words = 5;
    wc.echo_shadow = 1;
    wc.echo_win_max = 0.22;
    wc.echo_wave_thr = 0.90;
    wc.collect_events = 1;
    wc.phase0 = 1;
    WkRunnerHandle* h = wk_runner_create(&wc);
    CapiCbCtx ctx;
    wk_runner_set_callback(h, &capi_cb, &ctx);
    wk_runner_set_lang(h, 7);
    // feed in awkward chunk sizes to exercise the internal carry buffer
    size_t off = 0;
    const size_t chunk = 777;
    while (off < tr.pcm.size()) {
        const size_t n = std::min(chunk, tr.pcm.size() - off);
        wk_runner_feed(h, tr.pcm.data() + off, n);
        off += n;
    }
    wk_runner_flush_partial(h);
    WkRunnerStats st{};
    wk_runner_get_stats(h, &st);
    wk_runner_destroy(h);

    const bool ok = st.raw_candidates == dm.raw_candidates && st.accepted == dm.accepted &&
                    st.rejected_votes == dm.rejected_votes && st.echo_suppressed == dm.echo_suppressed &&
                    st.n_theta_frames == dm.n_theta_frames && st.peak_tracks == dm.peak_tracks &&
                    st.theta_overflow == direct.theta_overflow() &&
                    st.onset_fft_count == dm.onset_fft_count && st.onset_fft_count == st.accepted &&
                    ctx.phase0_ok == ctx.syllables &&
                    ctx.syllables == (uint64_t)dm.accepted && ctx.echoes == (uint64_t)dm.echo_suppressed &&
                    ctx.rejects == (uint64_t)dm.rejected_votes && ctx.last_lang == 7 &&
                    ctx.events == ro.hook_events;
    const double ipc_mean = ctx.syllables > 0 ? ctx.sum_ipc / (double)ctx.syllables : 0.0;
    const double mg_mean = ctx.syllables > 0 ? ctx.sum_mg / (double)ctx.syllables : 0.0;
    const double res_mean = ctx.syllables > 0 ? ctx.sum_res / (double)ctx.syllables : 0.0;
    std::printf("[capi] ABI v%d %s: events=%llu (syl=%llu echo=%llu rej=%llu hints=%llu) accepted=%lld echo=%lld raw=%lld "
                "onset_fft=%lld ipc_mean=%.3f mixed_guard_mean=%.3f aligned_residual_mean=%.3f -> %s\n",
                wk_shorthand_abi_version(), wk_shorthand_version(), (unsigned long long)ctx.events,
                (unsigned long long)ctx.syllables, (unsigned long long)ctx.echoes,
                (unsigned long long)ctx.rejects, (unsigned long long)ctx.hints, (long long)st.accepted,
                (long long)st.echo_suppressed, (long long)st.raw_candidates, (long long)st.onset_fft_count,
                ipc_mean, mg_mean, res_mean, ok ? "PASS" : "FAIL");
    std::string o = "{";
    o += "\"schema\":\"wk-shorthand-cpp-capi-v1\"";
    o += ",\"abi_version\":" + std::to_string((int)wk_shorthand_abi_version());
    o += ",\"library_version\":\"";
    o += wk_shorthand_version();
    o += "\"";
    o += ",\"events\":" + std::to_string(ctx.events);
    o += ",\"syllables\":" + std::to_string(ctx.syllables);
    o += ",\"echoes\":" + std::to_string(ctx.echoes);
    o += ",\"rejects\":" + std::to_string(ctx.rejects);
    o += ",\"tempo_hints\":" + std::to_string(ctx.hints);
    o += ",\"accepted\":" + std::to_string(st.accepted);
    o += ",\"raw_candidates\":" + std::to_string(st.raw_candidates);
    o += ",\"echo_suppressed\":" + std::to_string(st.echo_suppressed);
    o += ",\"rejected_votes\":" + std::to_string(st.rejected_votes);
    o += ",\"n_theta_frames\":" + std::to_string(st.n_theta_frames);
    o += ",\"peak_tracks\":" + std::to_string(st.peak_tracks);
    o += ",\"theta_overflow\":" + std::to_string(st.theta_overflow);
    o += ",\"onset_fft_count\":" + std::to_string(st.onset_fft_count);
    o += ",\"phase0_events_ok\":" + std::to_string(ctx.phase0_ok);
    o += ",\"ipc_mean\":" + jnum(ipc_mean);
    o += ",\"mixed_guard_mean\":" + jnum(mg_mean);
    o += ",\"aligned_residual_mean\":" + jnum(res_mean);
    o += ",\"ok\":" + std::string(ok ? "true" : "false");
    o += "}";
    out_json = o;
    return ok ? 0 : 1;
}

// ---------------------------------------------------------------- main
static void usage() {
    std::printf("wk_shorthand_bench — WK Shorthand C++20 core bench\n"
                "  commands: all | synth | parity | stress | phase0 | multi | capi | version\n"
                "  options : --dir <dir> --out <json> --seconds <s> --tracks <n> --threads <n>\n"
                "            --n <N> --echo <0|1> --baseline <0|1>\n"
                "  default experiment metrics (default ON): t0_ms / IPC / mixed_guard / aligned_residual / onset_fft_count\n");
}

int main(int argc, char** argv) {
    std::string cmd = argc > 1 ? argv[1] : "all";
    std::string dir, out_path;
    double seconds = 3600.0;
    int tracks = 100, threads = 0, n_words = 5, echo = 1, baseline = 0;
    for (int i = 2; i < argc; ++i) {
        const std::string a = argv[i];
        auto nextv = [&]() -> std::string { return (i + 1 < argc) ? argv[++i] : std::string(); };
        if (a == "--dir") dir = nextv();
        else if (a == "--out") out_path = nextv();
        else if (a == "--seconds") seconds = std::atof(nextv().c_str());
        else if (a == "--tracks") tracks = std::atoi(nextv().c_str());
        else if (a == "--threads") threads = std::atoi(nextv().c_str());
        else if (a == "--n") n_words = std::atoi(nextv().c_str());
        else if (a == "--echo") echo = std::atoi(nextv().c_str());
        else if (a == "--baseline") baseline = std::atoi(nextv().c_str());
        else if (a == "--help" || a == "-h") { usage(); return 0; }
    }

    if (cmd == "version") {
        std::printf("wk_shorthand %s ABI %d\n", wk_shorthand_version(), (int)wk_shorthand_abi_version());
        return 0;
    }

    int rc = 0;
    if (cmd == "parity") {
        if (dir.empty()) { std::fprintf(stderr, "parity needs --dir <dir with *.raw>\n"); return 2; }
        return cmd_parity(dir, out_path);
    }
    if (cmd == "capi") {
        std::string j;
        rc = cmd_capi(j);
        if (!out_path.empty()) write_text(out_path, j);
        return rc;
    }
    if (cmd == "synth") {
        std::string j;
        rc = cmd_synth(j);
        if (!out_path.empty()) write_text(out_path, j);
        return rc;
    }
    if (cmd == "stress") {
        std::string j;
        rc = cmd_stress(seconds, n_words, echo, baseline, j);
        if (!out_path.empty()) write_text(out_path, j);
        return rc;
    }
    if (cmd == "phase0") {
        std::string j;
        rc = cmd_phase0(seconds, j);
        if (!out_path.empty()) write_text(out_path, j);
        return rc;
    }
    if (cmd == "multi") {
        std::string j;
        rc = cmd_multi(tracks, threads, seconds, j);
        if (!out_path.empty()) write_text(out_path, j);
        return rc;
    }
    if (cmd == "all") {
        std::string o;
        o = "{\"schema\":\"wk-shorthand-cpp-bench-v1\",\"platform\":\"x86_64-linux\",";
        o += "\"build\":\"C++20 -O3\",\"deps\":\"0\",";
        o += "\"default_metrics\":[\"t0_ms\",\"ipc\",\"mixed_guard\",\"aligned_residual\",\"onset_fft_count\"],";
        std::printf("=== [1/6] synth (3 built-in stimuli) ===\n");
        std::string j;
        rc |= cmd_synth(j);
        o += "\"synth\":";
        o += j;
        o += ",";
        std::printf("=== [2/6] stress (3,600 s, Syllable T-zero default metrics) ===\n");
        rc |= cmd_stress(seconds, n_words, echo, baseline, j);
        o += "\"stress\":";
        o += j;
        o += ",";
        std::printf("=== [3/6] phase0 (Syllable T-zero bench) ===\n");
        rc |= cmd_phase0(seconds, j);
        o += "\"phase0\":";
        o += j;
        o += ",";
        std::printf("=== [4/6] multi-track fan-out ===\n");
#ifndef WK_NO_MULTI
        rc |= cmd_multi(tracks, threads, std::min(seconds, 30.0), j);
#else
        {
            std::string mj;
            cmd_multi(tracks, threads, std::min(seconds, 30.0), mj);
            j = mj;
        }
#endif
        o += "\"multi\":";
        o += j;
        o += ",";
        std::printf("=== [5/6] capi self-test ===\n");
        rc |= cmd_capi(j);
        o += "\"capi\":";
        o += j;
        o += ",";
        if (!dir.empty()) {
            std::printf("=== [6/6] parity (6 samples x 6 configs) ===\n");
            const std::string par_out = out_path.empty() ? std::string() : (out_path + ".parity.json");
            rc |= cmd_parity(dir, par_out);
        } else {
            std::printf("=== [6/6] parity skipped (pass --dir <raw dir>) ===\n");
        }
        o += "\"ok\":";
        o += rc ? "false" : "true";
        o += "}";
        if (!out_path.empty()) {
            write_text(out_path, o);
            std::printf("bench JSON written: %s (%zu bytes)\n", out_path.c_str(), o.size());
        }
        return rc;
    }
    usage();
    return 2;
}
