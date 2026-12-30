// wk_shorthand_capi.cpp — extern "C" ABI implementation (P/Invoke + JNI ready).
#include "wk_shorthand_capi.h"

#include <new>

#include "lattice_runner.hpp"
#include "synth_korean.hpp"
#include "wk_shorthand_pipe.h"

struct WkRunnerHandle {
    wk::LatticeRunner runner;
    WkEventCallback cb = nullptr;
    void* user = nullptr;
    int32_t lang = 0;
    int32_t carry_len = 0;
    int16_t carry[wk::kHop] = {0};
    WkPipe* pipe = nullptr;   /* opt-in NDJSON pipe; NULL = default OFF */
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
    if (h->pipe) wk_pipe_push_event(h->pipe, &ce);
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

wk::ksynth::Config ksynth_to_cpp(const WkSynthKoreanConfig* c) {
    wk::ksynth::Config cfg;
    if (!c) return cfg;
    cfg.age_group = c->age_group;
    cfg.f0_hz = c->f0_hz;
    cfg.breathy_ratio = c->breathy_ratio;
    cfg.tempo = c->tempo;
    cfg.tract_len_cm = c->tract_len_cm;
    cfg.wall_loss = c->wall_loss;
    cfg.seed = c->seed;
    cfg.prompt_mode = c->prompt_mode != 0;
    cfg.speaker_hint = c->speaker_hint;
    cfg.ortho_voice = c->ortho_voice;
    cfg.pitch_hz = c->pitch_hz;
    cfg.pitch_count = c->pitch_count;
    return cfg;
}

wk::ksynth::Config ksynth_to_cpp_v2(const WkSynthKoreanConfigV2* c) {
    if (!c) return wk::ksynth::Config{};
    wk::ksynth::Config cfg = ksynth_to_cpp(&c->base);
    cfg.h1_boost = c->h1_boost;
    cfg.h2_boost = c->h2_boost;
    cfg.natural_glottal = c->natural_glottal != 0;
    cfg.residual_v2 = c->residual_v2 != 0;
    cfg.f0_contour = c->f0_contour;
    return cfg;
}

void fill_synth_result(const wk::ksynth::SynthResult& r, size_t total, WkSynthKoreanResult* res) {
    if (!res) return;
    res->samples = r.samples;
    res->written = r.written;
    res->duration_ms = r.duration_ms;
    res->rms_dbfs = r.rms_dbfs;
    res->voiced_mode = r.voiced_mode;
    res->truncated = total > r.written ? 1 : 0;
    res->f0_hz = r.f0_hz;
    res->breathy_ratio = r.breathy_ratio;
    res->tract_len_cm = r.tract_len_cm;
    res->tempo = r.tempo;
    res->wall_loss = r.wall_loss;
    res->tilt_db = r.tilt_db;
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

/* ---- additive built-in Korean physical prompt synthesizer (ABI 4 unchanged) ---- */
void wk_synth_korean_config_default(WkSynthKoreanConfig* cfg) {
    if (!cfg) return;
    WkSynthKoreanConfig c{};
    c.age_group = 0;
    c.f0_hz = -1.0;
    c.breathy_ratio = -1.0;
    c.tempo = 1.0;
    c.tract_len_cm = -1.0;
    c.wall_loss = -1.0;
    c.seed = 20261230ULL;
    c.prompt_mode = 0;
    c.speaker_hint = -1;
    c.ortho_voice = -1;
    c.pitch_hz = nullptr;
    c.pitch_count = 0;
    *cfg = c;
}

size_t wk_synth_korean_length(const WkSynthKoreanConfig* cfg, const char* text) {
    WkSynthKoreanConfig d;
    if (!cfg) {
        wk_synth_korean_config_default(&d);
        cfg = &d;
    }
    return wk::ksynth::synthesize_length(ksynth_to_cpp(cfg), text);
}

size_t wk_synth_korean_pcm(const WkSynthKoreanConfig* cfg, const char* text,
                           int16_t* out, size_t out_cap, WkSynthKoreanResult* res) {
    WkSynthKoreanConfig d;
    if (!cfg) {
        wk_synth_korean_config_default(&d);
        cfg = &d;
    }
    wk::ksynth::SynthResult r{};
    const size_t total = wk::ksynth::synthesize_pcm(ksynth_to_cpp(cfg), text, out, out_cap, &r);
    fill_synth_result(r, total, res);
    return total;
}

/* ---- additive wkhush synth v2 residual repairs (ABI 4 unchanged) ---- */
void wk_synth_korean_config_default_v2(WkSynthKoreanConfigV2* cfg) {
    if (!cfg) return;
    WkSynthKoreanConfigV2 c{};
    wk_synth_korean_config_default(&c.base);
    c.h1_boost = -1.0;
    c.h2_boost = -1.0;
    c.natural_glottal = 0;
    c.residual_v2 = 0;
    c.f0_contour = -1;
    *cfg = c;
}

size_t wk_synth_korean_length_v2(const WkSynthKoreanConfigV2* cfg, const char* text) {
    WkSynthKoreanConfigV2 d;
    if (!cfg) {
        wk_synth_korean_config_default_v2(&d);
        cfg = &d;
    }
    return wk::ksynth::synthesize_length(ksynth_to_cpp_v2(cfg), text);
}

size_t wk_synth_korean_pcm_v2(const WkSynthKoreanConfigV2* cfg, const char* text,
                              int16_t* out, size_t out_cap, WkSynthKoreanResult* res) {
    WkSynthKoreanConfigV2 d;
    if (!cfg) {
        wk_synth_korean_config_default_v2(&d);
        cfg = &d;
    }
    wk::ksynth::SynthResult r{};
    const size_t total = wk::ksynth::synthesize_pcm(ksynth_to_cpp_v2(cfg), text, out, out_cap, &r);
    fill_synth_result(r, total, res);
    return total;
}

}  // extern "C"
