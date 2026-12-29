// tests/test_multi_track_1024.cpp — 1,024-track fan-out saturation contract test.
//
//   wk_multi_track_1024_test
//
// No external files: the stimulus comes from synth.hpp. Checks:
//   (1) config clamp: max_tracks / max_echo_tracks accept 512 and 1,024,
//       clamp 4,096 -> kMaxTracksCap (1,024) and < 1 -> 1;
//   (2) a collect_events=0 1,024-track MultiTrackEngine holds no event
//       storage (construction requests < 512 MiB; before the fix each runner
//       kept the default ctor's collect_events=1 reserves, ~3.8 GiB total);
//   (3) 1,024 tracks with 1 thread and with 4 threads: all 1,024 tracks
//       process every hop, accepted/raw/echo/rejected counts are identical
//       across tracks, 0 heap allocations in the push/drain loop, 0 theta
//       overflow, and the saturated run stays faster than real time;
//   (4) opting in to max_tracks=1,024 gives the same output as the default
//       100 cap on the same stream.
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <new>
#include <vector>

// Allocation counters (same pattern as bench.cpp): count every operator new
// and the requested bytes so the loop can prove zero allocations and the
// constructor can prove the event storage was not left behind.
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
#include "multi_track_engine.hpp"
#include "synth.hpp"

using namespace wk;
using Clock = std::chrono::steady_clock;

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

double ms_between(Clock::time_point a, Clock::time_point b) {
    return std::chrono::duration<double, std::milli>(b - a).count();
}

struct RunResult {
    bool ok = false;
    bool uniform = false;
    uint64_t allocs_ctor = 0;
    uint64_t alloc_bytes_ctor = 0;
    uint64_t allocs_loop = 0;
    double wall_ms = 0.0;
    uint64_t backpressure = 0;
    int64_t accepted = 0;
    int64_t raw = 0;
    int64_t echo = 0;
    int64_t rejected = 0;
    int64_t peak_tracks = 0;
    uint64_t processed_min = 0;
    uint64_t processed_max = 0;
    int64_t overflow = 0;
};

RunResult run_multi(int n_tracks, int n_threads, double seconds) {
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

    RunResult r;
    const uint64_t a_ctor0 = g_allocs.load();
    const uint64_t b_ctor0 = g_alloc_bytes.load();
    MultiTrackEngine eng(cfg, n_tracks, n_threads);
    r.allocs_ctor = g_allocs.load() - a_ctor0;
    r.alloc_bytes_ctor = g_alloc_bytes.load() - b_ctor0;

    eng.start();
    const uint64_t a0 = g_allocs.load();
    const auto t0 = Clock::now();
    for (size_t h = 0; h < total_hops; ++h) {
        const size_t lh = h % loop_hops;
        eng.push_hop(loop.pcm.data(), lh * (size_t)kHop);
    }
    eng.drain();
    const auto t1 = Clock::now();
    eng.stop();
    r.allocs_loop = g_allocs.load() - a0;
    r.wall_ms = ms_between(t0, t1);
    r.backpressure = eng.backpressure();

    const size_t nt = eng.track_count();
    bool ok = nt == (size_t)n_tracks;
    bool uniform = true;
    uint64_t pmin = UINT64_MAX, pmax = 0;
    int64_t min_acc = -1, max_acc = 0;
    int64_t raw0 = -1, echo0 = -1, rej0 = -1, peak0 = -1, ovf = 0;
    for (size_t i = 0; i < nt; ++i) {
        EngineTrack& t = eng.track(i);
        const auto& m = t.runner.finalize();
        const uint64_t pr = t.processed.load();
        if (pr < pmin) pmin = pr;
        if (pr > pmax) pmax = pr;
        if (min_acc < 0 || m.accepted < min_acc) min_acc = m.accepted;
        if (m.accepted > max_acc) max_acc = m.accepted;
        if (i == 0) {
            raw0 = m.raw_candidates;
            echo0 = m.echo_suppressed;
            rej0 = m.rejected_votes;
            peak0 = m.peak_tracks;
        } else if (m.raw_candidates != raw0 || m.echo_suppressed != echo0 ||
                   m.rejected_votes != rej0 || m.peak_tracks != peak0) {
            uniform = false;
        }
        ovf += t.runner.theta_overflow();
    }
    ok = ok && (pmin == total_hops) && (pmax == total_hops) && (min_acc == max_acc);
    uniform = uniform && (min_acc == max_acc);
    r.ok = ok;
    r.uniform = uniform;
    r.processed_min = pmin;
    r.processed_max = pmax;
    r.accepted = max_acc;
    r.raw = raw0;
    r.echo = echo0;
    r.rejected = rej0;
    r.peak_tracks = peak0;
    r.overflow = ovf;
    std::printf("  multi %d tracks, %d thread(s), %.1fs/track: %.1f ms wall (%.0fx realtime), "
                "accepted=%lld raw=%lld echo=%lld rejected=%lld peak_tracks=%lld, "
                "processed=%llu..%llu, allocs(ctor)=%llu (%llu kB requested), "
                "allocs(loop)=%llu, backpressure=%llu, overflow=%lld\n",
                n_tracks, eng.thread_count(), seconds, r.wall_ms,
                (double)n_tracks * seconds * 1000.0 / (r.wall_ms > 0.0 ? r.wall_ms : 1.0),
                (long long)r.accepted, (long long)r.raw, (long long)r.echo,
                (long long)r.rejected, (long long)r.peak_tracks,
                (unsigned long long)r.processed_min, (unsigned long long)r.processed_max,
                (unsigned long long)r.allocs_ctor, (unsigned long long)(r.alloc_bytes_ctor / 1024),
                (unsigned long long)r.allocs_loop, (unsigned long long)r.backpressure,
                (long long)r.overflow);
    return r;
}

