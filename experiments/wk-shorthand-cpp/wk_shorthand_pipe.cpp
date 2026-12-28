// wk_shorthand_pipe.cpp — NDJSON pipe over WkCapiEvent (schema v1).
//
// One event -> one flat JSON line with exactly eight scalar keys:
//   seq, ts_ms, source, kind, track_id, echo_suppressed, tempo_delta, status
//
// Privacy: rows contain event numbers and two fixed/generated ASCII strings
// ("wk-shorthand", "wk:syl:<candidate-id>") only.  No PCM, no path, no text,
// no device or account identifier is ever copied into a row.
#include "wk_shorthand_pipe.h"

#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>

namespace {

constexpr int kRingSize = 64;

struct Retired {
    double time_s = 0.0;
    int64_t id = -1;
};

void append_u64(std::string& out, uint64_t v) {
    char buf[32];
    std::snprintf(buf, sizeof(buf), "%llu", (unsigned long long)v);
    out += buf;
}

void append_i64(std::string& out, int64_t v) {
    char buf[32];
    std::snprintf(buf, sizeof(buf), "%lld", (long long)v);
    out += buf;
}

// Minimal JSON string writer (all produced strings are ASCII; escapes for safety).
void append_json_string(std::string& out, const char* s) {
    out += '"';
    if (s) {
        for (const unsigned char* p = (const unsigned char*)s; *p; ++p) {
            const unsigned char c = *p;
            switch (c) {
                case '"': out += "\\\""; break;
                case '\\': out += "\\\\"; break;
                case '\b': out += "\\b"; break;
                case '\f': out += "\\f"; break;
                case '\n': out += "\\n"; break;
                case '\r': out += "\\r"; break;
                case '\t': out += "\\t"; break;
                default:
                    if (c < 0x20 || c >= 0x7f) {
                        char buf[8];
                        std::snprintf(buf, sizeof(buf), "\\u%04x", (unsigned)c);
                        out += buf;
                    } else {
                        out += (char)c;
                    }
            }
        }
    }
    out += '"';
}

void append_track_id(std::string& out, int64_t id) {
    // Provider-owned transient track id: candidate index from the runner.
    char buf[48];
    std::snprintf(buf, sizeof(buf), "wk:syl:%lld", (long long)id);
    append_json_string(out, buf);
}

}  // namespace

struct WkPipe {
    WkPipeConfig cfg{};
    WkPipeSink sink = nullptr;
    void* user = nullptr;

    uint64_t seq = 0;        // next row sequence (starts at 0)
    uint64_t emitted = 0;
    uint64_t filtered = 0;
    int64_t last_ts_ms = 0;
    int64_t last_track_id = -1;   // last accepted syllable candidate id
    int64_t last_rejected_ts = 0;
    bool has_syllable = false;
    bool finished = false;

    Retired ring[kRingSize]{};
    int ring_next = 0;
};

namespace {

void write_line(WkPipe* p, const std::string& line) {
    if (p->sink) {
        p->sink(line.c_str(), line.size(), p->user);
    } else {
        std::fwrite(line.data(), 1, line.size(), stdout);
        std::fflush(stdout);
    }
}

void emit_row(WkPipe* p, int64_t ts_ms, const char* kind, bool has_track, int64_t track_id,
              bool echo_suppressed, double tempo_delta, const char* status) {
    std::string line;
    line.reserve(160);
    line += "{\"seq\":";
    append_u64(line, p->seq);
    line += ",\"ts_ms\":";
    append_i64(line, ts_ms);
    line += ",\"source\":";
    append_json_string(line, WK_PIPE_SOURCE_ID);
    line += ",\"kind\":";
    append_json_string(line, kind);
    line += ",\"track_id\":";
    if (has_track) {
        append_track_id(line, track_id);
    } else {
        line += "null";
    }
    line += ",\"echo_suppressed\":";
    line += echo_suppressed ? "true" : "false";
    line += ",\"tempo_delta\":";
    {
        char buf[32];
        std::snprintf(buf, sizeof(buf), "%.3f", tempo_delta == 0.0 ? 0.0 : tempo_delta);
        for (char* c = buf; *c; ++c) if (*c == ',') *c = '.';  // a host locale must not break the JSON
        line += buf;
    }
    line += ",\"status\":";
    append_json_string(line, status);
    line += "}\n";

    write_line(p, line);
    ++p->seq;
    ++p->emitted;
    if (ts_ms > p->last_ts_ms) p->last_ts_ms = ts_ms;
}

void remember_syllable(WkPipe* p, double time_s, int64_t id) {
    p->ring[p->ring_next] = Retired{time_s, id};
    p->ring_next = (p->ring_next + 1) % kRingSize;
}

// Resolve the accepted syllable an echo-suppressed event points back to.
bool resolve_parent(const WkPipe* p, double parent_t, int64_t* out_id) {
    bool found = false;
    double best = 0.02;  // seconds; events are rounded to 1 ms
    for (int i = 0; i < kRingSize; ++i) {
        const Retired& r = p->ring[i];
        if (r.id < 0) continue;
        const double d = std::fabs(r.time_s - parent_t);
        if (d <= best) {
            best = d;
            *out_id = r.id;
            found = true;
        }
    }
    return found;
}

double round3(double x) {
    if (!std::isfinite(x)) return 0.0;
    const double r = std::round(x * 1000.0) / 1000.0;
    return r == 0.0 ? 0.0 : r;
}

int64_t to_ms(double time_s) {
    if (!std::isfinite(time_s) || time_s <= 0.0) return 0;
    return (int64_t)std::llround(time_s * 1000.0);
}

}  // namespace

