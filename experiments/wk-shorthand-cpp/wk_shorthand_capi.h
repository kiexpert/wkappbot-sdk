/* wk_shorthand_capi.h — thin extern "C" ABI for the WK Shorthand core.
 *
 * Designed to be dropped into:
 *   - desktop C# via P/Invoke (LibraryImport / DllImport, CallingConvention.Cdecl)
 *   - Android NDK via JNI (link libwk_shorthand.so, call from JNIEXPORT wrappers)
 *   - any other C/C++ host that wants a stable, allocation-free-hot-path API.
 *
 * Conventions:
 *   - PCM: 16 kHz mono int16, any feed size (partial 10 ms hops are buffered).
 *   - Events are delivered synchronously from inside wk_runner_feed() through
 *     WkEventCallback (never from a worker thread unless the host calls from one).
 *   - All handles are owned by the caller: wk_runner_create / wk_runner_destroy.
 *   - No global mutable state; multiple handles are independent.
 */
#ifndef WK_SHORTHAND_CAPI_H
#define WK_SHORTHAND_CAPI_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define WK_SHORTHAND_ABI_VERSION 4

/* Event kinds (match WkEventKind in lattice_runner.hpp). */
enum WkCapiEventKind {
    WK_CAPI_EV_SYLLABLE = 1,
    WK_CAPI_EV_ECHO_SUPPRESSED = 2,
    WK_CAPI_EV_REJECTED = 3,
    WK_CAPI_EV_TEMPO_HINT = 4,
    /* Self-Echo Suppressor tag: the --speak self voice came back to the mic.
     * Reuses the echo fields: parent_t = speak onset, delay_ms = detected lag,
     * sim = 8-band spectral cosine, wcorr = waveform correlation, gain = RMS
     * ratio; id = reference (speak) id.  Not a user syllable. */
    WK_CAPI_EV_SELF_VOICE = 5
};

/* Flat event record (C ABI — no pointers into library memory). */
typedef struct WkCapiEvent {
    int32_t kind;          /* WkCapiEventKind */
    int32_t lang;          /* routing tag: 0 = ko, 1 = en, ... */
    int64_t id;            /* raw candidate id */
    int64_t frame;         /* 20 ms theta frame index */
    double time_s;         /* rounded to 3 decimals, seconds */
    double valley;         /* energy valley ratio (1.0 = flat) */
    double period_s;       /* PLL period estimate (s) */
    double rms;            /* frame linear RMS */
    double env;            /* theta envelope */
    int32_t votes;         /* lattice votes */
    int32_t bootstrap;     /* 1 = cold-start bootstrap accept */
    double parent_t;       /* echo: parent syllable time (s) */
    double delay_ms;       /* echo: delay (ms) */
    double sim;            /* echo: descriptor cosine similarity */
    double wcorr;          /* echo: waveform correlation */
    double gain;           /* echo: energy ratio */
    double env_ratio;      /* echo: envelope ratio */
    double ratio_est;      /* tempo hint: tempo ratio estimate */
    int32_t direction;     /* tempo hint: +1 faster, -1 slower */
    /* ABI 2 (appended): opt-in fingerprint scalars from the same 8-band energies. */
    double bc[6];          /* 8-band log-energy DCT-II k=1..6 (r10 definition) */
    double vtl_est;        /* uncalibrated 8-band centroid VTL proxy (cm, 0 = no frame) */
    /* ABI 3 (appended): opt-in syllable T-zero (phase-0) onset analysis, once per
     * confirmed syllable (config.phase0 / --phase0).  0 on other events. */
    double t0_ms;          /* common phase-zero origin (Syllable T-zero), stream ms */
    double ipc;            /* inter-band phase coherence 0..1 */
    double mixed_guard;    /* Mixed Guard Band energy share 0..1 */
    double aligned_residual; /* energy-weighted mean |aligned phase residual| (rad, 0..pi) */
} WkCapiEvent;

typedef void (*WkEventCallback)(const WkCapiEvent* ev, void* user);

/* Opaque runner handle. */
typedef struct WkRunnerHandle WkRunnerHandle;

/* Configuration (zero-initialised = defaults via wk_config_default). */
typedef struct WkRunnerConfig {
    int32_t mode_baseline;   /* 0 = lattice (default), 1 = single-pass baseline */
    int32_t n_words;         /* Overlapping Lattice N (default 2) */
    int32_t max_tracks;      /* concurrent track cap (default 100) */
    int32_t max_echo_tracks; /* concurrent echo cap (default 100) */
    int32_t min_votes;       /* votes needed for accept (default 2) */
    int32_t echo_shadow;     /* 0/1 Echo Shadow Track */
    int32_t collect_events;  /* 0/1 keep event arrays for stats (default 1) */
    double max_ttl;          /* seconds (default 2.0) */
    double word_unit;        /* seconds (default 0.60) */
    double valley_thr;       /* default 0.70 */
    double echo_win_max;     /* seconds (default 0.220) */
    double echo_wave_thr;    /* default 0.90 */
    int32_t phase0;          /* ABI 3: opt-in syllable T-zero onset FFT at each confirmed onset (default 0) */
    int32_t tempo_adapt;     /* ABI 4: opt-in tempo-adaptive theta-PLL timing (default 0) */
} WkRunnerConfig;

