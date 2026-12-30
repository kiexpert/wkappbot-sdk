// tests/test_pipe_contract.cpp — contract test for the NDJSON pipe (schema v1).
//
//   wk_pipe_contract_test [--dir <folder with train_clean.raw, vowel_a170.raw, train_tau140.raw>]
//
// Without --dir only the in-memory event mapping unit checks run.
// With --dir each synthetic sample is replayed through the C ABI:
//   (a) default path (no pipe) — callback event counts
//   (b) callback + pipe            — callback counts unchanged, NDJSON row counts match
//   (c) pipe only (no callback)    — same rows, proving the pipe works unattended
// and every emitted row is validated against the eight-key contract.
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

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

bool load_raw(const std::string& path, std::vector<int16_t>& out) {
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) return false;
    out.clear();
    int16_t buf[4096];
    size_t n;
    while ((n = std::fread(buf, sizeof(int16_t), 4096, f)) > 0) out.insert(out.end(), buf, buf + n);
    std::fclose(f);
    return !out.empty();
}

void sink_collect(const char* line, size_t len, void* user) {
    static_cast<std::vector<std::string>*>(user)->emplace_back(line, len);
}

// ---- tiny field reader for the flat schema rows ----------------------------
std::string field_raw(const std::string& line, const char* key) {
    const std::string pat = std::string("\"") + key + "\":";
    const size_t at = line.find(pat);
    if (at == std::string::npos) return "<missing>";
    size_t i = at + pat.size();
    if (i >= line.size()) return "<missing>";
    if (line[i] == '"') {
        const size_t end = line.find('"', i + 1);
        if (end == std::string::npos) return "<missing>";
        return line.substr(i, end - i + 1);
    }
    size_t end = i;
    while (end < line.size() && line[end] != ',' && line[end] != '}') ++end;
    return line.substr(i, end - i);
}

long long field_int(const std::string& line, const char* key) {
    const std::string v = field_raw(line, key);
    return std::strtoll(v.c_str(), nullptr, 10);
}

double field_double(const std::string& line, const char* key) {
    const std::string v = field_raw(line, key);
    return std::strtod(v.c_str(), nullptr);
}

std::string field_string(const std::string& line, const char* key) {
    const std::string v = field_raw(line, key);
    if (v.size() >= 2 && v.front() == '"' && v.back() == '"') return v.substr(1, v.size() - 2);
    return v;
}

bool field_bool(const std::string& line, const char* key) { return field_raw(line, key) == "true"; }

// Lists the top-level keys of a flat object row; a nested object/array is invalid.
std::vector<std::string> parse_keys(const std::string& line, bool* flat) {
    std::vector<std::string> keys;
    *flat = true;
    size_t i = 0;
    if (i >= line.size() || line[i] != '{') { *flat = false; return keys; }
    ++i;
    while (i < line.size() && line[i] != '}') {
        if (line[i] == ',') { ++i; continue; }
        if (line[i] != '"') { *flat = false; break; }
        const size_t kend = line.find('"', i + 1);
        if (kend == std::string::npos) { *flat = false; break; }
        keys.push_back(line.substr(i + 1, kend - i - 1));
        i = kend + 1;
        if (i >= line.size() || line[i] != ':') { *flat = false; break; }
        ++i;
        if (i < line.size() && line[i] == '"') {
            const size_t vend = line.find('"', i + 1);
            if (vend == std::string::npos) { *flat = false; break; }
            i = vend + 1;
        } else {
            while (i < line.size() && line[i] != ',' && line[i] != '}') {
                if (line[i] == '{' || line[i] == '[') *flat = false;
                ++i;
            }
        }
    }
    return keys;
}

bool keys_exact(const std::vector<std::string>& keys) {
    static const char* kExpected[8] = {"seq", "ts_ms", "source", "kind", "track_id", "echo_suppressed", "tempo_delta", "status"};
    if (keys.size() != 8) return false;
    for (int i = 0; i < 8; ++i) {
        if (keys[(size_t)i] != kExpected[i]) return false;
    }
    return true;
}

bool track_id_ok(const std::string& v) {
    if (v == "null") return true;
    if (v.rfind("\"wk:syl:", 0) != 0) return false;
    if (v.back() != '"') return false;
    const size_t first = 8;
    if (first >= v.size() - 1) return false;
    for (size_t i = first; i + 1 < v.size(); ++i) {
        if (v[i] < '0' || v[i] > '9') return false;
    }
    return true;
}

