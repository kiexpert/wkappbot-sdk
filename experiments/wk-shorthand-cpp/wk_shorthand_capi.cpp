// wk_shorthand_capi.cpp — extern "C" ABI implementation (P/Invoke + JNI ready).
#include "wk_shorthand_capi.h"

#include <new>

#include "lattice_runner.hpp"
#include "wk_shorthand_pipe.h"

struct WkRunnerHandle {
    wk::LatticeRunner runner;
    WkEventCallback cb = nullptr;
    void* user = nullptr;
    int32_t lang = 0;
    int32_t carry_len = 0;
    int16_t carry[wk::kHop] = {0};
    WkPipe* pipe = nullptr;   /* opt-in NDJSON pipe; NULL = default OFF */
    int32_t ortho = 0;        /* opt-in orthogonal syllable token; default OFF */
    WkOrthoToken last_ortho{}; /* token carried by the last delivered event */
};

namespace {

void capi_trampoline(const wk::WkEvent& e, void* ctx) {
    WkRunnerHandle* h = static_cast<WkRunnerHandle*>(ctx);
    if (!h || (!h->cb && !h->pipe)) return;
    WkCapiEvent ce{};
    ce.kind = (int32_t)e.kind;
    ce.lang = e.lang;
    ce.id = e.id;
    ce.frame = e.frame;
    ce.time_s = e.time_s;
    ce.valley = e.valley;
    ce.period_s = e.period_s;
    ce.rms = e.rms;
    ce.env = e.env;
    ce.votes = e.votes;
    ce.bootstrap = e.bootstrap ? 1 : 0;
    ce.parent_t = e.parent_t;
    ce.delay_ms = e.delay_ms;
    ce.sim = e.sim;
    ce.wcorr = e.wcorr;
    ce.gain = e.gain;
    ce.env_ratio = e.env_ratio;
    ce.ratio_est = e.ratio_est;
    ce.direction = e.direction;
    for (int k = 0; k < 6; ++k) ce.bc[k] = e.bc[k];
    ce.vtl_est = e.vtl_est;
    ce.t0_ms = e.t0_ms;
    ce.ipc = e.ipc;
    ce.mixed_guard = e.mixed_guard;
    ce.aligned_residual = e.aligned_residual;
    h->last_ortho.coda = (int32_t)e.ortho_coda;
    h->last_ortho.hell = (int32_t)e.ortho_hell;
    h->last_ortho.voice = (int32_t)e.ortho_voice;
    h->last_ortho.valid = (int32_t)e.ortho_valid;
    if (h->pipe) {
        if (h->ortho) wk_pipe_push_event_ortho(h->pipe, &ce, &h->last_ortho);
        else wk_pipe_push_event(h->pipe, &ce);
    }
    if (h->cb) h->cb(&ce, h->user);
}

wk::LatticeConfig to_cpp(const WkRunnerConfig* c) {
    wk::LatticeConfig cfg;
    if (!c) return cfg;
    cfg.baseline = c->mode_baseline != 0;
    cfg.n_words = c->n_words > 0 ? c->n_words : 2;
    cfg.max_tracks = c->max_tracks > 0 ? c->max_tracks : 100;
    cfg.max_echo_tracks = c->max_echo_tracks > 0 ? c->max_echo_tracks : 100;
    cfg.min_votes = c->min_votes > 0 ? c->min_votes : 2;
    cfg.echo_shadow = c->echo_shadow != 0;
    cfg.collect_events = c->collect_events != 0;
    cfg.phase0 = c->phase0 != 0;
    cfg.tempo_adapt = c->tempo_adapt != 0;
    cfg.max_ttl = c->max_ttl > 0.0 ? c->max_ttl : 2.0;
    cfg.word_unit = c->word_unit > 0.0 ? c->word_unit : 0.60;
    cfg.valley_thr = c->valley_thr > 0.0 ? c->valley_thr : 0.70;
    cfg.echo_win_max = c->echo_win_max > 0.0 ? c->echo_win_max : 0.220;
    cfg.echo_wave_thr = c->echo_wave_thr > 0.0 ? c->echo_wave_thr : 0.90;
    return cfg;
}

}  // namespace

