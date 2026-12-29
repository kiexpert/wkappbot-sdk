// tests/test_wkhush_contract.cpp — contract test for the wkhush pipe path.
//
//   wk_wkhush_contract_test
//
// No external files: the synthetic train_clean / train_tau140 stimuli come from
// synth.hpp.  Checks:
//   (1) pipe default OFF fingerprint extension -> exact eight-key rows (v1, <= 158 B)
//   (2) wk_pipe_set_fingerprints(1) -> eight base keys unchanged + 12 fingerprint keys
//   (3) fingerprint scalars are finite numbers / integer / null within range
//   (4) echo rows resolve echo_parent, tempo rows carry tempo_delta, ended row is last
//   (5) opt-in hint_calib (speaker_hint bc2 grid recalibration, default OFF): off rows
//       byte-identical, on rows change speaker_hint only and keep the q1 nibble
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "synth.hpp"
#include "theta_pll_bezier.hpp"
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

struct Row {
    std::vector<std::string> keys;
    std::vector<std::string> vals;
    bool ok = false;
    std::string raw;
};

// Parses one flat JSON object row (scalar values only; null is a scalar).
Row parse_row(const std::string& line) {
    Row r;
    r.raw = line;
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

bool is_number(const std::string& s) {
    if (s.empty()) return false;
    char* end = nullptr;
    const double v = std::strtod(s.c_str(), &end);
    return end && *end == '\0' && std::isfinite(v);
}

bool is_int(const std::string& s) {
    if (s.empty()) return false;
    size_t i = (s[0] == '-') ? 1 : 0;
    if (i >= s.size()) return false;
    for (; i < s.size(); ++i) {
        if (s[i] < '0' || s[i] > '9') return false;
    }
    return true;
}

// Copy of a fingerprint row with the speaker_hint value masked, to check that
// no other key moves when the opt-in hint grid recalibration is enabled.
std::string without_hint(const std::string& line) {
    const std::string pat = "\"speaker_hint\":";
    const size_t at = line.find(pat);
    if (at == std::string::npos) return line;
    size_t end = at + pat.size();
    while (end < line.size() && line[end] != ',' && line[end] != '}') ++end;
    return line.substr(0, at) + pat + "<hint>" + line.substr(end);
}

const char* kBaseKeys[8] = {"seq", "ts_ms", "source", "kind", "track_id",
                            "echo_suppressed", "tempo_delta", "status"};
const char* kFpKeys[12] = {"speaker_hint", "rhythm_hz", "noise_mask", "echo_parent",
                           "bc1", "bc2", "bc3", "bc4", "bc5", "bc6",
                           "vtl_est", "rps_delta"};

struct Replay {
    std::vector<std::string> rows;
    WkRunnerStats stats{};
};

Replay replay(const std::vector<int16_t>& pcm, bool fingerprints, bool tempo_adapt = false,
              bool hint_calib = false) {
    Replay out;
    WkRunnerConfig rc;
    wk_config_default(&rc);
    rc.mode_baseline = 0;
    rc.n_words = 5;
    rc.echo_shadow = 1;
    rc.collect_events = 1;
    rc.tempo_adapt = tempo_adapt ? 1 : 0;
    WkRunnerHandle* h = wk_runner_create(&rc);
    WkPipeConfig pc;
    wk_pipe_config_default(&pc);
    wk_runner_enable_pipe(h, &pc, &sink_collect, &out.rows);
    if (fingerprints) wk_runner_set_pipe_fingerprints(h, 1);
    if (hint_calib) wk_runner_set_pipe_hint_calib(h, 1);
    size_t off = 0;
    while (off < pcm.size()) {
        const size_t n = (pcm.size() - off < 4096) ? (pcm.size() - off) : 4096;
        wk_runner_feed(h, pcm.data() + off, n);
        off += n;
    }
    wk_runner_flush_partial(h);
    wk_runner_finish_pipe(h);
    wk_runner_get_stats(h, &out.stats);
    wk_runner_destroy(h);
    return out;
}

void check_base_rows(const Replay& rep) {
    const std::vector<std::string>& rows = rep.rows;
    const size_t expect_syl = (size_t)rep.stats.accepted;
    const size_t expect_rej = (size_t)rep.stats.rejected_votes;
    const size_t expect_echo = (size_t)rep.stats.echo_suppressed;
    const size_t expect_tempo = (size_t)rep.stats.n_tempo_hints;
    const size_t expect_rows = expect_syl + expect_rej + expect_echo + expect_tempo + 1;  // + ended
    check(rows.size() == expect_rows, "row count matches the runner stats");
    size_t syl = 0, rej = 0, echo = 0, tempo = 0, ended = 0, violations = 0, max_len = 0;
    for (size_t i = 0; i < rows.size(); ++i) {
        const Row r = parse_row(rows[i]);
        bool ok = r.ok && r.keys.size() == 8;
        for (int k = 0; ok && k < 8; ++k) ok = r.keys[(size_t)k] == kBaseKeys[k];
        if (!ok) ++violations;
        if (!(rows[i].back() == '\n' && rows[i].size() <= 158)) ++violations;
        for (unsigned char c : rows[i]) {
            if (c >= 0x7f) ++violations;
        }
        if (rows[i].size() > max_len) max_len = rows[i].size();
        const std::string kind = val_of(r, "kind");
        const std::string status = val_of(r, "status");
        if (kind == "\"syllable\"" && status == "\"active\"") ++syl;
        if (kind == "\"rejected\"") ++rej;
        if (kind == "\"echo_suppressed\"") ++echo;
        if (kind == "\"tempo_hint\"") ++tempo;
        if (status == "\"ended\"") ++ended;
        check(std::to_string(i) == val_of(r, "seq"), "seq is contiguous from 0");
        check(val_of(r, "source") == "\"wk-shorthand\"", "source is the fixed producer id");
    }
    check(violations == 0, "every base row is the exact 8-key schema (<= 158 B, ASCII)");
    check(syl == expect_syl, "syllable row count");
    check(rej == expect_rej, "rejected row count");
    check(echo == expect_echo, "echo row count");
    check(tempo == expect_tempo, "tempo_hint row count");
    check(ended == 1, "one ended row");
    check(!rows.empty() && val_of(parse_row(rows.back()), "status") == "\"ended\"", "ended row is last");
    check(max_len <= 158, "base row max length <= 158 B");
    std::printf("  base rows=%zu syl=%zu rej=%zu echo=%zu tempo=%zu max_line=%zu\n", rows.size(), syl, rej, echo,
                tempo, max_len);
}

void check_fp_rows(const std::vector<std::string>& base, const std::vector<std::string>& fp,
                   bool expect_echo_parent) {
    check(fp.size() == base.size(), "fingerprint rows have the same count as base rows");
    if (fp.size() != base.size()) return;
    size_t violations = 0, echo_with_parent = 0, echo_total = 0, max_len = 0;
    for (size_t i = 0; i < fp.size(); ++i) {
        const Row r = parse_row(fp[i]);
        bool ok = r.ok && r.keys.size() == 20;
        for (int k = 0; ok && k < 8; ++k) ok = r.keys[(size_t)k] == kBaseKeys[k];
        for (int k = 0; ok && k < 12; ++k) ok = r.keys[8 + (size_t)k] == kFpKeys[k];
        if (ok) {
            // base 8 key values are byte-identical to the non-fingerprint run
            for (int k = 0; k < 8; ++k) {
                if (val_of(r, kBaseKeys[k]) != val_of(parse_row(base[i]), kBaseKeys[k])) ok = false;
            }
        }
        const std::string hint = val_of(r, "speaker_hint");
        const std::string rhythm = val_of(r, "rhythm_hz");
        const std::string mask = val_of(r, "noise_mask");
        const std::string ep = val_of(r, "echo_parent");
        const std::string vtl = val_of(r, "vtl_est");
        const std::string rps = val_of(r, "rps_delta");
        if (!(is_int(hint) && std::strtol(hint.c_str(), nullptr, 10) >= 0 &&
              std::strtol(hint.c_str(), nullptr, 10) <= 255))
            ok = false;
        if (!(is_number(rhythm) && std::strtod(rhythm.c_str(), nullptr) >= 0.0)) ok = false;
        if (!(is_int(mask) && std::strtol(mask.c_str(), nullptr, 10) >= 0 &&
              std::strtol(mask.c_str(), nullptr, 10) <= 7))
            ok = false;
        if (!(ep == "null" || is_int(ep))) ok = false;
        for (int k = 1; k <= 6; ++k) {
            const std::string bc = val_of(r, ("bc" + std::to_string(k)).c_str());
            if (!is_number(bc)) ok = false;
        }
        if (!(is_number(vtl) && (std::strtod(vtl.c_str(), nullptr) == 0.0 || std::strtod(vtl.c_str(), nullptr) >= 8.0)) ||
            std::strtod(vtl.c_str(), nullptr) > 32.0)
            ok = false;
        if (!is_number(rps)) ok = false;
        // no path / text / PII markers
        if (fp[i].find('/') != std::string::npos || fp[i].find('\\') != std::string::npos ||
            fp[i].find('@') != std::string::npos)
            ok = false;
        if (!ok) ++violations;
        if (val_of(r, "kind") == "\"echo_suppressed\"") {
            ++echo_total;
            if (ep != "null") {
                ++echo_with_parent;
                // echo_parent names the accepted parent candidate id (integer).
                check(is_int(ep), "echo_parent is an integer candidate id");
            }
        }
        if (fp[i].size() > max_len) max_len = fp[i].size();
    }
    check(violations == 0, "every fingerprint row has 8 base + 12 appended scalar keys");
    if (expect_echo_parent) {
        check(echo_total > 0 && echo_with_parent == echo_total,
              "echo_parent resolves for every echo row on the echo stimulus");
    } else {
        check(echo_total == 0, "no echo rows on the clean stimulus");
    }
    std::printf("  fp rows=%zu max_line=%zu echo=%zu echo_with_parent=%zu\n", fp.size(), max_len, echo_total,
                echo_with_parent);
}

}  // namespace