struct Checked {
    int rows = 0;
    int syl = 0;
    int rej = 0;
    int echo = 0;
    int tempo = 0;
    int ended = 0;
    int violations = 0;
    int max_line = 0;
};

// Validates one NDJSON row against the eight-key live-row contract.
bool validate_row(const std::string& line, Checked& c) {
    bool ok = true;
    if (line.empty() || line.back() != '\n') ok = false;
    bool flat = true;
    const std::vector<std::string> keys = parse_keys(line, &flat);
    if (!flat || !keys_exact(keys)) ok = false;
    // Privacy: only fixed/generated ASCII tokens — no path, file, address or text.
    for (unsigned char ch : line) {
        if (ch >= 0x7f) ok = false;
    }
    if (line.find('/') != std::string::npos || line.find('\\') != std::string::npos || line.find('@') != std::string::npos ||
        line.find(".raw") != std::string::npos || line.find(".wav") != std::string::npos)
        ok = false;

    if (field_string(line, "source") != "wk-shorthand") ok = false;
    const std::string kind = field_string(line, "kind");
    const std::string status = field_string(line, "status");
    const bool echo_flag = field_bool(line, "echo_suppressed");
    const double delta = field_double(line, "tempo_delta");
    const std::string track = field_raw(line, "track_id");
    if (!track_id_ok(track)) ok = false;
    if (field_int(line, "seq") < 0 || field_int(line, "ts_ms") < 0) ok = false;

    if (kind == "syllable") {
        ++c.syl;
        if (!(status == "active" || status == "ended")) ok = false;
        if (echo_flag) ok = false;
        if (delta != 0.0) ok = false;
        if (track == "null") ok = false;
        if (status == "ended") ++c.ended;
    } else if (kind == "rejected") {
        ++c.rej;
        if (status != "ignored" || echo_flag || delta != 0.0) ok = false;
        if (track == "null") ok = false;
    } else if (kind == "echo_suppressed") {
        ++c.echo;
        if (status != "ignored" || !echo_flag || delta != 0.0) ok = false;
    } else if (kind == "tempo_hint") {
        ++c.tempo;
        if (status != "active" || echo_flag || delta == 0.0) ok = false;
        if (track != "null") ok = false;
    } else {
        ok = false;
    }
    if ((int)line.size() > c.max_line) c.max_line = (int)line.size();
    ++c.rows;
    if (!ok) ++c.violations;
    return ok;
}

