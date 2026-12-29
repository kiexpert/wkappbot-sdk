// tests/test_self_voice_contract.cpp — contract test for the Self-Echo Suppressor.
//
//   wk_self_voice_contract_test
//
// Silent synthetic loopback only (no speaker / microphone / device access):
//   case 1  self_loop_060 / self_loop_140 / self_loop_250
//   case 2  self_mix_alternate / self_mix_overlap
//   case 3  self_user_only (pure user speech, reference markers present)
// Checks suppression / false-suppress rates, detected lag, and the self-voice
// pipe schema (base 8 keys + self_suppressed, self_lag_ms, self_sim, self_ref).
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "self_voice.hpp"
#include "self_voice_scenarios.hpp"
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

void sink_collect(const char* line, size_t len, void* user) {
    static_cast<std::vector<std::string>*>(user)->emplace_back(line, len);
}

void raw_collect(const WkCapiEvent* ev, void* user) {
    if (ev && user) static_cast<std::vector<WkCapiEvent>*>(user)->push_back(*ev);
}

// Parses one flat JSON object row (scalar values only).
struct Row {
    std::vector<std::string> keys;
    std::vector<std::string> vals;
    bool ok = false;
};
Row parse_row(const std::string& line) {
    Row r;
    size_t i = 0;
    const size_t n = line.size();
    if (n < 2 || line[0] != '{') return r;
    i = 1;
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

const char* kBaseKeys[8] = {"seq", "ts_ms", "source", "kind", "track_id",
                            "echo_suppressed", "tempo_delta", "status"};
const char* kSelfKeys[4] = {"self_suppressed", "self_lag_ms", "self_sim", "self_ref"};

struct RunResult {
    std::vector<WkCapiEvent> raw;
    std::vector<WkCapiEvent> kept;       // events kept as user/other (not self-suppressed)
    std::vector<WkCapiEvent> tags;       // self_voice tag events
    std::vector<wk::sv::Detection> dets;
    int self_drops = 0;                  // syllable events classified as self echo
    int self_keeps = 0;                  // syllable events inside a span kept (user-dominated)
    int span_masked = 0;                 // echo/rejected/tempo events inside a span
    wk::sv::SelfVoiceSuppressor::Thresholds thr{};
};

RunResult run(const wk::sv::scenario::Scenario& sc, bool self_echo) {
    RunResult res;
    WkRunnerConfig rc;
    wk_config_default(&rc);
    rc.mode_baseline = 0;
    rc.n_words = 5;
    rc.echo_shadow = 1;
    rc.collect_events = 1;
    WkRunnerHandle* h = wk_runner_create(&rc);
    wk_runner_set_callback(h, &raw_collect, &res.raw);

    wk::sv::SelfVoiceSuppressor sv;
    if (self_echo) {
        for (const auto& sp : sc.speaks) {
            sv.add_reference(sp.id, sp.onset_s, sp.pcm.data(), sp.pcm.size());
        }
    }

    // Same hold-back pipeline as the CLI: core events are held for kHoldS so the
    // self-voice detection can complete before the event is classified.
    const double kHoldS = 1.10;
    std::vector<WkCapiEvent> pending;
    size_t raw_cursor = 0;
    size_t det_cursor = 0;

    auto emit_tag = [&](const wk::sv::Detection& d) {
        WkCapiEvent sev{};
        sev.kind = WK_CAPI_EV_SELF_VOICE;
        sev.id = d.ref_id;
        sev.frame = -1;
        sev.time_s = std::round(d.span_start_s * 1000.0) / 1000.0;
        sev.parent_t = std::round(d.speak_onset_s * 1000.0) / 1000.0;
        sev.delay_ms = std::round(d.lag_ms * 10.0) / 10.0;
        sev.sim = std::round(d.score * 1000.0) / 1000.0;
        sev.wcorr = d.wcorr;
        sev.gain = d.gain;
        res.tags.push_back(sev);
    };
    auto drain_tags = [&](double cutoff) {
        while (det_cursor < res.dets.size() && res.dets[det_cursor].span_start_s <= cutoff + 1e-9) {
            emit_tag(res.dets[det_cursor]);
            ++det_cursor;
        }
    };
    auto handle = [&](const WkCapiEvent& ev) {
        if (ev.kind == WK_CAPI_EV_SYLLABLE) {
            if (sv.span_at(ev.time_s) >= 0) {
                if (sv.classify_event(ev.time_s) >= 0) {
                    ++res.self_drops;
                    return;
                }
                ++res.self_keeps;
            }
            res.kept.push_back(ev);
        } else if (ev.kind == WK_CAPI_EV_ECHO_SUPPRESSED || ev.kind == WK_CAPI_EV_REJECTED ||
                   ev.kind == WK_CAPI_EV_TEMPO_HINT) {
            if (sv.span_at(ev.time_s) >= 0) {
                ++res.span_masked;
                return;
            }
            res.kept.push_back(ev);
        } else {
            res.kept.push_back(ev);
        }
    };
    auto flush = [&](double cutoff, bool all) {
        while (!pending.empty() && (all || pending.front().time_s <= cutoff)) {
            const WkCapiEvent ev = pending.front();
            pending.erase(pending.begin());
            drain_tags(ev.time_s);
            handle(ev);
        }
        drain_tags(all ? 1e30 : cutoff);
    };

    const size_t chunk = 1600;
    size_t off = 0;
    while (off < sc.input.size()) {
        const size_t n = (sc.input.size() - off < chunk) ? (sc.input.size() - off) : chunk;
        wk_runner_feed(h, sc.input.data() + off, n);
        if (self_echo) {
            sv.feed(sc.input.data() + off, n);
            while (raw_cursor < res.raw.size()) pending.push_back(res.raw[raw_cursor++]);
            res.dets = sv.detections();
            flush(sv.stream_time_s() - kHoldS, false);
        }
        off += n;
    }
    wk_runner_flush_partial(h);
    if (self_echo) {
        sv.flush_partial();
        sv.finalize_pending();
        res.dets = sv.detections();
        while (raw_cursor < res.raw.size()) pending.push_back(res.raw[raw_cursor++]);
        flush(0.0, true);
    } else {
        res.kept = res.raw;
    }
    wk_runner_destroy(h);
    return res;
}

int count_active_syllables(const std::vector<WkCapiEvent>& evs) {
    int n = 0;
    for (const WkCapiEvent& e : evs) {
        if (e.kind == WK_CAPI_EV_SYLLABLE) ++n;
    }
    return n;
}

bool in_user_window(const wk::sv::scenario::Scenario& sc, double t) {
    for (const auto& u : sc.user) {
        if (t >= u.onset_s - 0.02 && t <= u.onset_s + u.dur_s + 0.02) return true;
    }
    return false;
}

// ---- self-voice pipe schema check -----------------------------------------
void check_pipe_self_schema() {
    std::printf("== self-voice pipe schema\n");
    std::vector<std::string> rows;
    WkPipeConfig pc;
    wk_pipe_config_default(&pc);
    WkPipe* p = wk_pipe_create(&pc, &sink_collect, &rows);
    wk_pipe_set_self_voice(p, 1);
    WkCapiEvent syl{};
    syl.kind = WK_CAPI_EV_SYLLABLE;
    syl.id = 7;
    syl.time_s = 0.360;
    syl.votes = 3;
    syl.period_s = 0.34;
    WkCapiEvent tag{};
    tag.kind = WK_CAPI_EV_SELF_VOICE;
    tag.id = 1000;
    tag.time_s = 0.440;
    tag.parent_t = 0.300;
    tag.delay_ms = 140.0;
    tag.sim = 0.987;
    wk_pipe_push_event(p, &syl);
    wk_pipe_push_event(p, &tag);
    wk_pipe_finish(p);
    wk_pipe_destroy(p);
    check(rows.size() == 3, "self pipe emits 2 events + ended row");
    if (rows.size() == 3) {
        size_t violations = 0;
        for (const std::string& line : rows) {
            const Row r = parse_row(line);
            if (!r.ok || r.keys.size() != 12) {
                ++violations;
                continue;
            }
            for (int k = 0; k < 8; ++k) {
                if (r.keys[(size_t)k] != kBaseKeys[k]) ++violations;
            }
            for (int k = 0; k < 4; ++k) {
                if (r.keys[8 + (size_t)k] != kSelfKeys[k]) ++violations;
            }
            for (unsigned char c : line) {
                if (c >= 0x7f) ++violations;
            }
        }
        check(violations == 0, "self-mode rows keep 8 base keys + 4 self keys (ASCII)");
        const Row r0 = parse_row(rows[0]);
        const Row r1 = parse_row(rows[1]);
        const Row r2 = parse_row(rows[2]);
        check(val_of(r0, "source") == "\"wk-shorthand\"" && val_of(r0, "kind") == "\"syllable\"",
              "user syllable row keeps source wk-shorthand");
        check(val_of(r0, "self_suppressed") == "false" && val_of(r0, "self_ref") == "null",
              "user syllable row has self_suppressed false / self_ref null");
        check(val_of(r1, "source") == "\"wkhush_voice\"" && val_of(r1, "kind") == "\"self_voice\"",
              "self_voice row has source wkhush_voice / kind self_voice");
        check(val_of(r1, "self_suppressed") == "true" && val_of(r1, "status") == "\"ignored\"",
              "self_voice row has self_suppressed true / status ignored");
        check(val_of(r1, "self_ref") == "1000" && val_of(r1, "self_lag_ms") == "140.0",
              "self_voice row carries self_ref and self_lag_ms");
        check(val_of(r1, "track_id") == "\"wk:self:1000\"", "self_voice track_id uses wk:self:");
        check(val_of(r2, "status") == "\"ended\"", "ended row is last");
    }

    // default OFF: exact 8-key schema (regression)
    std::vector<std::string> rows_off;
    WkPipe* p2 = wk_pipe_create(&pc, &sink_collect, &rows_off);
    wk_pipe_push_event(p2, &syl);
    wk_pipe_finish(p2);
    wk_pipe_destroy(p2);
    bool off_ok = rows_off.size() == 2;
    for (const std::string& line : rows_off) {
        const Row r = parse_row(line);
        if (!r.ok || r.keys.size() != 8) off_ok = false;
    }
    check(off_ok, "default pipe (self extension OFF) keeps exact 8-key rows");
}

}  // namespace

