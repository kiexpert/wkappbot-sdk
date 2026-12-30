// tests/test_ortho_token_contract.cpp — contract test for the opt-in
// orthogonal syllable token (--ortho / wk_runner_set_ortho): coda 2b, hell 1b,
// voice 2b, delivered as ortho_coda / ortho_hell / ortho_voice / ortho_bits.
//
//   wk_ortho_token_contract_test
//
// No external files: every stimulus is generated in memory from stdlib math
// (deterministic formant-harmonic vowel synth + noise tails, the same signal
// family as the #1630 v2 physical synth).  Checks:
//   (1) C ABI: default OFF; setters round-trip; ABI 4 structs unchanged;
//       OFF rows are byte-identical to a runner that never enabled ortho;
//   (2) ortho row schema: eight base keys + four ortho keys in order, scalar,
//       ortho_bits == "cc h vv", no duration key, non-syllable rows carry
//       zeros / "00000", rows deterministic and ts_ms non-decreasing;
//   (3) coda 2b: open 0 vs plosive 1 vs nasal 2 vs liquid 3;
//   (4) hell 1b: monophthong 0 vs diphthong/formant glide 1;
//   (5) voice 2b: unvoiced whisper 0 vs breathy 1 vs voiced 2;
//   (6) combination with the fingerprint and phase0 pipe extensions; manual
//       wk_pipe_push_event_ortho / wk_pipe_push_event token handling;
//   (7) longer stress: zero heap allocations inside steps, theta overflow 0,
//       accepted count unchanged vs OFF, every syllable token valid.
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
#include "synth.hpp"
#include "wk_shorthand_capi.h"
#include "wk_shorthand_pipe.h"

// ---- global allocation counter (counts heap allocations during steps) ----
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

int g_checks = 0;
int g_failed = 0;
void check(bool ok, const char* what) {
    ++g_checks;
    if (!ok) {
        ++g_failed;
        std::printf("  FAIL: %s\n", what);
    }
}

// ---------------------------------------------------------------- stimuli
constexpr double kSR = 16000.0;
constexpr double kTwoPi_ = 6.28318530717958647692;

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
    double uniform(double a, double b) {
        return a + (b - a) * ((double)(next_u64() >> 11) * (1.0 / 9007199254740992.0));
    }
    double gaussian() {
        double u1 = uniform(0.0, 1.0);
        if (u1 < 1e-12) u1 = 1e-12;
        const double u2 = uniform(0.0, 1.0);
        return std::sqrt(-2.0 * std::log(u1)) * std::cos(kTwoPi_ * u2);
    }
};

struct Formant {
    double fc, bw, g;
};

const std::vector<Formant> kA = {{800, 250, 0.6}, {1300, 300, 0.4}, {2600, 400, 0.2}};
const std::vector<Formant> kU = {{350, 200, 0.6}, {800, 300, 0.4}, {2400, 450, 0.15}};

inline int16_t clamp16(double v) {
    long iv = std::lround(v * 32768.0);
    if (iv > 32767) iv = 32767;
    if (iv < -32768) iv = -32768;
    return (int16_t)iv;
}

std::vector<int16_t> voiced(double f0, double dur_ms, const std::vector<Formant>& fm, double amp, Rng rng,
                            double fade_in_ms = 5.0, double fade_out_ms = 8.0, double noise_amp = 0.0) {
    const int n = (int)std::llround(dur_ms * kSR / 1000.0);
    struct H {
        double f, w, ph;
    };
    std::vector<H> hs;
    for (int k = 1; k * f0 < 7000.0; ++k) {
        const double f = k * f0;
        double w = 0.04;
        for (const auto& q : fm) w += q.g * std::exp(-0.5 * std::pow((f - q.fc) / q.bw, 2));
        hs.push_back(H{f, w, rng.uniform(0.0, kTwoPi_)});
    }
    std::vector<double> y((size_t)n);
    double mx = 1e-9;
    for (int i = 0; i < n; ++i) {
        const double t = (double)i / kSR;
        double s = 0.0;
        for (const auto& h : hs) s += h.w * std::sin(kTwoPi_ * h.f * t + h.ph);
        y[(size_t)i] = s;
        if (std::fabs(s) > mx) mx = std::fabs(s);
    }
    const int fi = (int)std::llround(fade_in_ms * kSR / 1000.0);
    const int fo = (int)std::llround(fade_out_ms * kSR / 1000.0);
    std::vector<int16_t> out((size_t)n);
    for (int i = 0; i < n; ++i) {
        double e = 1.0;
        if (fi > 0 && i < fi) e *= (double)i / (double)std::max(1, fi - 1);
        if (fo > 0 && i >= n - fo) e *= 1.0 - (double)(i - (n - fo)) / (double)std::max(1, fo - 1);
        double v = y[(size_t)i] / mx * amp * e;
        if (noise_amp > 0.0) v += rng.gaussian() * noise_amp * e;
        out[(size_t)i] = clamp16(std::max(-1.0, std::min(1.0, v)));
    }
    return out;
}