// ---- in-memory mapping unit checks -----------------------------------------
bool unit_mapping() {
    std::printf("== unit: WkCapiEvent -> NDJSON row mapping\n");
    const int before = g_failed;
    std::vector<std::string> lines;
    WkPipeConfig pc;
    wk_pipe_config_default(&pc);
    WkPipe* p = wk_pipe_create(&pc, &sink_collect, &lines);
    check(wk_pipe_schema_version() == 1, "schema version 1");
    check(std::strcmp(wk_pipe_source_id(), "wk-shorthand") == 0, "source id");

    WkCapiEvent syl{};
    syl.kind = WK_CAPI_EV_SYLLABLE;
    syl.id = 7;
    syl.time_s = 0.123;
    check(wk_pipe_push_event(p, &syl) == 1, "syllable row emitted");
    check(lines.size() == 1, "one line after syllable");
    check(lines[0] ==
              "{\"seq\":0,\"ts_ms\":123,\"source\":\"wk-shorthand\",\"kind\":\"syllable\","
              "\"track_id\":\"wk:syl:7\",\"echo_suppressed\":false,\"tempo_delta\":0.000,\"status\":\"active\"}\n",
          "exact syllable row text");

    WkCapiEvent rej{};
    rej.kind = WK_CAPI_EV_REJECTED;
    rej.id = 8;
    rej.time_s = 0.223;
    check(wk_pipe_push_event(p, &rej) == 1, "rejected row emitted");
    check(field_string(lines[1], "kind") == "rejected", "rejected kind");
    check(field_string(lines[1], "status") == "ignored", "rejected status ignored");
    check(field_string(lines[1], "track_id") == "wk:syl:8", "rejected track id");
    check(field_int(lines[1], "seq") == 1, "seq increments");

    WkCapiEvent echo{};
    echo.kind = WK_CAPI_EV_ECHO_SUPPRESSED;
    echo.time_s = 0.343;
    echo.parent_t = 0.123;
    check(wk_pipe_push_event(p, &echo) == 1, "echo row emitted");
    check(field_bool(lines[2], "echo_suppressed"), "echo flag true");
    check(field_string(lines[2], "track_id") == "wk:syl:7", "echo resolves parent track id");
    check(field_string(lines[2], "status") == "ignored", "echo status ignored");

    WkCapiEvent hint{};
    hint.kind = WK_CAPI_EV_TEMPO_HINT;
    hint.time_s = 0.500;
    hint.ratio_est = 1.5;
    hint.direction = 1;
    check(wk_pipe_push_event(p, &hint) == 1, "tempo hint row emitted");
    check(field_string(lines[3], "kind") == "tempo_hint", "tempo kind");
    check(std::fabs(field_double(lines[3], "tempo_delta") - 0.5) < 1e-9, "tempo delta +0.500");
    check(field_raw(lines[3], "track_id") == "null", "tempo hint track null");
    check(field_string(lines[3], "status") == "active", "tempo hint status active");

    hint.time_s = 0.700;
    hint.ratio_est = 0.7;
    hint.direction = -1;
    check(wk_pipe_push_event(p, &hint) == 1, "negative tempo hint emitted");
    check(std::fabs(field_double(lines[4], "tempo_delta") + 0.3) < 1e-9, "tempo delta -0.300");

    // Echo whose parent is not in the ring: still emitted, track_id null.
    WkCapiEvent lonely{};
    lonely.kind = WK_CAPI_EV_ECHO_SUPPRESSED;
    lonely.time_s = 9.0;
    lonely.parent_t = 8.0;
    check(wk_pipe_push_event(p, &lonely) == 1, "unresolved echo emitted");
    check(field_raw(lines[5], "track_id") == "null", "unresolved echo track null");

    // Terminal row.
    check(wk_pipe_finish(p) == 1, "finish emits ended row");
    check(lines.size() == 7, "ended row appended");
    check(field_string(lines[6], "status") == "ended", "ended status");
    check(field_string(lines[6], "track_id") == "wk:syl:7", "ended keeps last accepted track");
    check(field_int(lines[6], "ts_ms") == 9000, "ended ts equals last ts");
    check(wk_pipe_finish(p) == 0, "second finish is a no-op");
    check(wk_pipe_rows_emitted(p) == 7, "emitted counter");
    check(wk_pipe_push_event(p, &syl) == 0, "late syllable after finish ignored");
    check(wk_pipe_push_event(p, &rej) == 0, "late rejection after finish ignored");
    check(wk_pipe_push_event(p, &echo) == 0, "late echo after finish ignored");
    check(wk_pipe_push_event(p, &hint) == 0, "late tempo after finish ignored");
    check(lines.size() == 7 && wk_pipe_rows_emitted(p) == 7 && wk_pipe_rows_filtered(p) == 0, "closed counters unchanged");
    check(wk_pipe_finish(p) == 0, "late push cannot reopen closed stream");

    // Reset starts a new stream.
    wk_pipe_reset(p);
    lines.clear();
    check(wk_pipe_push_event(p, &syl) == 1, "push after reset");
    check(field_int(lines[0], "seq") == 0, "seq restarts at 0 after reset");

    // Filter flags.
    wk_pipe_reset(p);
    lines.clear();
    WkPipeConfig filtered = pc;
    filtered.emit_rejected = 0;
    filtered.emit_echo = 0;
    wk_pipe_destroy(p);
    p = wk_pipe_create(&filtered, &sink_collect, &lines);
    wk_pipe_push_event(p, &syl);
    check(wk_pipe_push_event(p, &rej) == 0, "rejected filtered");
    check(wk_pipe_push_event(p, &echo) == 0, "echo filtered");
    check(lines.size() == 1, "filtered events emit no row");
    check(wk_pipe_rows_filtered(p) == 2, "filtered counter");
    wk_pipe_destroy(p);

    // Empty stream finish: no ended row without an accepted syllable.
    lines.clear();
    WkPipeConfig only = pc;
    WkPipe* q = wk_pipe_create(&only, &sink_collect, &lines);
    check(wk_pipe_finish(q) == 0, "empty stream finish emits nothing");
    check(wk_pipe_push_event(q, &syl) == 0, "empty finished stream stays closed");
    check(lines.empty() && wk_pipe_rows_emitted(q) == 0, "empty closed stream emits nothing");
    wk_pipe_reset(q);
    check(wk_pipe_push_event(q, &syl) == 1, "reset reopens empty finished stream");
    wk_pipe_destroy(q);

    return g_failed == before;
}