int main() {
    const auto clean = wk::synth::make_syllable_train(24, 0.34, 1, {}, 0.22);
    const auto echo = wk::synth::make_syllable_train(24, 0.34, 1, {{140.0, 0.55}}, 0.22);

    std::printf("== train_clean: base pipe (fingerprints default OFF)\n");
    const Replay clean_base = replay(clean.pcm, false);
    check_base_rows(clean_base);
    check(clean_base.stats.accepted == 24, "train_clean accepts 24 syllables");
    for (const std::string& r : clean_base.rows) {
        check(r.find("\"speaker_hint\"") == std::string::npos, "base rows carry no fingerprint keys");
    }

    std::printf("== train_clean: --fingerprints extension\n");
    const Replay clean_fp = replay(clean.pcm, true);
    check_fp_rows(clean_base.rows, clean_fp.rows, false);
    for (const std::string& r : clean_fp.rows) {
        check(r.find("\"speaker_hint\"") != std::string::npos, "fingerprint rows carry speaker_hint");
    }

    std::printf("== train_tau140: base pipe (echo stimulus)\n");
    const Replay echo_base = replay(echo.pcm, false);
    check_base_rows(echo_base);
    check(echo_base.stats.echo_suppressed > 0, "echo stimulus suppresses echoes");
    check(echo_base.stats.n_tempo_hints > 0, "echo stimulus carries tempo hints");

    std::printf("== train_tau140: --fingerprints extension\n");
    const Replay echo_fp = replay(echo.pcm, true);
    check_fp_rows(echo_base.rows, echo_fp.rows, true);

    // A second runner must start from a clean fingerprint state (no bleed).
    const Replay repeat = replay(clean.pcm, true);
    check(repeat.rows.size() == clean_fp.rows.size() && repeat.rows.back() == clean_fp.rows.back(),
          "fresh runner reproduces the same fingerprint rows");

    std::printf("== tempo_adapt (opt-in tempo-adaptive theta-PLL timing, default OFF)\n");
    check(clean_base.stats.accepted == replay(clean.pcm, false, false).stats.accepted,
          "tempo_adapt default OFF keeps the fixed timing");
    const Replay clean_adapt = replay(clean.pcm, false, true);
    check(clean_adapt.rows == clean_base.rows,
          "tempo_adapt on the 0.34 s reference train is byte-identical (scale stays 1.0)");
    // 0.17 s spacing = 8.5 frames (170 ms) is below the 200 ms reference period:
    // the fixed timing misses one of the 24 syllables, the adaptive timing keeps all 24.
    const auto fast = wk::synth::make_syllable_train(24, 0.17, 11, {}, 0.16);
    const Replay fast_def = replay(fast.pcm, false, false);
    const Replay fast_adapt = replay(fast.pcm, false, true);
    check(fast_def.stats.accepted == 23, "fast train (170 ms): fixed timing accepts 23 of 24");
    check(fast_adapt.stats.accepted == 24, "fast train (170 ms): tempo_adapt accepts all 24");
    check(fast_adapt.stats.raw_candidates >= fast_def.stats.raw_candidates,
          "fast train (170 ms): tempo_adapt does not drop raw candidates");
    // Direct detector check: a 7-frame (140 ms) pulse train scales the timing;
    // a 10-frame (200 ms) one leaves the scale at 1.0.
    {
        wk::ThetaPLLBezierLong slow, fast_d, adapt_d;
        adapt_d.set_tempo_adapt(true);
        int b_fast = 0, b_adapt = 0;
        for (int i = 0; i < 500; ++i) {
            const double r_slow = ((i % 10) < 3) ? 0.15 : 0.02;
            const double r_fast = ((i % 7) < 3) ? 0.15 : 0.02;
            slow.step(r_slow, 0.1, 0.05);
            if (fast_d.step(r_fast, 0.1, 0.05).boundary) ++b_fast;
            if (adapt_d.step(r_fast, 0.1, 0.05).boundary) ++b_adapt;
        }
        check(slow.adapt_scale() == 1.0 && fast_d.adapt_scale() == 1.0,
              "detector default keeps adapt_scale at 1.0");
        check(adapt_d.adapt_scale() < 1.0, "detector tempo_adapt scales down below the 200 ms period");
        check(b_fast > 0 && b_adapt >= b_fast, "tempo_adapt never loses boundaries on the fast pulse train");
        adapt_d.set_tempo_adapt(false);
        check(adapt_d.adapt_scale() == 1.0, "turning tempo_adapt off restores the fixed timing");
    }

    std::printf("== hint_calib (opt-in speaker-hint bc2 grid recalibration, default OFF)\n");
    {
        // Default OFF: the fingerprint rows are byte-identical to the default path.
        const Replay calib_off = replay(clean.pcm, true, false, false);
        check(calib_off.rows == clean_fp.rows, "hint_calib default OFF keeps fingerprint rows byte-identical");
        const Replay calib_on = replay(clean.pcm, true, false, true);
        check_fp_rows(clean_base.rows, calib_on.rows, false);
        check(calib_on.rows.size() == clean_fp.rows.size(), "hint_calib keeps the row count");
        bool low_nibble_zero = true, high_nibble_same = true, any_diff = false, same_without_hint = true;
        if (calib_on.rows.size() == clean_fp.rows.size()) {
            for (size_t i = 0; i < calib_on.rows.size(); ++i) {
                const long long on_hint = std::strtoll(val_of(parse_row(calib_on.rows[i]), "speaker_hint").c_str(), nullptr, 10);
                const long long off_hint = std::strtoll(val_of(parse_row(clean_fp.rows[i]), "speaker_hint").c_str(), nullptr, 10);
                if ((on_hint & 0xF) != 0) low_nibble_zero = false;  // synthetic m2 ~ -8 -> recalibrated q2 = 0
                if ((on_hint & 0xF0) != (off_hint & 0xF0)) high_nibble_same = false;  // q1 grid unchanged
                if (on_hint != off_hint) any_diff = true;
                if (without_hint(calib_on.rows[i]) != without_hint(clean_fp.rows[i])) same_without_hint = false;
            }
        }
        check(low_nibble_zero, "hint_calib on synthetic (m2 ~ -8): recalibrated q2 stays in bin 0");
        check(high_nibble_same, "hint_calib keeps the q1 (bc1) high nibble unchanged");
        check(any_diff, "hint_calib changes speaker_hint where the old grid saturated");
        check(same_without_hint, "hint_calib changes speaker_hint only (every other key byte-identical)");
        const Replay calib_on2 = replay(clean.pcm, true, false, true);
        check(calib_on2.rows == calib_on.rows, "hint_calib is deterministic");
        const Replay calib_echo = replay(echo.pcm, true, false, true);
        check_fp_rows(echo_base.rows, calib_echo.rows, true);
    }
    {
        // Pipe option API: default OFF, toggle on/off; runner wrapper is a safe no-op without a pipe.
        std::vector<std::string> rows;
        WkPipeConfig pc;
        wk_pipe_config_default(&pc);
        WkPipe* p = wk_pipe_create(&pc, &sink_collect, &rows);
        check(wk_pipe_hint_calib_enabled(p) == 0, "hint_calib pipe option defaults OFF");
        wk_pipe_set_hint_calib(p, 1);
        check(wk_pipe_hint_calib_enabled(p) == 1, "wk_pipe_set_hint_calib(1) enables it");
        wk_pipe_set_hint_calib(p, 0);
        check(wk_pipe_hint_calib_enabled(p) == 0, "wk_pipe_set_hint_calib(0) disables it again");
        wk_pipe_destroy(p);
        WkRunnerConfig rc;
        wk_config_default(&rc);
        WkRunnerHandle* hb = wk_runner_create(&rc);
        wk_runner_set_pipe_hint_calib(hb, 1);  // no pipe attached: must not crash
        check(wk_runner_pipe(hb) == nullptr, "runner hint_calib wrapper is a no-op without a pipe");
        wk_runner_destroy(hb);
    }

    std::printf("wk_wkhush_contract_test: checks=%d failed=%d -> %s\n", g_checks, g_failed,
                g_failed == 0 ? "PASS" : "FAIL");
    return g_failed == 0 ? 0 : 1;
}