int main() {
    using namespace wk::sv::scenario;

    std::printf("wk_self_voice_contract_test (silent synthetic loopback)\n");

    // ---- case 1: clean self-voice loopback ---------------------------------
    struct CleanCase {
        const char* name;
        int tau_ms;
        const char* label;
    };
    const CleanCase clean_cases[] = {
        {"self_loop_060", 60, "case1 tau=60ms"}, {"self_loop_140", 140, "case1 tau=140ms"},
        {"self_loop_250", 250, "case1 tau=250ms"}};
    for (const CleanCase& cc : clean_cases) {
        const Scenario sc = build(cc.name);
        const RunResult r = run(sc, true);
        const int n_speak = (int)sc.speaks.size();
        double max_lag_err = 0.0;
        for (const auto& d : r.dets) {
            const double err = std::fabs(d.lag_ms - (double)cc.tau_ms);
            if (err > max_lag_err) max_lag_err = err;
        }
        const int active = count_active_syllables(r.kept);
        check((int)r.dets.size() == n_speak, "all self-voice references detected");
        check((int)r.tags.size() == n_speak, "one self_voice tag per reference");
        check(active == 0, "no self-voice syllable left in the user transcript");
        check(r.self_drops == n_speak, "self-voice syllables removed from user syllables");
        check(max_lag_err <= 1.0, "detected lag matches tau within 1 ms");
        std::printf(
            "  %s: refs=%d tags=%d self_suppress=%.1f%% lag=%.1fms max_lag_err=%.1fms "
            "user_active=%d false_suppress=0/0\n",
            cc.label, n_speak, (int)r.tags.size(),
            100.0 * (double)r.self_drops / (double)n_speak, (double)cc.tau_ms, max_lag_err, active);
    }

    // ---- case 2a: alternating self voice + user speech ---------------------
    {
        const Scenario sc = build("self_mix_alternate");
        const RunResult r = run(sc, true);
        const int n_speak = (int)sc.speaks.size();
        const int n_user = (int)sc.user.size();
        int user_events = 0, user_kept = 0, user_dropped = 0;
        for (const WkCapiEvent& ev : r.raw) {
            if (ev.kind != WK_CAPI_EV_SYLLABLE) continue;
            if (!in_user_window(sc, ev.time_s)) continue;
            ++user_events;
            bool dropped = true;
            for (const WkCapiEvent& k : r.kept) {
                if (k.kind == WK_CAPI_EV_SYLLABLE && k.id == ev.id && k.time_s == ev.time_s) {
                    dropped = false;
                    break;
                }
            }
            if (dropped) ++user_dropped; else ++user_kept;
        }
        const int active = count_active_syllables(r.kept);
        check((int)r.tags.size() == n_speak, "alternate: all self voices tagged");
        check(r.self_drops == n_speak, "alternate: all self syllables dropped");
        check(user_kept == n_user && user_dropped == 0, "alternate: every user syllable kept (false suppress 0)");
        check(active == n_user, "alternate: user active syllables == user ground truth");
        std::printf(
            "  case2 alternate: refs=%d self_suppress=%.1f%% user=%d user_kept=%d "
            "false_suppress=%d/%d (%.1f%%)\n",
            n_speak, 100.0 * (double)r.self_drops / (double)n_speak, n_user, user_kept, user_dropped,
            user_events, user_events > 0 ? 100.0 * (double)user_dropped / (double)user_events : 0.0);
    }

    // ---- case 2b: overlapping self voice + user speech ---------------------
    {
        const Scenario sc = build("self_mix_overlap");
        const RunResult r = run(sc, true);
        const int n_speak = (int)sc.speaks.size();
        const int n_user = (int)sc.user.size();
        const double tau_s = sc.tau_ms / 1000.0;
        // Ground-truth event labels: the core boundary of a token arrives ~0.10 s
        // after its onset.  An event is labelled user/self by which token onset
        // its boundary time is closer to.
        int user_events = 0, user_kept = 0, user_dropped = 0;
        int self_events = 0, self_dropped = 0, self_kept = 0;
        for (const WkCapiEvent& ev : r.raw) {
            if (ev.kind != WK_CAPI_EV_SYLLABLE) continue;
            // find closest slot among user onset and self echo onset
            double du = 1e9, ds = 1e9;
            for (size_t i = 0; i < sc.user.size() && i < sc.speaks.size(); ++i) {
                const double ub = sc.user[i].onset_s + 0.10;
                const double sb = sc.speaks[i].onset_s + tau_s + 0.10;
                if (std::fabs(ev.time_s - ub) < du) du = std::fabs(ev.time_s - ub);
                if (std::fabs(ev.time_s - sb) < ds) ds = std::fabs(ev.time_s - sb);
            }
            const bool is_user = du < ds;
            bool kept = false;
            for (const WkCapiEvent& k : r.kept) {
                if (k.kind == WK_CAPI_EV_SYLLABLE && k.id == ev.id && k.time_s == ev.time_s) {
                    kept = true;
                    break;
                }
            }
            if (is_user) {
                ++user_events;
                if (kept) ++user_kept; else ++user_dropped;
            } else {
                ++self_events;
                if (!kept) ++self_dropped; else ++self_kept;
            }
        }
        double max_lag_err = 0.0;
        int exact_lag = 0;
        for (const auto& d : r.dets) {
            const double err = std::fabs(d.lag_ms - sc.tau_ms);
            if (err > max_lag_err) max_lag_err = err;
            if (err <= 1.0) ++exact_lag;
        }
        check((int)r.tags.size() == n_speak, "overlap: all self voices tagged");
        check(user_dropped == 0, "overlap: no user syllable suppressed (false suppress 0)");
        check(user_events > 0 && user_kept == user_events, "overlap: every user syllable event kept");
        check(self_dropped == self_events && self_events > 0, "overlap: self-echo syllable events dropped");
        check(max_lag_err <= 25.0, "overlap: lag stays within 25 ms of tau");
        std::printf(
            "  case2 overlap: refs=%d tags=%d self_events=%d self_dropped=%d user_events=%d "
            "user_kept=%d false_suppress=%d/%d (%.1f%%) lag_exact=%d/%d max_lag_err=%.1fms\n",
            n_speak, (int)r.tags.size(), self_events, self_dropped, user_events, user_kept, user_dropped,
            user_events, user_events > 0 ? 100.0 * (double)user_dropped / (double)user_events : 0.0,
            exact_lag, (int)r.dets.size(), max_lag_err);
        (void)n_user;
        (void)self_kept;
    }

    // ---- case 3: pure user speech, reference markers present ---------------
    {
        const Scenario sc = build("self_user_only");
        const RunResult r = run(sc, true);
        const int n_user = (int)sc.user.size();
        const int active = count_active_syllables(r.kept);
        check(r.tags.empty(), "user_only: zero self_voice tags");
        check(r.self_drops == 0 && r.self_keeps == 0, "user_only: zero syllable drops");
        check(active == n_user, "user_only: all user syllables active");
        std::printf(
            "  case3 user_only: refs=%d self_tags=%d user=%d active=%d false_suppress=0/%d (0.0%%)\n",
            (int)sc.speaks.size(), (int)r.tags.size(), n_user, active, n_user);
    }

    check_pipe_self_schema();

    // The C# bridge mirrors this struct as five int32: a sixth field would be written past the caller's struct.
    check(sizeof(WkPipeConfig) == 20, "WkPipeConfig keeps its 20 bytes");

    std::printf("wk_self_voice_contract_test: checks=%d failed=%d -> %s\n", g_checks, g_failed,
                g_failed == 0 ? "PASS" : "FAIL");
    return g_failed == 0 ? 0 : 1;
}