// ---- runner-level checks on one synthetic sample ----------------------------
struct CbCounts {
    int syl = 0;
    int echo = 0;
    int rej = 0;
    int tempo = 0;
    int total = 0;
};

void cb_count(const WkCapiEvent* ev, void* user) {
    CbCounts* c = static_cast<CbCounts*>(user);
    ++c->total;
    switch (ev->kind) {
        case WK_CAPI_EV_SYLLABLE: ++c->syl; break;
        case WK_CAPI_EV_ECHO_SUPPRESSED: ++c->echo; break;
        case WK_CAPI_EV_REJECTED: ++c->rej; break;
        case WK_CAPI_EV_TEMPO_HINT: ++c->tempo; break;
        default: break;
    }
}

struct RunResult {
    CbCounts cb;
    Checked rows;
    std::vector<std::string> lines;
    bool ok = true;
};

RunResult run_sample(const std::vector<int16_t>& pcm, bool use_cb, bool use_pipe, bool attach_callback_only) {
    RunResult r;
    WkRunnerConfig rc;
    wk_config_default(&rc);
    rc.mode_baseline = 0;
    rc.n_words = 5;
    rc.echo_shadow = 1;
    rc.collect_events = 1;
    WkRunnerHandle* h = wk_runner_create(&rc);
    if (!h) { r.ok = false; return r; }
    if (use_cb) wk_runner_set_callback(h, &cb_count, &r.cb);
    if (use_pipe) {
        WkPipeConfig pc;
        wk_pipe_config_default(&pc);
        r.ok = wk_runner_enable_pipe(h, &pc, &sink_collect, &r.lines) == 1;
    }
    (void)attach_callback_only;
    const size_t chunk = 4096;
    for (size_t off = 0; off < pcm.size(); off += chunk) {
        const size_t n = (pcm.size() - off < chunk) ? (pcm.size() - off) : chunk;
        wk_runner_feed(h, pcm.data() + off, n);
    }
    wk_runner_flush_partial(h);
    wk_runner_finish_pipe(h);
    wk_runner_destroy(h);
    return r;
}

bool verify_rows(RunResult& r, const char* name) {
    const int before = g_failed;
    long long prev_seq = -1;
    long long prev_ts = -1;
    for (const std::string& line : r.lines) {
        validate_row(line, r.rows);
        const long long seq = field_int(line, "seq");
        const long long ts = field_int(line, "ts_ms");
        if (seq != prev_seq + 1) check(false, "seq strictly +1");
        if (ts < prev_ts) check(false, "ts_ms non-decreasing");
        prev_seq = seq;
        prev_ts = ts;
    }
    check(r.rows.violations == 0, "zero schema violations");
    std::printf("  %-13s rows=%d syl=%d rej=%d echo=%d tempo=%d ended=%d violations=%d max_line=%d\n",
                name, r.rows.rows, r.rows.syl, r.rows.rej, r.rows.echo, r.rows.tempo, r.rows.ended,
                r.rows.violations, r.rows.max_line);
    return g_failed == before;
}

