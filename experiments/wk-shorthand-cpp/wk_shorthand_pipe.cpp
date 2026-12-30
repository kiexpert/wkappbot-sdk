// wk_shorthand_pipe.cpp — NDJSON pipe over WkCapiEvent (schema v1).
//
// One event -> one flat JSON line with exactly eight scalar keys:
//   seq, ts_ms, source, kind, track_id, echo_suppressed, tempo_delta, status
//
// Opt-in fingerprint extension (wk_pipe_set_fingerprints, default OFF): when
// enabled the same eight keys stay in place and twelve scalar keys are appended
// (speaker_hint, rhythm_hz, noise_mask, echo_parent, bc1..bc6, vtl_est, rps_delta).
//
// Opt-in Syllable T-zero extension (wk_pipe_set_phase0, default OFF): appends
// t0_ms, ipc, mixed_guard, aligned_residual from the event-triggered onset FFT.
//
// Privacy: rows contain event numbers, two fixed/generated ASCII strings
// ("wk-shorthand", "wk:syl:<candidate-id>") and small scalar fingerprints only.
// No PCM, no path, no text, no device or account identifier is ever copied.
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

// Scalar fingerprint packet appended to a row when the extension is enabled.
struct FpOut {
    int speaker_hint = 0;
    double rhythm_hz = 0.0;
    int noise_mask = 0;
    bool has_echo_parent = false;
    int64_t echo_parent = -1;
    double bc[6] = {0.0, 0.0, 0.0, 0.0, 0.0, 0.0};
    double vtl_est = 0.0;
    double rps_delta = 0.0;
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

// Fixed-precision real with a '.' decimal point (a host locale must not break JSON).
void append_fixed(std::string& out, double v, int prec) {
    if (!std::isfinite(v)) v = 0.0;
    char buf[48];
    std::snprintf(buf, sizeof(buf), "%.*f", prec, v == 0.0 ? 0.0 : v);
    for (char* c = buf; *c; ++c) {
        if (*c == ',') *c = '.';
    }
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

void append_track_id(std::string& out, int64_t id, bool self_track = false) {
    // Provider-owned transient track id: candidate index from the runner.
    char buf[48];
    std::snprintf(buf, sizeof(buf), self_track ? "wk:self:%lld" : "wk:syl:%lld", (long long)id);
    append_json_string(out, buf);
}

struct SelfOut {
    bool suppressed = false;
    double lag_ms = 0.0;
    double sim = 0.0;
    bool has_ref = false;
    int64_t ref = -1;
};

// Syllable T-zero scalars appended to a row when the extension is enabled.
struct Phase0Out {
    double t0_ms = 0.0;
    double ipc = 0.0;
    double mixed_guard = 0.0;
    double aligned_residual = 0.0;
};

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

    // ---- opt-in self-voice extension (default OFF) ----
    bool self_voice = false;

    // ---- opt-in fingerprint extension (default OFF) ----
    bool fingerprints = false;
    // ---- opt-in syllable T-zero extension (default OFF) ----
    bool phase0 = false;
    // ---- opt-in speaker-hint grid recalibration (default OFF) ----
    bool hint_calib = false;
    // ---- opt-in orthogonal syllable token (default OFF) ----
    bool ortho = false;
    int n_syll = 0;
    double sum_bc1 = 0.0;
    double sum_bc2 = 0.0;
    int hint = 0;               // anonymous 0..255 session tag
    bool has_rhythm = false;
    double last_rhythm_hz = 0.0;
    int last_mask = 0;
    double last_bc[6] = {0.0, 0.0, 0.0, 0.0, 0.0, 0.0};
    double last_vtl = 0.0;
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

void append_fingerprints(std::string& line, const FpOut& fp) {
    line += ",\"speaker_hint\":";
    append_i64(line, fp.speaker_hint);
    line += ",\"rhythm_hz\":";
    append_fixed(line, fp.rhythm_hz, 3);
    line += ",\"noise_mask\":";
    append_i64(line, fp.noise_mask);
    line += ",\"echo_parent\":";
    if (fp.has_echo_parent) {
        append_i64(line, fp.echo_parent);
    } else {
        line += "null";
    }
    static const char* kBcKeys[6] = {"bc1", "bc2", "bc3", "bc4", "bc5", "bc6"};
    for (int k = 0; k < 6; ++k) {
        line += ",\"";
        line += kBcKeys[k];
        line += "\":";
        append_fixed(line, fp.bc[k], 3);
    }
    line += ",\"vtl_est\":";
    append_fixed(line, fp.vtl_est, 2);
    line += ",\"rps_delta\":";
    append_fixed(line, fp.rps_delta, 3);
}

void append_phase0(std::string& line, const Phase0Out& p0) {
    line += ",\"t0_ms\":";
    append_fixed(line, p0.t0_ms, 1);
    line += ",\"ipc\":";
    append_fixed(line, p0.ipc, 3);
    line += ",\"mixed_guard\":";
    append_fixed(line, p0.mixed_guard, 3);
    line += ",\"aligned_residual\":";
    append_fixed(line, p0.aligned_residual, 3);
}

// Opt-in orthogonal token keys: ortho_coda, ortho_hell, ortho_voice, ortho_bits.
// Non-syllable rows (null token or valid == 0) carry zeros / "00000".  The
// bits string is the 5-bit code "cc h vv" (MSB -> LSB: coda 2b, hell 1b,
// voice 2b); there is deliberately no duration bit.
void append_ortho(std::string& line, const WkOrthoToken* o) {
    int coda = 0, hell = 0, voice = 0;
    if (o && o->valid) {
        coda = o->coda & 3;
        hell = o->hell & 1;
        voice = o->voice & 3;
    }
    line += ",\"ortho_coda\":";
    append_i64(line, coda);
    line += ",\"ortho_hell\":";
    append_i64(line, hell);
    line += ",\"ortho_voice\":";
    append_i64(line, voice);
    char bits[6] = {(char)('0' + ((coda >> 1) & 1)), (char)('0' + (coda & 1)),
                    (char)('0' + hell), (char)('0' + ((voice >> 1) & 1)),
                    (char)('0' + (voice & 1)), 0};
    line += ",\"ortho_bits\":\"";
    line += bits;
    line += "\"";
}

void emit_row(WkPipe* p, int64_t ts_ms, const char* kind, bool has_track, int64_t track_id,
              bool echo_suppressed, double tempo_delta, const char* status, const FpOut* fp,
              const char* source = WK_PIPE_SOURCE_ID, const SelfOut* self = nullptr,
              const Phase0Out* p0 = nullptr, const WkOrthoToken* ortho = nullptr) {
    std::string line;
    line.reserve((fp ? 480 : 260) + (p->phase0 ? 100 : 0) + (p->ortho ? 90 : 0));
    line += "{\"seq\":";
    append_u64(line, p->seq);
    line += ",\"ts_ms\":";
    append_i64(line, ts_ms);
    line += ",\"source\":";
    append_json_string(line, source);
    line += ",\"kind\":";
    append_json_string(line, kind);
    line += ",\"track_id\":";
    if (has_track) {
        append_track_id(line, track_id, std::strcmp(kind, "self_voice") == 0);
    } else {
        line += "null";
    }
    line += ",\"echo_suppressed\":";
    line += echo_suppressed ? "true" : "false";
    line += ",\"tempo_delta\":";
    append_fixed(line, tempo_delta, 3);
    line += ",\"status\":";
    append_json_string(line, status);
    if (p->self_voice) {
        const SelfOut so = self ? *self : SelfOut{};
        line += ",\"self_suppressed\":";
        line += so.suppressed ? "true" : "false";
        line += ",\"self_lag_ms\":";
        append_fixed(line, so.lag_ms, 1);
        line += ",\"self_sim\":";
        append_fixed(line, so.sim, 3);
        line += ",\"self_ref\":";
        if (so.has_ref) {
            append_i64(line, so.ref);
        } else {
            line += "null";
        }
    }
    if (fp) append_fingerprints(line, *fp);
    if (p->phase0) {
        const Phase0Out po = p0 ? *p0 : Phase0Out{};
        append_phase0(line, po);
    }
    if (p->ortho) append_ortho(line, ortho);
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

double round2(double x) {
    if (!std::isfinite(x)) return 0.0;
    const double r = std::round(x * 100.0) / 100.0;
    return r == 0.0 ? 0.0 : r;
}

int64_t to_ms(double time_s) {
    if (!std::isfinite(time_s) || time_s <= 0.0) return 0;
    return (int64_t)std::llround(time_s * 1000.0);
}

// Anonymous 4-bit x 4-bit session grid over the running mean bc1 / bc2.
// bc1 ~ [8, 24] -> q1 = round(m1 - 8); bc2 ~ [-12, -4] -> q2 = round((m2 + 12) * 2).
// Values outside the grid saturate at an edge.  Not an identity.
int hint_from_means(double m1, double m2) {
    int q1 = (int)std::lround(m1 - 8.0);
    int q2 = (int)std::lround((m2 + 12.0) * 2.0);
    if (q1 < 0) q1 = 0;
    if (q1 > 15) q1 = 15;
    if (q2 < 0) q2 = 0;
    if (q2 > 15) q2 = 15;
    return (q1 << 4) | q2;
}

// Opt-in recalibrated bc2 (low nibble) grid for real speech / music.
// The original bc2 grid above assumed a running mean of [-12, -4]; real audio
// running means sit higher and clamped at q2 = 15 on 99-100% of rows.  This
// grid is 16 bins of 0.4 spanning [-5.4, +1.0] (centre 0.4*k - 5.2), which
// covers the measured running-mean bc2 of public real audio (CCC 39c3 talk
// and Library of Congress loc-jukebox-popular music tracks):
// p0..p99.9 -5.14..+1.08; steady state (after 60 s) -4.79..-1.97.  q1 is unchanged.
int hint_from_means_calib(double m1, double m2) {
    int q1 = (int)std::lround(m1 - 8.0);
    int q2 = (int)std::lround((m2 + 5.2) * 2.5);
    if (q1 < 0) q1 = 0;
    if (q1 > 15) q1 = 15;
    if (q2 < 0) q2 = 0;
    if (q2 > 15) q2 = 15;
    return (q1 << 4) | q2;
}

// Carried scalar state (what the next row shows until a frame replaces it).
FpOut fp_carried(const WkPipe* p) {
    FpOut f;
    f.speaker_hint = p->hint;
    f.rhythm_hz = p->last_rhythm_hz;
    f.noise_mask = p->last_mask;
    for (int k = 0; k < 6; ++k) f.bc[k] = p->last_bc[k];
    f.vtl_est = p->last_vtl;
    return f;
}

void fp_take_frame(const WkCapiEvent* ev, FpOut& f) {
    for (int k = 0; k < 6; ++k) f.bc[k] = round3(ev->bc[k]);
    f.vtl_est = round2(ev->vtl_est);
}

// noise_mask bits: 1 low energy (rms < 0.001), 2 noise-like (valley >= 0.70),
// 4 masked event (rejected / echo-suppressed).
void fp_take_mask(const WkCapiEvent* ev, FpOut& f) {
    int mask = 0;
    if (ev->rms < 0.001) mask |= 1;
    if (ev->valley >= 0.70) mask |= 2;
    if (ev->kind == WK_CAPI_EV_REJECTED || ev->kind == WK_CAPI_EV_ECHO_SUPPRESSED) mask |= 4;
    f.noise_mask = mask;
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

void wk_pipe_set_fingerprints(WkPipe* p, int enabled) {
    if (!p) return;
    p->fingerprints = enabled != 0;
}

int wk_pipe_fingerprints_enabled(const WkPipe* p) { return p && p->fingerprints ? 1 : 0; }

void wk_pipe_set_phase0(WkPipe* p, int enabled) {
    if (!p) return;
    p->phase0 = enabled != 0;
}

int wk_pipe_phase0_enabled(const WkPipe* p) { return p && p->phase0 ? 1 : 0; }

void wk_pipe_set_hint_calib(WkPipe* p, int enabled) {
    if (!p) return;
    p->hint_calib = enabled != 0;
}

int wk_pipe_hint_calib_enabled(const WkPipe* p) { return p && p->hint_calib ? 1 : 0; }

void wk_pipe_set_self_voice(WkPipe* p, int enabled) {
    if (!p) return;
    p->self_voice = enabled != 0;
}

int wk_pipe_self_voice_enabled(const WkPipe* p) { return p && p->self_voice ? 1 : 0; }

void wk_pipe_set_ortho(WkPipe* p, int enabled) {
    if (!p) return;
    p->ortho = enabled != 0;
}

int wk_pipe_ortho_enabled(const WkPipe* p) { return p && p->ortho ? 1 : 0; }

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
    p->n_syll = 0;
    p->sum_bc1 = 0.0;
    p->sum_bc2 = 0.0;
    p->hint = 0;
    p->has_rhythm = false;
    p->last_rhythm_hz = 0.0;
    p->last_mask = 0;
    for (int k = 0; k < 6; ++k) p->last_bc[k] = 0.0;
    p->last_vtl = 0.0;
}

int wk_pipe_push_event(WkPipe* p, const WkCapiEvent* ev) {
    return wk_pipe_push_event_ortho(p, ev, nullptr);
}

int wk_pipe_push_event_ortho(WkPipe* p, const WkCapiEvent* ev, const WkOrthoToken* ortho) {
    if (!p || !ev) return 0;
    int64_t ts_ms = to_ms(ev->time_s);
    if (ts_ms < p->last_ts_ms) ts_ms = p->last_ts_ms;  // rows never go back in time

    switch (ev->kind) {
        case WK_CAPI_EV_SYLLABLE: {
            if (!p->cfg.emit_syllable) { ++p->filtered; return 0; }
            const int64_t id = ev->id;
            FpOut fp;
            if (p->fingerprints) {
                fp = fp_carried(p);
                const double rh = ev->period_s > 0.0 ? round3(1.0 / ev->period_s) : p->last_rhythm_hz;
                fp.rhythm_hz = rh;
                fp.rps_delta = p->has_rhythm ? round3(rh - p->last_rhythm_hz) : 0.0;
                ++p->n_syll;
                p->sum_bc1 += ev->bc[0];
                p->sum_bc2 += ev->bc[1];
                const double m1 = p->sum_bc1 / (double)p->n_syll;
                const double m2 = p->sum_bc2 / (double)p->n_syll;
                p->hint = p->hint_calib ? hint_from_means_calib(m1, m2) : hint_from_means(m1, m2);
                fp.speaker_hint = p->hint;
                fp_take_frame(ev, fp);
                fp_take_mask(ev, fp);
                fp.has_echo_parent = false;
                p->has_rhythm = true;
                p->last_rhythm_hz = rh;
                p->last_mask = fp.noise_mask;
                for (int k = 0; k < 6; ++k) p->last_bc[k] = fp.bc[k];
                p->last_vtl = fp.vtl_est;
            }
            Phase0Out p0;
            if (p->phase0) {
                p0.t0_ms = ev->t0_ms;
                p0.ipc = ev->ipc;
                p0.mixed_guard = ev->mixed_guard;
                p0.aligned_residual = ev->aligned_residual;
            }
            emit_row(p, ts_ms, "syllable", true, id, false, 0.0, "active",
                     p->fingerprints ? &fp : nullptr, WK_PIPE_SOURCE_ID, nullptr,
                     p->phase0 ? &p0 : nullptr, ortho);
            remember_syllable(p, ev->time_s, id);
            p->last_track_id = id;
            p->has_syllable = true;
            return 1;
        }
        case WK_CAPI_EV_REJECTED: {
            if (!p->cfg.emit_rejected) { ++p->filtered; return 0; }
            FpOut fp;
            if (p->fingerprints) {
                fp = fp_carried(p);
                fp_take_frame(ev, fp);
                fp_take_mask(ev, fp);
                p->last_mask = fp.noise_mask;
                for (int k = 0; k < 6; ++k) p->last_bc[k] = fp.bc[k];
                p->last_vtl = fp.vtl_est;
            }
            emit_row(p, ts_ms, "rejected", true, ev->id, false, 0.0, "ignored",
                     p->fingerprints ? &fp : nullptr);
            p->last_rejected_ts = ts_ms;
            return 1;
        }
        case WK_CAPI_EV_ECHO_SUPPRESSED: {
            if (!p->cfg.emit_echo) { ++p->filtered; return 0; }
            int64_t parent_id = -1;
            const bool has_parent = resolve_parent(p, ev->parent_t, &parent_id);
            FpOut fp;
            if (p->fingerprints) {
                fp = fp_carried(p);
                fp_take_frame(ev, fp);
                fp.noise_mask = 4;
                fp.has_echo_parent = has_parent;
                fp.echo_parent = parent_id;
                p->last_mask = fp.noise_mask;
                for (int k = 0; k < 6; ++k) p->last_bc[k] = fp.bc[k];
                p->last_vtl = fp.vtl_est;
            }
            emit_row(p, ts_ms, "echo_suppressed", has_parent, parent_id, true, 0.0, "ignored",
                     p->fingerprints ? &fp : nullptr);
            return 1;
        }
        case WK_CAPI_EV_TEMPO_HINT: {
            if (!p->cfg.emit_tempo) { ++p->filtered; return 0; }
            // ratio_est = older_interval / recent_interval: > 1 means faster speech.
            const double delta = round3(ev->ratio_est - 1.0);
            FpOut fp;
            if (p->fingerprints) {
                fp = fp_carried(p);
                fp_take_frame(ev, fp);
                fp.has_echo_parent = false;
                for (int k = 0; k < 6; ++k) p->last_bc[k] = fp.bc[k];
                p->last_vtl = fp.vtl_est;
            }
            emit_row(p, ts_ms, "tempo_hint", false, 0, false, delta, "active",
                     p->fingerprints ? &fp : nullptr);
            return 1;
        }
        case WK_CAPI_EV_SELF_VOICE: {
            FpOut fp;
            if (p->fingerprints) {
                fp = fp_carried(p);
                fp.noise_mask = 4;
                fp.has_echo_parent = false;
            }
            SelfOut so;
            so.suppressed = true;
            so.lag_ms = ev->delay_ms;
            so.sim = ev->sim;
            so.has_ref = true;
            so.ref = ev->id;
            emit_row(p, ts_ms, "self_voice", true, ev->id, false, 0.0, "ignored",
                     p->fingerprints ? &fp : nullptr, WK_PIPE_SELF_SOURCE_ID, &so);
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
    if (!p->cfg.emit_ended) return 0;
    if (!p->has_syllable && !p->self_voice) return 0;
    FpOut fp;
    if (p->fingerprints) fp = fp_carried(p);
    const bool has_track = p->has_syllable && p->last_track_id >= 0;
    emit_row(p, p->last_ts_ms, "syllable", has_track, p->last_track_id, false, 0.0, "ended",
             p->fingerprints ? &fp : nullptr, WK_PIPE_SOURCE_ID, nullptr);
    return 1;
}

uint64_t wk_pipe_rows_emitted(const WkPipe* p) { return p ? p->emitted : 0; }
uint64_t wk_pipe_rows_filtered(const WkPipe* p) { return p ? p->filtered : 0; }
int32_t wk_pipe_schema_version(void) { return WK_PIPE_SCHEMA_VERSION; }
const char* wk_pipe_source_id(void) { return WK_PIPE_SOURCE_ID; }

}  // extern "C"