std::vector<int16_t> band_noise(int n, Rng rng, double lo, double hi, double amp, double fade_in_ms,
                                double fade_out_ms) {
    const double w0 = kTwoPi_ * std::sqrt(lo * hi) / kSR;
    const double q = std::sqrt(lo * hi) / (hi - lo);
    const double alpha = std::sin(w0) / (2.0 * q);
    const double a0 = 1.0 + alpha;
    const double b0 = alpha / a0, b1 = 0.0, b2 = -alpha / a0;
    const double a1 = -2.0 * std::cos(w0) / a0, a2 = (1.0 - alpha) / a0;
    double x1 = 0.0, x2 = 0.0, y1 = 0.0, y2 = 0.0;
    std::vector<double> y((size_t)n);
    double mx = 1e-9;
    for (int i = 0; i < n; ++i) {
        const double x = rng.gaussian();
        const double v = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
        x2 = x1;
        x1 = x;
        y2 = y1;
        y1 = v;
        y[(size_t)i] = v;
        if (std::fabs(v) > mx) mx = std::fabs(v);
    }
    const int fi = (int)std::llround(fade_in_ms * kSR / 1000.0);
    const int fo = (int)std::llround(fade_out_ms * kSR / 1000.0);
    std::vector<int16_t> out((size_t)n);
    for (int i = 0; i < n; ++i) {
        double e = 1.0;
        if (fi > 0 && i < fi) e *= (double)i / (double)std::max(1, fi - 1);
        if (fo > 0 && i >= n - fo) e *= 1.0 - (double)(i - (n - fo)) / (double)std::max(1, fo - 1);
        out[(size_t)i] = clamp16(std::max(-1.0, std::min(1.0, y[(size_t)i] / mx * amp * e)));
    }
    return out;
}

std::vector<int16_t> silence_ms(double ms) {
    return std::vector<int16_t>((size_t)std::llround(ms * kSR / 1000.0), 0);
}

void append(std::vector<int16_t>& a, const std::vector<int16_t>& b) { a.insert(a.end(), b.begin(), b.end()); }

// Stimulus set (one syllable per clip, 100 ms lead, 120 ms trailing silence):
//   open     voiced /a/ with no coda                                  -> coda 0
//   plosive  /a/ + 35 ms closure + 14 ms weak burst                   -> coda 1
//   nasal    /a/ + 90 ms low murmur (dominant band 0, 70-1021 Hz)     -> coda 2
//   liquid   /a/ + 90 ms mid murmur (dominant band 1, 1021-1397 Hz)   -> coda 3
//   mono     voiced monophthong                                       -> hell 0
//   diph     two half vowels (u-formant then a-formant) glide         -> hell 1
//   voiced   voiced vowel f0 = 130 Hz                                 -> voice 2
//   breathy  voiced vowel + white noise at 0.22 x amplitude           -> voice 1
//   whisper  f0 = 0 band noise (unvoiced)                             -> voice 0
std::vector<int16_t> stimulus(const std::string& name) {
    const double amp = 0.20;
    std::vector<int16_t> out = silence_ms(100);
    std::vector<int16_t> tail = silence_ms(120);
    if (name == "open") {
        append(out, voiced(130, 220, kA, amp, Rng(101)));
    } else if (name == "plosive") {
        append(out, voiced(130, 180, kA, amp, Rng(102)));
        append(out, silence_ms(35));
        append(out, band_noise((int)std::llround(0.005 * kSR), Rng(103), 1500, 4500, amp * 0.35, 1, 2));
    } else if (name == "nasal") {
        append(out, voiced(130, 180, kA, amp, Rng(104)));
        append(out, voiced(130, 90, {{250, 150, 1.0}, {1100, 250, 0.1}}, amp * 0.26, Rng(105), 4, 10));
    } else if (name == "liquid") {
        append(out, voiced(130, 180, kA, amp, Rng(106)));
        append(out, voiced(130, 90, {{1300, 150, 1.0}, {2200, 250, 0.25}}, amp * 0.26, Rng(107), 4, 10));
    } else if (name == "mono") {
        append(out, voiced(130, 220, kA, amp, Rng(108)));
    } else if (name == "diph") {
        append(out, voiced(130, 110, kU, amp, Rng(109), 5, 2));
        append(out, voiced(130, 110, kA, amp, Rng(110), 2, 8));
    } else if (name == "breathy") {
        append(out, voiced(130, 220, kA, amp, Rng(111), 5, 8, amp * 0.22));
    } else if (name == "voiced") {
        append(out, voiced(130, 220, kA, amp, Rng(112)));
    } else if (name == "whisper") {
        append(out, band_noise((int)std::llround(0.220 * kSR), Rng(113), 500, 3500, amp, 5, 8));
    }
    append(out, tail);
    return out;
}