extern "C" {

void wk_config_default(WkRunnerConfig* cfg) {
    if (!cfg) return;
    WkRunnerConfig c{};
    c.mode_baseline = 0;
    c.n_words = 2;
    c.max_tracks = 100;
    c.max_echo_tracks = 100;
    c.min_votes = 2;
    c.echo_shadow = 0;
    c.collect_events = 1;
    c.max_ttl = 2.0;
    c.word_unit = 0.60;
    c.valley_thr = 0.70;
    c.echo_win_max = 0.220;
    c.echo_wave_thr = 0.90;
    c.phase0 = 0;
    c.tempo_adapt = 0;
    *cfg = c;
}

WkRunnerHandle* wk_runner_create(const WkRunnerConfig* cfg) {
    WkRunnerHandle* h = new (std::nothrow) WkRunnerHandle();
    if (!h) return nullptr;
    h->runner.init(to_cpp(cfg));
    h->runner.set_resonance_enabled(true);
    h->runner.set_event_hook(&capi_trampoline, h);
    return h;
}

void wk_runner_destroy(WkRunnerHandle* h) {
    if (!h) return;
    if (h->pipe) wk_pipe_destroy(h->pipe);
    delete h;
}

void wk_runner_reset(WkRunnerHandle* h, const WkRunnerConfig* cfg) {
    if (!h) return;
    h->last_ortho = WkOrthoToken{};
    if (cfg) {
        h->runner.init(to_cpp(cfg));
        h->runner.set_event_hook(&capi_trampoline, h);
    } else {
        h->runner.reset();
    }
    h->carry_len = 0;
    for (volatile int16_t &sample : h->carry) sample = 0;
    if (h->pipe) wk_pipe_reset(h->pipe);
}

void wk_runner_set_resonance_enabled(WkRunnerHandle* h, int32_t enabled) {
    if (h) h->runner.set_resonance_enabled(enabled != 0);
}

/* Opt-in orthogonal syllable token (ABI 4 additive, default OFF). */
void wk_runner_set_ortho(WkRunnerHandle* h, int32_t enabled) {
    if (!h) return;
    // Runner first: when disabling it is still flagged while it flushes its
    // held events, so those rows keep their ortho token; then update the handle.
    h->runner.set_ortho(enabled != 0);
    h->ortho = enabled != 0 ? 1 : 0;
    if (h->pipe && h->ortho) wk_pipe_set_ortho(h->pipe, 1);
    h->last_ortho = WkOrthoToken{};
}

int32_t wk_runner_ortho(const WkRunnerHandle* h) {
    return (h && h->runner.ortho_enabled()) ? 1 : 0;
}

void wk_runner_set_pipe_ortho(WkRunnerHandle* h, int32_t enabled) {
    if (!h || !h->pipe) return;
    wk_pipe_set_ortho(h->pipe, enabled);
}

void wk_runner_flush_ortho(WkRunnerHandle* h) {
    if (h) h->runner.flush_ortho();
}

int64_t wk_runner_ortho_count(const WkRunnerHandle* h) {
    return h ? h->runner.ortho_count() : 0;
}

int32_t wk_runner_last_ortho(const WkRunnerHandle* h, WkOrthoToken* out) {
    if (!out) return 0;
    *out = WkOrthoToken{};
    if (!h) return 0;
    *out = h->last_ortho;
    return h->last_ortho.valid ? 1 : 0;
}

void wk_runner_get_resonance_stats(WkRunnerHandle* h, WkResonanceStats* out) {
    if (!out) return;
    *out = {};
    if (!h) return;
    const auto& s = h->runner.resonance().stats();
    *out = {s.spawned,s.shape,s.strict_shape,s.rise,s.flux,s.rhythm,s.expired,
            s.cap_evictions,s.active,s.peak,s.latest_ms};
}

int32_t wk_runner_get_resonance_candidate(WkRunnerHandle* h, size_t index, WkResonanceCandidate* out) {
    if (!out) return 0;
    *out = {};
    if (!h) return 0;
    const auto* c = h->runner.resonance().candidate(index);
    if (!c) return 0;
    *out = {c->id,c->born_ms,c->last_support_ms,c->evidence,c->cross_support,c->shape_score};
    return 1;
}

void wk_runner_set_callback(WkRunnerHandle* h, WkEventCallback cb, void* user) {
    if (!h) return;
    h->cb = cb;
    h->user = user;
}

void wk_runner_set_lang(WkRunnerHandle* h, int32_t lang) {
    if (!h) return;
    h->lang = lang;
    h->runner.set_lang(lang);
}

size_t wk_runner_feed(WkRunnerHandle* h, const int16_t* pcm, size_t n_samples) {
    if (!h || !pcm || n_samples == 0) return 0;
    size_t processed = 0;
    size_t i = 0;
    if (h->carry_len > 0) {
        while (h->carry_len < wk::kHop && i < n_samples) h->carry[h->carry_len++] = pcm[i++];
        if (h->carry_len == wk::kHop) {
            h->runner.step(h->carry, 0);
            h->carry_len = 0;
            ++processed;
        }
    }
    while (i + wk::kHop <= n_samples) {
        h->runner.step(pcm, i);
        i += wk::kHop;
        ++processed;
    }
    while (i < n_samples && h->carry_len < wk::kHop) h->carry[h->carry_len++] = pcm[i++];
    return processed;
}

int wk_runner_flush_partial(WkRunnerHandle* h) {
    if (!h || h->carry_len == 0) return 0;
    for (int i = h->carry_len; i < wk::kHop; ++i) h->carry[i] = 0;
    h->carry_len = 0;
    h->runner.step(h->carry, 0);
    return 1;
}

void wk_runner_get_stats(WkRunnerHandle* h, WkRunnerStats* out) {
    if (!h || !out) return;
    const wk::LatticeMetrics& m = h->runner.finalize();
    WkRunnerStats s{};
    s.raw_candidates = m.raw_candidates;
    s.accepted = m.accepted;
    s.rejected_votes = m.rejected_votes;
    s.echo_suppressed = m.echo_suppressed;
    s.bootstrap_accepts = m.bootstrap_accepts;
    s.expired_ttl = m.expired_ttl;
    s.expired_cap = m.expired_cap;
    s.expired_echo = m.expired_echo;
    s.cap_hit_events = m.cap_hit_events;
    s.peak_tracks = m.peak_tracks;
    s.peak_echoes = m.peak_echoes;
    s.peak_total = m.peak_total;
    s.n_theta_frames = m.n_theta_frames;
    s.n_tempo_hints = m.n_tempo_hints;
    s.mean_tracks = m.mean_tracks;
    s.mean_echoes = m.mean_echoes;
    s.rejected_share_pct = m.rejected_share_pct;
    s.mean_votes_accepted_nonbootstrap = m.mean_votes_accepted_nonbootstrap;
    s.theta_overflow = h->runner.theta_overflow();
    s.onset_fft_count = m.onset_fft_count;
    *out = s;
}

const char* wk_shorthand_version(void) { return "1.0.0"; }
int32_t wk_shorthand_abi_version(void) { return WK_SHORTHAND_ABI_VERSION; }

/* ---- opt-in NDJSON pipe (see wk_shorthand_pipe.h) ---- */
int wk_runner_enable_pipe(WkRunnerHandle* h, const WkPipeConfig* cfg, WkPipeSink sink, void* user) {
    if (!h) return 0;
    if (h->pipe) wk_pipe_destroy(h->pipe);
    h->pipe = wk_pipe_create(cfg, sink, user);
    if (h->pipe && h->ortho) wk_pipe_set_ortho(h->pipe, 1);
    return h->pipe ? 1 : 0;
}

void wk_runner_disable_pipe(WkRunnerHandle* h) {
    if (!h || !h->pipe) return;
    wk_pipe_destroy(h->pipe);
    h->pipe = nullptr;
}

int wk_runner_finish_pipe(WkRunnerHandle* h) {
    if (!h || !h->pipe) return 0;
    return wk_pipe_finish(h->pipe);
}

WkPipe* wk_runner_pipe(WkRunnerHandle* h) { return h ? h->pipe : nullptr; }

void wk_runner_set_pipe_fingerprints(WkRunnerHandle* h, int enabled) {
    if (!h || !h->pipe) return;
    wk_pipe_set_fingerprints(h->pipe, enabled);
}

void wk_runner_set_pipe_self_voice(WkRunnerHandle* h, int enabled) {
    if (!h || !h->pipe) return;
    wk_pipe_set_self_voice(h->pipe, enabled);
}

void wk_runner_set_pipe_phase0(WkRunnerHandle* h, int enabled) {
    if (!h || !h->pipe) return;
    wk_pipe_set_phase0(h->pipe, enabled);
}

void wk_runner_set_pipe_hint_calib(WkRunnerHandle* h, int enabled) {
    if (!h || !h->pipe) return;
    wk_pipe_set_hint_calib(h->pipe, enabled);
}

}  // extern "C"