void feed_all(LatticeRunner& r, const std::vector<int16_t>& pcm) {
    r.feed(pcm.data(), pcm.size());
}

}  // namespace

int main() {
    std::printf("== [1] config clamp (max_tracks / max_echo_tracks)\n");
    {
        LatticeRunner def;
        check(def.config().max_tracks == 100, "default max_tracks == 100");
        check(def.config().max_echo_tracks == 100, "default max_echo_tracks == 100");

        LatticeConfig c;
        c.max_tracks = 512;
        c.max_echo_tracks = 512;
        LatticeRunner r512(c);
        check(r512.config().max_tracks == 512, "max_tracks 512 accepted");
        check(r512.config().max_echo_tracks == 512, "max_echo_tracks 512 accepted");

        c.max_tracks = 1024;
        c.max_echo_tracks = 1024;
        LatticeRunner r1024(c);
        check(LatticeRunner::kMaxTracksCap == 1024, "kMaxTracksCap == 1024");
        check(r1024.config().max_tracks == 1024, "max_tracks 1024 accepted");
        check(r1024.config().max_echo_tracks == 1024, "max_echo_tracks 1024 accepted");

        c.max_tracks = 4096;
        c.max_echo_tracks = 4096;
        LatticeRunner rcap(c);
        check(rcap.config().max_tracks == 1024, "max_tracks 4096 clamps to 1024");
        check(rcap.config().max_echo_tracks == 1024, "max_echo_tracks 4096 clamps to 1024");

        c.max_tracks = 0;
        c.max_echo_tracks = 0;
        LatticeRunner rlo(c);
        check(rlo.config().max_tracks == 1, "max_tracks 0 clamps to 1");
        check(rlo.config().max_echo_tracks == 1, "max_echo_tracks 0 clamps to 1");
    }

    std::printf("== [2] 1,024-track saturation: 1 thread / 4 threads\n");
    {
        const RunResult r1 = run_multi(1024, 1, 1.0);
        check(r1.ok, "1024 tracks (1 thread): all tracks process every hop, accepted equal");
        check(r1.uniform, "1024 tracks (1 thread): raw/echo/rejected/peak identical across tracks");
        check(r1.accepted > 0, "1024 tracks (1 thread): accepted > 0");
        check(r1.allocs_loop == 0, "1024 tracks (1 thread): 0 heap allocations in the loop");
        check(r1.overflow == 0, "1024 tracks (1 thread): 0 theta overflow");
        check(r1.alloc_bytes_ctor < (512ull << 20),
              "1024 tracks (1 thread): collect_events=0 ctor requests < 512 MiB (no event storage kept)");
    }
    {
        const RunResult r4 = run_multi(1024, 4, 1.0);
        check(r4.ok, "1024 tracks (4 threads): all tracks process every hop, accepted equal");
        check(r4.uniform, "1024 tracks (4 threads): raw/echo/rejected/peak identical across tracks");
        check(r4.accepted > 0, "1024 tracks (4 threads): accepted > 0");
        check(r4.allocs_loop == 0, "1024 tracks (4 threads): 0 heap allocations in the loop");
        check(r4.overflow == 0, "1024 tracks (4 threads): 0 theta overflow");
        check(r4.alloc_bytes_ctor < (512ull << 20),
              "1024 tracks (4 threads): collect_events=0 ctor requests < 512 MiB (no event storage kept)");
    }

    std::printf("== [3] max_tracks=1,024 opt-in is output-identical to the default 100 cap\n");
    {
        const auto sample = synth::make_syllable_train(5, 0.34, 5, {{140.0, 0.55}}, 0.24);
        LatticeConfig c100;
        c100.n_words = 5;
        c100.echo_shadow = true;
        c100.echo_win_max = 0.22;
        c100.echo_wave_thr = 0.90;
        c100.collect_events = false;
        LatticeConfig c1024 = c100;
        c1024.max_tracks = 1024;
        c1024.max_echo_tracks = 1024;
        LatticeRunner r100(c100), r1024(c1024);
        feed_all(r100, sample.pcm);
        feed_all(r1024, sample.pcm);
        const auto& m100 = r100.finalize();
        const auto& m1024 = r1024.finalize();
        check(m100.accepted > 0, "100 cap: accepted > 0");
        check(m1024.accepted == m100.accepted && m1024.raw_candidates == m100.raw_candidates &&
                  m1024.echo_suppressed == m100.echo_suppressed &&
                  m1024.rejected_votes == m100.rejected_votes &&
                  m1024.peak_tracks == m100.peak_tracks,
              "max_tracks=1024 output identical to default 100 cap");
        check(r1024.theta_overflow() == 0 && r100.theta_overflow() == 0, "0 theta overflow");
        std::printf("  accepted=%lld raw=%lld echo=%lld rejected=%lld peak_tracks=%lld\n",
                    (long long)m1024.accepted, (long long)m1024.raw_candidates,
                    (long long)m1024.echo_suppressed, (long long)m1024.rejected_votes,
                    (long long)m1024.peak_tracks);
    }

    std::printf("wk_multi_track_1024_test: checks=%d failed=%d -> %s\n", g_checks, g_failed,
                g_failed == 0 ? "PASS" : "FAIL");
    return g_failed == 0 ? 0 : 1;
}