/* Statistics snapshot. */
typedef struct WkRunnerStats {
    int64_t raw_candidates;
    int64_t accepted;
    int64_t rejected_votes;
    int64_t echo_suppressed;
    int64_t bootstrap_accepts;
    int64_t expired_ttl;
    int64_t expired_cap;
    int64_t expired_echo;
    int64_t cap_hit_events;
    int64_t peak_tracks;
    int64_t peak_echoes;
    int64_t peak_total;
    int64_t n_theta_frames;
    int64_t n_tempo_hints;
    double mean_tracks;
    double mean_echoes;
    double rejected_share_pct;
    double mean_votes_accepted_nonbootstrap;
    int64_t theta_overflow;
    int64_t onset_fft_count; /* ABI 3: event-triggered full-band onset FFTs executed (phase0) */
} WkRunnerStats;

/* ---- lifecycle ---- */
void wk_config_default(WkRunnerConfig* cfg);
WkRunnerHandle* wk_runner_create(const WkRunnerConfig* cfg /* NULL = defaults */);
void wk_runner_destroy(WkRunnerHandle* h);
void wk_runner_reset(WkRunnerHandle* h, const WkRunnerConfig* cfg /* NULL = keep current */);
void wk_runner_set_callback(WkRunnerHandle* h, WkEventCallback cb, void* user);
void wk_runner_set_lang(WkRunnerHandle* h, int32_t lang);

/* ---- streaming ---- */
/* Feed n_samples int16 PCM samples (16 kHz mono).  Number of 10 ms hops that
 * were completed and processed is returned. */
size_t wk_runner_feed(WkRunnerHandle* h, const int16_t* pcm, size_t n_samples);
/* Flush a trailing partial hop by zero-padding (1 if a hop was processed). */
int wk_runner_flush_partial(WkRunnerHandle* h);

/* ---- statistics ---- */
void wk_runner_get_stats(WkRunnerHandle* h, WkRunnerStats* out);

/* Additive provisional acoustic API; existing ABI records unchanged.
 * Evidence flags: rise=1, flux=2, shape=4, strict shape=8, theta rhythm=16.
 * Candidate times are causal decision times. No record is a recognized syllable.
 * Call on the same serialized runner thread as feed/reset. */
typedef struct WkResonanceStats {
    uint64_t spawned, shape, strict_shape, rise, flux, rhythm, expired, cap_evictions;
    uint32_t active, peak;
    int64_t latest_ms;
} WkResonanceStats;
typedef struct WkResonanceCandidate {
    int64_t id, born_ms, last_support_ms;
    uint32_t evidence, cross_support;
    float shape_score;
} WkResonanceCandidate;
void wk_runner_set_resonance_enabled(WkRunnerHandle* h, int32_t enabled);
void wk_runner_get_resonance_stats(WkRunnerHandle* h, WkResonanceStats* out);
int32_t wk_runner_get_resonance_candidate(WkRunnerHandle* h, size_t index, WkResonanceCandidate* out);

/* ---- opt-in orthogonal syllable token (ABI 4 additive, default OFF) -------
 * The existing 8-band Top-5 15-bit token code and every ABI 4 record stay
 * unchanged.  Switching this on adds an opt-in per-syllable orthogonal token
 * computed from the same 512-point hop frames (no extra per-hop FFT):
 *   coda   2 bits  0 open | 1 plosive | 2 nasal | 3 liquid
 *                  (tail after the last active frame; >= 3 tail frames ->
 *                  murmur, dominant 8-band >= 1 -> liquid, else nasal)
 *   hell   1 bit   24 log-band (200-7800 Hz) Hellinger distance of the first
 *                  vs second half of the loud core >= 0.30 (diphthong/glide)
 *   voice  2 bits  noise-subtracted spectral ACF r(lag) * r(2 lag), 80-300 Hz,
 *                  64 ms window at the peak frame: 0 unvoiced < 0.22 |
 *                  1 breathy 0.22-0.33 | 2 voiced >= 0.33
 * There is no duration bit (zero discrimination in the #1630 v2 A/B report).
 *
 * The token travels beside the unchanged WkCapiEvent as WkOrthoToken (through
 * wk_pipe_push_event_ortho, or wk_runner_last_ortho inside a callback).
 * With ortho on, accepted syllable events are held in order until the token is
 * ready (at most 400 ms of coda lookahead); call wk_runner_flush_ortho(h) at
 * end of stream before wk_runner_finish_pipe(h) to emit the last token.
 * Default OFF -> every output and every existing call is byte-identical. */
typedef struct WkOrthoToken {
    int32_t coda;   /* 0 open | 1 plosive | 2 nasal | 3 liquid */
    int32_t hell;   /* 0 | 1 */
    int32_t voice;  /* 0 unvoiced | 1 breathy | 2 voiced */
    int32_t valid;  /* 1 = computed for this syllable, 0 = zeros */
} WkOrthoToken;
void wk_runner_set_ortho(WkRunnerHandle* h, int32_t enabled);
int32_t wk_runner_ortho(const WkRunnerHandle* h);
/* Pipe row formatting + delivery of the token (no-op without an attached pipe). */
void wk_runner_set_pipe_ortho(WkRunnerHandle* h, int32_t enabled);
/* Finalize pending syllable tokens with the frames seen so far and emit the
 * held events (end of stream).  Idempotent; no-op when ortho is OFF. */
void wk_runner_flush_ortho(WkRunnerHandle* h);
int64_t wk_runner_ortho_count(const WkRunnerHandle* h);
/* Token carried by the last event delivered to the callback / pipe. */
int32_t wk_runner_last_ortho(const WkRunnerHandle* h, WkOrthoToken* out);

/* ---- library info ---- */
const char* wk_shorthand_version(void);
int32_t wk_shorthand_abi_version(void);

#ifdef __cplusplus
}  /* extern "C" */
#endif

#endif /* WK_SHORTHAND_CAPI_H */
