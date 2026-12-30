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

/* ---- library info ---- */
const char* wk_shorthand_version(void);
int32_t wk_shorthand_abi_version(void);

/* ---- additive built-in Korean physical prompt synthesizer (ABI 4 unchanged) ----
 * Header-only core in synth_korean.hpp: UTF-8 Hangul text -> 16 kHz mono int16 PCM
 * (source-filter physical formants, deterministic splitmix64 noise, f0_hz = 0 pure
 * voiceless whisper).  No existing struct or export changed; these are new symbols.
 * wk_synth_korean_pcm writes into the caller buffer and performs zero heap
 * allocation during synthesis.  Same config + seed => byte-identical PCM. */
typedef struct WkSynthKoreanConfig {
    int32_t age_group;       /* 0 adult_male, 1 adult_female, 2 child, 3 elder_male, 4 elder_female */
    double f0_hz;            /* <0 = age-group default; 0 = pure voiceless whisper */
    double breathy_ratio;    /* <0 = default 0.35 (1.0 when f0_hz == 0); 0..1 */
    double tempo;            /* duration scale 0.25..4.0 (default 1.0) */
    double tract_len_cm;     /* <0 = age-group default (17.5 / 14.1 / 10.8 / 17.8 / 14.4) */
    double wall_loss;        /* <0 = auto (prompt_mode ? 0.4 : 0.0); 0..1 soft oral-wall loss */
    uint64_t seed;           /* deterministic PRNG seed */
    int32_t prompt_mode;     /* 1 = clean prompt-listening fades + punctuation pauses */
    int32_t speaker_hint;    /* <0 = none; 0..255 coarse wkhush speaker_hint inverse map */
    int32_t ortho_voice;     /* <0 = none; 0 voiceless / 1 breathy / 2 voiced (#1654 inverse) */
    const double* pitch_hz;  /* optional per-syllable f0 Hz array (0 = whispered syllable) */
    int32_t pitch_count;     /* element count of pitch_hz */
} WkSynthKoreanConfig;

typedef struct WkSynthKoreanResult {
    size_t samples;          /* total samples for the full text */
    size_t written;          /* samples written to out (<= out_cap) */
    double duration_ms;
    double rms_dbfs;         /* RMS of the written int16 output */
    int32_t voiced_mode;     /* 1 = voiced, 0 = voiceless whisper */
    int32_t truncated;       /* 1 = samples > written (out_cap too small) */
    double f0_hz;            /* resolved global f0 (0 = voiceless) */
    double breathy_ratio;    /* resolved */
    double tract_len_cm;     /* resolved */
    double tempo;            /* resolved */
    double wall_loss;        /* resolved */
    double tilt_db;          /* speaker-hint high-band shelf in dB (0 = none) */
} WkSynthKoreanResult;

void wk_synth_korean_config_default(WkSynthKoreanConfig* cfg);
/* Full sample count for the text (no output written). */
size_t wk_synth_korean_length(const WkSynthKoreanConfig* cfg, const char* text);
/* Writes min(total, out_cap) int16 samples to out; returns the full sample count.
 * Zero heap allocation; out_cap is never exceeded.  res may be NULL. */
size_t wk_synth_korean_pcm(const WkSynthKoreanConfig* cfg, const char* text,
                           int16_t* out, size_t out_cap, WkSynthKoreanResult* res);

/* ---- additive wkhush synth v2 residual repairs (ABI 4 + WkSynthKoreanConfig unchanged) ----
 * Opt-in fixes from the 54-pair residual study (.synth-residual-check/REPORT.md),
 * calibrated v2.1 against 24 real human FLEURS ko_kr sentences:
 *   natural_glottal : rank-1 low-band glottal weight H1 x 1.35 / H2 x 1.1
 *                     (h1_boost/h2_boost fine-tune); adult_female preset stays 210 Hz.
 *   residual_v2     : rank-2/3 bundle (implies natural_glottal): harmonics to 7.6 kHz +
 *                     parallel F5/F6 (3.3/5.5 kHz) high-band branch with radiation
 *                     pre-emphasis, attack-localized breath gating, 35 ms vowel attack /
 *                     90 ms vowel release, natural f0 declination capped at -0.5 semitone
 *                     (an explicit pitch_track always wins).
 * Defaults (all flags 0 / auto) leave the legacy synth output byte-identical.
 * Zero heap allocation during synthesis; out_cap is never exceeded. */
typedef struct WkSynthKoreanConfigV2 {
    WkSynthKoreanConfig base; /* unchanged ABI v4 synth config */
    double h1_boost;          /* <0 = auto (1.35 natural glottal, else 1.0); 0.25..4 */
    double h2_boost;          /* <0 = auto (1.1, or derived from h1_boost); 0.25..4 */
    int32_t natural_glottal;  /* 1 = rank-1 glottal low-band weight (female preset stays 210) */
    int32_t residual_v2;      /* 1 = rank-2/3 bundle (implies natural_glottal) */
    int32_t f0_contour;       /* -1 auto (on with residual_v2); 0 off; 1 on */
} WkSynthKoreanConfigV2;

void wk_synth_korean_config_default_v2(WkSynthKoreanConfigV2* cfg);
size_t wk_synth_korean_length_v2(const WkSynthKoreanConfigV2* cfg, const char* text);
size_t wk_synth_korean_pcm_v2(const WkSynthKoreanConfigV2* cfg, const char* text,
                              int16_t* out, size_t out_cap, WkSynthKoreanResult* res);

#ifdef __cplusplus
}  /* extern "C" */
#endif

#endif /* WK_SHORTHAND_CAPI_H */