// ---------------------------------------------------------------- JSON row parsing (same as test_wkhush_contract)
void sink_collect(const char* line, size_t len, void* user) {
    static_cast<std::vector<std::string>*>(user)->emplace_back(line, len);
}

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

bool has_key(const Row& r, const char* key) { return val_of(r, key) != "<missing>"; }

bool is_int(const std::string& s) {
    if (s.empty()) return false;
    size_t i = (s[0] == '-') ? 1 : 0;
    if (i >= s.size()) return false;
    for (; i < s.size(); ++i) {
        if (s[i] < '0' || s[i] > '9') return false;
    }
    return true;
}

const char* kBaseKeys[8] = {"seq", "ts_ms", "source", "kind", "track_id",
                            "echo_suppressed", "tempo_delta", "status"};
const char* kOrthoKeys[4] = {"ortho_coda", "ortho_hell", "ortho_voice", "ortho_bits"};

struct Replay {
    std::vector<std::string> rows;
    WkRunnerStats stats{};
    int64_t ortho_count = 0;
    int32_t last_valid_for_syllable = 0;
    int callback_syllables = 0;
    int callback_other = 0;
    int last_ortho_ok = 1;
    std::vector<double> syl_times;
};

struct CbCtx {
    WkRunnerHandle* h = nullptr;
    Replay* rep = nullptr;
};

void cb_hook(const WkCapiEvent* ev, void* user) {
    CbCtx* c = static_cast<CbCtx*>(user);
    WkOrthoToken tok{};
    const int32_t v = wk_runner_last_ortho(c->h, &tok);
    if (ev->kind == WK_CAPI_EV_SYLLABLE) {
        ++c->rep->callback_syllables;
        if (v != 1 || tok.valid != 1) c->rep->last_ortho_ok = 0;
        if (tok.coda < 0 || tok.coda > 3 || tok.hell < 0 || tok.hell > 1 || tok.voice < 0 || tok.voice > 2)
            c->rep->last_ortho_ok = 0;
        c->rep->syl_times.push_back(ev->time_s);
        c->rep->last_valid_for_syllable = v;
    } else {
        ++c->rep->callback_other;
        if (v != 0 || tok.valid != 0 || tok.coda != 0 || tok.hell != 0 || tok.voice != 0)
            c->rep->last_ortho_ok = 0;
    }
}

// Replay one PCM clip through the C ABI.  ortho: runner analysis + pipe keys.
// with_cb: attach a callback that records wk_runner_last_ortho() per event.
Replay replay(const std::vector<int16_t>& pcm, bool ortho, bool with_cb = false,
              bool fingerprints = false, bool phase0 = false, bool policy_off_reference = false) {
    Replay out;
    WkRunnerConfig rc;
    wk_config_default(&rc);
    rc.mode_baseline = 0;
    rc.n_words = 5;
    rc.echo_shadow = 1;
    rc.collect_events = 1;
    rc.phase0 = phase0 ? 1 : 0;
    WkRunnerHandle* h = wk_runner_create(&rc);
    WkPipeConfig pc;
    wk_pipe_config_default(&pc);
    wk_runner_enable_pipe(h, &pc, &sink_collect, &out.rows);
    if (fingerprints) wk_runner_set_pipe_fingerprints(h, 1);
    if (phase0) wk_runner_set_pipe_phase0(h, 1);
    if (ortho && !policy_off_reference) {
        wk_runner_set_ortho(h, 1);
        wk_runner_set_pipe_ortho(h, 1);
    }
    CbCtx cbc;
    if (with_cb) {
        cbc.h = h;
        cbc.rep = &out;
        wk_runner_set_callback(h, &cb_hook, &cbc);
    }
    size_t off = 0;
    while (off < pcm.size()) {
        const size_t n = (pcm.size() - off < 4096) ? (pcm.size() - off) : 4096;
        wk_runner_feed(h, pcm.data() + off, n);
        off += n;
    }
    wk_runner_flush_partial(h);
    if (ortho) wk_runner_flush_ortho(h);
    wk_runner_finish_pipe(h);
    wk_runner_get_stats(h, &out.stats);
    out.ortho_count = wk_runner_ortho_count(h);
    wk_runner_destroy(h);
    return out;
}