bool sample_checks(const std::string& dir) {
    struct Sample {
        const char* name;
        int expect_syl;   // active syllable rows (24 for train_clean / train_tau140, 1 for vowel_a170)
        int expect_rej;
        int expect_echo;
        int expect_tempo;
    };
    const Sample samples[] = {
        {"train_clean", 24, 0, 0, 0},
        {"vowel_a170", 1, 11, 0, 0},
        {"train_tau140", 24, 0, 17, 2},
    };
    bool all = true;
    for (const Sample& s : samples) {
        std::printf("== runner: %s (lattice5_echo_on)\n", s.name);
        const int before_sample = g_failed;
        std::vector<int16_t> pcm;
        const std::string path = dir + "/" + s.name + ".raw";
        if (!load_raw(path, pcm)) {
            std::printf("  FAIL: cannot read %s\n", path.c_str());
            ++g_failed;
            all = false;
            continue;
        }
        // (a) default OFF: callback only, no pipe attached.
        RunResult off = run_sample(pcm, true, false, true);
        check(off.ok, "default-off runner ok");
        check(off.lines.empty(), "default-off emits no pipe rows");
        check(wk_pipe_source_id() != nullptr, "source id readable");

        // (b) callback + pipe: callback counts unchanged, rows match event counts.
        RunResult both = run_sample(pcm, true, true, false);
        check(both.ok, "pipe enable ok");
        check(both.cb.total == off.cb.total, "callback total unchanged with pipe");
        check(both.cb.syl == off.cb.syl && both.cb.rej == off.cb.rej && both.cb.echo == off.cb.echo &&
                  both.cb.tempo == off.cb.tempo,
              "callback per-kind counts unchanged with pipe");
        verify_rows(both, s.name);
        check(both.rows.syl == both.cb.syl + 0 || both.rows.syl == both.cb.syl + 1, "syllable rows == accepted (+ended)");
        check(both.rows.syl - both.rows.ended == both.cb.syl, "active syllable rows == callback accepted");
        check(both.rows.rej == both.cb.rej, "rejected rows == callback rejected");
        check(both.rows.echo == both.cb.echo, "echo rows == callback echo");
        check(both.rows.tempo == both.cb.tempo, "tempo rows == callback tempo");
        check(both.rows.ended == 1, "exactly one ended row");
        check(both.rows.syl - both.rows.ended == s.expect_syl, "expected accepted count");
        check(both.rows.rej == s.expect_rej, "expected rejected count");
        check(both.rows.echo == s.expect_echo, "expected echo count");
        check(both.rows.tempo == s.expect_tempo, "expected tempo hint count");

        // (c) pipe only (no callback attached): identical row stream.
        RunResult pipe_only = run_sample(pcm, false, true, false);
        check(pipe_only.ok, "pipe-only run ok");
        check(pipe_only.lines == both.lines, "pipe rows identical without a callback");

        // Echo rows must reference an earlier accepted syllable's track id.
        {
            std::vector<std::string> seen_tracks;
            bool echo_ok = true;
            for (const std::string& line : both.lines) {
                const std::string kind = field_string(line, "kind");
                const std::string track = field_raw(line, "track_id");
                if (kind == "syllable" && field_string(line, "status") == "active") seen_tracks.push_back(track);
                if (kind == "echo_suppressed") {
                    bool found = track == "null";
                    for (const std::string& t : seen_tracks) if (t == track) found = true;
                    if (!found) echo_ok = false;
                }
            }
            check(echo_ok, "echo track ids resolve to earlier accepted syllables");
        }
        // Ended row closes the last accepted track.
        {
            const std::string& last = both.lines.back();
            check(field_string(last, "status") == "ended", "last row is ended");
            std::string last_track;
            for (const std::string& line : both.lines) {
                if (field_string(line, "kind") == "syllable" && field_string(line, "status") == "active")
                    last_track = field_raw(line, "track_id");
            }
            check(field_raw(last, "track_id") == last_track, "ended row carries last accepted track");
        }
        if (s.expect_tempo > 0) {
            bool pos = false, neg = false;
            for (const std::string& line : both.lines) {
                if (field_string(line, "kind") == "tempo_hint") {
                    const double d = field_double(line, "tempo_delta");
                    if (d > 0.0) pos = true;
                    if (d < 0.0) neg = true;
                }
            }
            check(pos, "tempo_hint positive delta present");
            check(neg, "tempo_hint negative delta present");
        }
        if (g_failed != before_sample) all = false;
    }
    return all;
}

}  // namespace

int main(int argc, char** argv) {
    std::string dir;
    for (int i = 1; i < argc; ++i) {
        if (std::strcmp(argv[i], "--dir") == 0 && i + 1 < argc) dir = argv[++i];
    }
    unit_mapping();
    if (!dir.empty()) sample_checks(dir);
    std::printf("wk_pipe_contract_test: checks=%d failed=%d -> %s\n", g_checks, g_failed,
                g_failed == 0 ? "PASS" : "FAIL");
    return g_failed == 0 ? 0 : 1;
}