extern "C" {

void wk_pipe_config_default(WkPipeConfig* cfg) {
    if (!cfg) return;
    cfg->emit_syllable = 1;
    cfg->emit_rejected = 1;
    cfg->emit_echo = 1;
    cfg->emit_tempo = 1;
    cfg->emit_ended = 1;
}

WkPipe* wk_pipe_create(const WkPipeConfig* cfg, WkPipeSink sink, void* user) {
    WkPipe* p = new WkPipe();
    if (cfg) {
        p->cfg = *cfg;
    } else {
        wk_pipe_config_default(&p->cfg);
    }
    p->sink = sink;
    p->user = user;
    return p;
}

void wk_pipe_destroy(WkPipe* p) { delete p; }

void wk_pipe_set_sink(WkPipe* p, WkPipeSink sink, void* user) {
    if (!p) return;
    p->sink = sink;
    p->user = user;
}

void wk_pipe_reset(WkPipe* p) {
    if (!p) return;
    p->seq = 0;
    p->emitted = 0;
    p->filtered = 0;
    p->last_ts_ms = 0;
    p->last_track_id = -1;
    p->last_rejected_ts = 0;
    p->has_syllable = false;
    p->finished = false;
    for (int i = 0; i < kRingSize; ++i) p->ring[i] = Retired{};
    p->ring_next = 0;
}

int wk_pipe_push_event(WkPipe* p, const WkCapiEvent* ev) {
    if (!p || !ev) return 0;
    int64_t ts_ms = to_ms(ev->time_s);
    if (ts_ms < p->last_ts_ms) ts_ms = p->last_ts_ms;  // rows never go back in time

    switch (ev->kind) {
        case WK_CAPI_EV_SYLLABLE: {
            if (!p->cfg.emit_syllable) { ++p->filtered; return 0; }
            const int64_t id = ev->id;
            emit_row(p, ts_ms, "syllable", true, id, false, 0.0, "active");
            remember_syllable(p, ev->time_s, id);
            p->last_track_id = id;
            p->has_syllable = true;
            return 1;
        }
        case WK_CAPI_EV_REJECTED: {
            if (!p->cfg.emit_rejected) { ++p->filtered; return 0; }
            emit_row(p, ts_ms, "rejected", true, ev->id, false, 0.0, "ignored");
            p->last_rejected_ts = ts_ms;
            return 1;
        }
        case WK_CAPI_EV_ECHO_SUPPRESSED: {
            if (!p->cfg.emit_echo) { ++p->filtered; return 0; }
            int64_t parent_id = -1;
            const bool has_parent = resolve_parent(p, ev->parent_t, &parent_id);
            emit_row(p, ts_ms, "echo_suppressed", has_parent, parent_id, true, 0.0, "ignored");
            return 1;
        }
        case WK_CAPI_EV_TEMPO_HINT: {
            if (!p->cfg.emit_tempo) { ++p->filtered; return 0; }
            // ratio_est = older_interval / recent_interval: > 1 means faster speech.
            const double delta = round3(ev->ratio_est - 1.0);
            emit_row(p, ts_ms, "tempo_hint", false, 0, false, delta, "active");
            return 1;
        }
        default:
            ++p->filtered;
            return 0;
    }
}

int wk_pipe_finish(WkPipe* p) {
    if (!p || p->finished) return 0;
    p->finished = true;
    if (!p->cfg.emit_ended || !p->has_syllable) return 0;
    emit_row(p, p->last_ts_ms, "syllable", p->last_track_id >= 0, p->last_track_id, false, 0.0, "ended");
    return 1;
}

uint64_t wk_pipe_rows_emitted(const WkPipe* p) { return p ? p->emitted : 0; }
uint64_t wk_pipe_rows_filtered(const WkPipe* p) { return p ? p->filtered : 0; }
int32_t wk_pipe_schema_version(void) { return WK_PIPE_SCHEMA_VERSION; }
const char* wk_pipe_source_id(void) { return WK_PIPE_SOURCE_ID; }

}  // extern "C"