bool is_active_syllable(const Row& r) {
    return val_of(r, "kind") == "\"syllable\"" && val_of(r, "status") == "\"active\"";
}

// Check the four ortho keys of an active syllable row: ranges + bits encoding.
bool ortho_row_ok(const Row& r, int& coda, int& hell, int& voice) {
    if (!has_key(r, "ortho_coda") || !has_key(r, "ortho_hell") || !has_key(r, "ortho_voice") ||
        !has_key(r, "ortho_bits"))
        return false;
    const std::string sc = val_of(r, "ortho_coda"), sh = val_of(r, "ortho_hell"), sv = val_of(r, "ortho_voice");
    const std::string sb = val_of(r, "ortho_bits");
    if (!is_int(sc) || !is_int(sh) || !is_int(sv)) return false;
    coda = (int)std::strtol(sc.c_str(), nullptr, 10);
    hell = (int)std::strtol(sh.c_str(), nullptr, 10);
    voice = (int)std::strtol(sv.c_str(), nullptr, 10);
    if (coda < 0 || coda > 3 || hell < 0 || hell > 1 || voice < 0 || voice > 2) return false;
    std::string exp = "\"";
    exp += (char)('0' + ((coda >> 1) & 1));
    exp += (char)('0' + (coda & 1));
    exp += (char)('0' + (hell & 1));
    exp += (char)('0' + ((voice >> 1) & 1));
    exp += (char)('0' + (voice & 1));
    exp += "\"";
    return sb == exp;
}

bool ortho_row_zero(const Row& r) {
    int c = 1, h = 1, v = 1;
    if (!ortho_row_ok(r, c, h, v)) return false;
    return c == 0 && h == 0 && v == 0 && val_of(r, "ortho_bits") == "\"00000\"";
}

struct SylTokens {
    std::vector<int> coda, hell, voice;
    size_t active = 0;
    bool all_rows_ok = true;
};

SylTokens collect_active(const Replay& rep) {
    SylTokens t;
    for (const auto& line : rep.rows) {
        const Row r = parse_row(line);
        if (!r.ok) {
            t.all_rows_ok = false;
            continue;
        }
        if (!has_key(r, "ortho_coda")) continue;
        if (is_active_syllable(r)) {
            int c, h, v;
            if (!ortho_row_ok(r, c, h, v)) {
                t.all_rows_ok = false;
                continue;
            }
            t.coda.push_back(c);
            t.hell.push_back(h);
            t.voice.push_back(v);
            ++t.active;
        }
    }
    return t;
}

}  // namespace

int main() {
    // =====================================================================
    // (1) C ABI: default OFF, setter round trip, OFF byte-identical
    // =====================================================================
    std::printf("== [1] C ABI defaults and OFF byte-identity\n");
    {
        WkRunnerConfig rc;
        wk_config_default(&rc);
        WkRunnerHandle* h = wk_runner_create(&rc);
        check(wk_runner_ortho(h) == 0, "default OFF: wk_runner_ortho == 0");
        wk_runner_set_ortho(h, 1);
        check(wk_runner_ortho(h) == 1, "wk_runner_set_ortho(1): round trip");
        wk_runner_set_ortho(h, 0);
        check(wk_runner_ortho(h) == 0, "wk_runner_set_ortho(0): round trip");
        wk_runner_set_ortho(h, 1);
        check(wk_runner_ortho(h) == 1, "wk_runner_set_ortho(1) again");
        wk_runner_set_pipe_ortho(h, 1);  // no pipe attached: must not crash
        check(wk_runner_ortho_count(h) == 0, "ortho_count 0 before any stream");
        WkOrthoToken tok{};
        check(wk_runner_last_ortho(h, &tok) == 0 && tok.valid == 0, "last_ortho valid 0 before any event");
        WkPipe* p = nullptr;
        (void)p;
        wk_runner_destroy(h);
        check(wk_shorthand_abi_version() == 4, "ABI version stays 4");

        WkPipeConfig pc;
        wk_pipe_config_default(&pc);
        WkPipe* mp = wk_pipe_create(&pc, &sink_collect, nullptr);
        check(wk_pipe_ortho_enabled(mp) == 0, "pipe ortho default OFF");
        wk_pipe_set_ortho(mp, 1);
        check(wk_pipe_ortho_enabled(mp) == 1, "wk_pipe_set_ortho(1): round trip");
        wk_pipe_set_ortho(mp, 0);
        check(wk_pipe_ortho_enabled(mp) == 0, "wk_pipe_set_ortho(0): round trip");
        wk_pipe_destroy(mp);
    }
    {
        const std::vector<int16_t> open = stimulus("open");
        const std::vector<int16_t> train = wk::synth::make_syllable_train(8, 0.34, 1, {}, 0.22).pcm;
        for (const std::vector<int16_t>* pcm : {&open, &train}) {
            const Replay off = replay(*pcm, false);
            const Replay ref = replay(*pcm, false, false, false, false, true);
            check(off.rows.size() == ref.rows.size() && off.rows == ref.rows,
                  "OFF: rows byte-identical to a runner that never enabled ortho");
            check(off.stats.accepted == ref.stats.accepted && off.stats.accepted > 0,
                  "OFF: accepted count unchanged");
            bool has_ortho_key = false;
            for (const auto& line : off.rows) {
                if (line.find("ortho") != std::string::npos) has_ortho_key = true;
            }
            check(!has_ortho_key, "OFF: no ortho key in any row");
            const Replay on = replay(*pcm, true);
            check(on.stats.accepted == off.stats.accepted && on.stats.rejected_votes == off.stats.rejected_votes &&
                      on.stats.echo_suppressed == off.stats.echo_suppressed,
                  "ON: accepted/rejected/echo counts identical to OFF");
            check(on.ortho_count == on.stats.accepted, "ON: ortho token count == accepted syllables");
        }
    }

    // =====================================================================
    // (2) ortho row schema, ordering, determinism, callback last_ortho
    // =====================================================================
    std::printf("== [2] ortho row schema / determinism / callback token\n");
    {
        const Replay a = replay(stimulus("open"), true, true);
        const Replay b = replay(stimulus("open"), true);
        check(a.rows == b.rows, "ortho output is deterministic");
        check(!a.rows.empty(), "ortho run produced rows");
        size_t violations = 0, active = 0, zero_rows = 0, max_len = 0;
        int64_t prev_ts = -1;
        for (size_t i = 0; i < a.rows.size(); ++i) {
            const Row r = parse_row(a.rows[i]);
            bool ok = r.ok && r.keys.size() == 12;
            for (int k = 0; ok && k < 8; ++k) ok = r.keys[(size_t)k] == kBaseKeys[k];
            int c = 0, h = 0, v = 0;
            for (int k = 0; ok && k < 4; ++k) ok = r.keys[8 + (size_t)k] == kOrthoKeys[k];
            if (ok && is_active_syllable(r)) {
                ++active;
                ok = ortho_row_ok(r, c, h, v);
            } else if (ok) {
                ++zero_rows;
                ok = ortho_row_zero(r);
            }
            for (const auto& key : r.keys) {
                if (key.find("dur") != std::string::npos) ok = false;  // no duration bit
            }
            if (std::to_string(i) != val_of(r, "seq")) ok = false;
            const std::string ts = val_of(r, "ts_ms");
            if (!is_int(ts) || std::strtoll(ts.c_str(), nullptr, 10) < prev_ts) ok = false;
            prev_ts = std::strtoll(ts.c_str(), nullptr, 10);
            for (unsigned char ch : a.rows[i]) {
                if (ch >= 0x7f) ok = false;
            }
            if (a.rows[i].size() > max_len) max_len = a.rows[i].size();
            if (!ok) ++violations;
        }
        check(violations == 0, "every ortho row is the 8 base + 4 ortho key schema (scalar, ASCII, no dur)");
        check(active == 1, "open stimulus: one active syllable row");
        check(zero_rows >= 1, "ended (non-syllable) row carries zeros / \"00000\"");
        check(a.rows.back().find("\"status\":\"ended\"") != std::string::npos, "ended row is last");
        check(a.last_ortho_ok == 1, "callback: wk_runner_last_ortho valid only on syllable events");
        check(a.last_valid_for_syllable == 1 && a.callback_syllables == 1, "callback: syllable event carried valid=1");
        // order: the held syllable row keeps its original theta time (same ts_ms as OFF)
        const Replay off_open = replay(stimulus("open"), false);
        const Row r_on = parse_row(a.rows.front());
        const Row r_off = parse_row(off_open.rows.front());
        check(is_active_syllable(r_on) && val_of(r_on, "ts_ms") == val_of(r_off, "ts_ms"),
              "held syllable row keeps its original event time") ;
        std::printf("  held syllable ts_ms=%s (OFF %s)\n", val_of(r_on, "ts_ms").c_str(),
                    val_of(r_off, "ts_ms").c_str());
        std::printf("  rows=%zu active=%zu zero_rows=%zu max_line=%zu\n", a.rows.size(), active, zero_rows, max_len);
    }

    // =====================================================================
    // (3) coda 2b: open 0, plosive 1, nasal 2, liquid 3
    // =====================================================================
    std::printf("== [3] coda 2b (open / plosive / nasal / liquid)\n");
    {
        const char* names[4] = {"open", "plosive", "nasal", "liquid"};
        const int expect[4] = {0, 1, 2, 3};
        for (int i = 0; i < 4; ++i) {
            const Replay off = replay(stimulus(names[i]), false);
            const Replay on = replay(stimulus(names[i]), true, true);
            const SylTokens t = collect_active(on);
            check(off.stats.accepted == 1, "coda stimulus accepted by the base runner");
            check(t.all_rows_ok && t.active == 1, "coda stimulus has one valid ortho syllable row");
            const bool ok = (t.active == 1 && t.coda[0] == expect[i] && t.hell[0] == 0 && t.voice[0] == 2);
            check(ok, "coda class matches (0 open / 1 plosive / 2 nasal / 3 liquid)");
            std::printf("  %-8s ortho_coda=%d (expect %d) hell=%d voice=%d\n", names[i],
                        t.active ? t.coda[0] : -1, expect[i], t.active ? t.hell[0] : -1,
                        t.active ? t.voice[0] : -1);
            (void)off;
        }
    }

    // =====================================================================
    // (4) hell 1b: monophthong 0 vs formant glide 1
    // =====================================================================
    std::printf("== [4] hell 1b (monophthong / diphthong glide)\n");
    {
        const Replay mono = replay(stimulus("mono"), true);
        const Replay diph = replay(stimulus("diph"), true);
        const SylTokens tm = collect_active(mono);
        const SylTokens td = collect_active(diph);
        check(tm.all_rows_ok && tm.active == 1 && tm.hell[0] == 0, "monophthong: ortho_hell == 0");
        check(td.all_rows_ok && td.active == 1 && td.hell[0] == 1, "diphthong glide: ortho_hell == 1");
        check(tm.active == 1 && tm.coda[0] == 0 && tm.voice[0] == 2, "monophthong: open voiced");
        check(td.active == 1 && td.coda[0] == 0 && td.voice[0] == 2, "diphthong: open voiced");
        std::printf("  mono hell=%d  diph hell=%d\n", tm.active ? tm.hell[0] : -1, td.active ? td.hell[0] : -1);
    }

    // =====================================================================
    // (5) voice 2b: unvoiced whisper 0, breathy 1, voiced 2
    // =====================================================================
    std::printf("== [5] voice 2b (whisper / breathy / voiced)\n");
    {
        const Replay wh = replay(stimulus("whisper"), true, true);
        const Replay br = replay(stimulus("breathy"), true, true);
        const Replay vo = replay(stimulus("voiced"), true, true);
        const SylTokens tw = collect_active(wh);
        const SylTokens tb = collect_active(br);
        const SylTokens tv = collect_active(vo);
        check(tw.all_rows_ok && tw.active == 1 && tw.voice[0] == 0, "f0=0 whisper: ortho_voice == 0");
        check(tb.all_rows_ok && tb.active == 1 && tb.voice[0] == 1, "breathy: ortho_voice == 1");
        check(tv.all_rows_ok && tv.active == 1 && tv.voice[0] == 2, "voiced: ortho_voice == 2");
        check(tw.active == 1 && tw.coda[0] == 0 && tw.hell[0] == 0, "whisper: open monophthong");
        std::printf("  whisper voice=%d  breathy voice=%d  voiced voice=%d\n", tw.active ? tw.voice[0] : -1,
                    tb.active ? tb.voice[0] : -1, tv.active ? tv.voice[0] : -1);
    }

    // =====================================================================
    // (6) combinations + manual pipe push
    // =====================================================================
    std::printf("== [6] combinations and manual pipe push\n");
    {
        const Replay combo = replay(stimulus("nasal"), true, false, true, true);
        size_t violations = 0;
        for (const auto& line : combo.rows) {
            const Row r = parse_row(line);
            // base 8 + fingerprints 12 + phase0 4 + ortho 4 = 28 keys
            bool ok = r.ok && r.keys.size() == 28;
            for (int k = 0; ok && k < 4; ++k) ok = r.keys[24 + (size_t)k] == kOrthoKeys[k];
            if (!ok) ++violations;
        }
        check(violations == 0, "ortho appends after fingerprints + phase0 (8+12+4+4 keys)");
        check(combo.rows.size() == replay(stimulus("nasal"), false, false, true, true).rows.size(),
              "combination keeps the same row count as without ortho");

        std::vector<std::string> rows;
        WkPipeConfig pc;
        wk_pipe_config_default(&pc);
        WkPipe* p = wk_pipe_create(&pc, &sink_collect, &rows);
        wk_pipe_set_ortho(p, 1);
        WkCapiEvent ev{};
        ev.kind = WK_CAPI_EV_SYLLABLE;
        ev.id = 7;
        ev.time_s = 1.5;
        WkOrthoToken tok{};
        tok.coda = 3;
        tok.hell = 1;
        tok.voice = 2;
        tok.valid = 1;
        check(wk_pipe_push_event(p, &ev) == 1, "manual push_event on ortho pipe returns 1");
        check(wk_pipe_push_event_ortho(p, &ev, &tok) == 1, "manual push_event_ortho returns 1");
        WkOrthoToken zero{};
        ev.time_s = 1.6;
        check(wk_pipe_push_event_ortho(p, &ev, &zero) == 1, "manual push_event_ortho with zero token returns 1");
        wk_pipe_destroy(p);
        check(rows.size() == 3, "manual pipe wrote 3 rows");
        if (rows.size() == 3) {
            const Row r0 = parse_row(rows[0]);
            const Row r1 = parse_row(rows[1]);
            const Row r2 = parse_row(rows[2]);
            check(r0.ok && r0.keys.size() == 12 && ortho_row_zero(r0), "plain push_event on ortho pipe carries zeros");
            int c = 0, h = 0, v = 0;
            check(r1.ok && ortho_row_ok(r1, c, h, v) && c == 3 && h == 1 && v == 2 &&
                      val_of(r1, "ortho_bits") == "\"11110\"",
                  "push_event_ortho carries coda=3 hell=1 voice=2 bits \"11110\"");
            check(r2.ok && ortho_row_zero(r2), "zero token carries zeros / \"00000\"");
        }
    }

    // =====================================================================
    // (7) longer stress: zero heap allocations in steps, overflow 0, counts
    // =====================================================================
    std::printf("== [7] ortho stress (5-syllable train loop, 600 s + 3,600 s)\n");
    {
        const auto loop = wk::synth::make_syllable_train(5, 0.34, 5, {{140.0, 0.55}}, 0.24);
        const size_t loop_hops = loop.pcm.size() / (size_t)wk::kHop;

        struct StressAgg {
            int64_t syl = 0;
            int64_t syl_valid = 0;
            int64_t other = 0;
            int64_t other_zero = 0;
            int64_t order_bad = 0;
            double last_t = -1.0;
        };
        auto stress_hook = [](const wk::WkEvent& ev, void* ctx) {
            StressAgg* a = static_cast<StressAgg*>(ctx);
            if (ev.kind == wk::WK_EV_SYLLABLE) {
                ++a->syl;
                if (ev.ortho_valid == 1 && ev.ortho_coda <= 3 && ev.ortho_hell <= 1 && ev.ortho_voice <= 2)
                    ++a->syl_valid;
            } else {
                ++a->other;
                if (ev.ortho_valid == 0 && ev.ortho_coda == 0 && ev.ortho_hell == 0 && ev.ortho_voice == 0)
                    ++a->other_zero;
            }
            if (ev.time_s < a->last_t - 1e-9) ++a->order_bad;
            if (ev.time_s > a->last_t) a->last_t = ev.time_s;
        };

        auto run = [&](double seconds, bool ortho, int64_t* accepted, int64_t* overflow, uint64_t* allocs,
                       StressAgg* agg, double* elapsed_s) {
            wk::LatticeConfig cfg;
            cfg.baseline = false;
            cfg.n_words = 5;
            cfg.echo_shadow = true;
            cfg.echo_win_max = 0.22;
            cfg.echo_wave_thr = 0.90;
            cfg.phase0 = true;
            wk::LatticeRunner r(cfg);
            if (ortho) r.set_ortho(true);  // allocation happens here, before the loop
            if (agg) r.set_event_hook((wk::WkEventHook)stress_hook, agg);
            const size_t total_hops = (size_t)std::llround(seconds * 100.0);
            const uint64_t a0 = g_allocs.load(std::memory_order_relaxed);
            const auto t0 = std::chrono::steady_clock::now();
            for (size_t h = 0; h < total_hops; ++h) {
                const size_t lh = h % loop_hops;
                r.step(loop.pcm.data(), lh * (size_t)wk::kHop);
            }
            if (ortho) r.flush_ortho();
            const auto t1 = std::chrono::steady_clock::now();
            const uint64_t a1 = g_allocs.load(std::memory_order_relaxed);
            r.finalize();
            *accepted = r.metrics().accepted;
            *overflow = r.theta_overflow();
            *allocs = a1 - a0;
            if (elapsed_s) *elapsed_s = std::chrono::duration<double>(t1 - t0).count();
            if (ortho) {
                // token count == accepted (all delivered)
                if (r.ortho_count() != r.metrics().accepted) *allocs += 1;  // reuse as failure marker
            }
        };

        int64_t acc_off = 0, acc_on = 0, ov_off = 0, ov_on = 0;
        uint64_t al_off = 0, al_on = 0;
        double el_off = 0.0, el_on = 0.0;
        StressAgg agg;
        run(600.0, false, &acc_off, &ov_off, &al_off, nullptr, &el_off);
        run(600.0, true, &acc_on, &ov_on, &al_on, &agg, &el_on);
        check(al_on == 0, "600 s ortho ON: zero heap allocations inside steps");
        check(ov_on == 0, "600 s ortho ON: theta overflow 0");
        check(acc_on == acc_off && acc_on > 0, "600 s ortho ON: accepted count identical to OFF");
        check(agg.syl == acc_on && agg.syl_valid == agg.syl, "600 s ortho ON: every syllable token valid");
        check(agg.other == agg.other_zero, "600 s ortho ON: every non-syllable event carries zero token");
        check(agg.order_bad == 0, "600 s ortho ON: event times never go backwards (held queue order)");
        std::printf("  600 s: accepted=%lld (off %lld) ortho_tokens=%lld allocs=%llu overflow=%lld "
                    "elapsed=%.2fs (%.0fx) events=%lld\n",
                    (long long)acc_on, (long long)acc_off, (long long)agg.syl_valid, (unsigned long long)al_on,
                    (long long)ov_on, el_on, 600.0 / (el_on > 0 ? el_on : 1.0), (long long)(agg.syl + agg.other));

        int64_t a3_off = 0, a3_on = 0, o3_off = 0, o3_on = 0;
        uint64_t al3_off = 0, al3_on = 0;
        double el3_off = 0.0, el3_on = 0.0;
        StressAgg agg3;
        run(3600.0, false, &a3_off, &o3_off, &al3_off, nullptr, &el3_off);
        run(3600.0, true, &a3_on, &o3_on, &al3_on, &agg3, &el3_on);
        check(al3_on == 0, "3,600 s ortho ON: zero heap allocations inside steps");
        check(o3_on == 0, "3,600 s ortho ON: theta overflow 0");
        check(a3_on == a3_off && a3_on == 4909, "3,600 s ortho ON: accepted 4,909 (identical to OFF)");
        check(agg3.syl == a3_on && agg3.syl_valid == agg3.syl, "3,600 s ortho ON: every syllable token valid");
        check(agg3.order_bad == 0, "3,600 s ortho ON: event times never go backwards");
        check(el3_on > 0.0 && 3600.0 / el3_on >= 10.0, "3,600 s ortho ON: at least 10x real time");
        std::printf("  3,600 s: accepted=%lld (off %lld) tokens=%lld allocs=%llu overflow=%lld "
                    "elapsed=%.2fs (%.0fx realtime, off %.2fs)\n",
                    (long long)a3_on, (long long)a3_off, (long long)agg3.syl_valid, (unsigned long long)al3_on,
                    (long long)o3_on, el3_on, 3600.0 / (el3_on > 0 ? el3_on : 1.0), el3_off);
    }

    std::printf("wk_ortho_token_contract_test: checks=%d failed=%d -> %s\n", g_checks, g_failed,
                g_failed == 0 ? "PASS" : "FAIL");
    return g_failed == 0 ? 0 : 1;
}
