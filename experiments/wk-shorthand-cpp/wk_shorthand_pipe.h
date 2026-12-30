/* wk_shorthand_pipe.h — opt-in NDJSON pipe over the WK Shorthand C ABI events.
 *
 * Default OFF: a runner keeps delivering its existing WkEventCallback events
 * exactly as before until the host calls wk_runner_enable_pipe().  The pipe
 * maps one WkCapiEvent onto one flat NDJSON row (schema v1) that the AppBot
 * live-row rendering contract consumes:
 *
 *   {"seq":0,"ts_ms":250,"source":"wk-shorthand","kind":"syllable",
 *    "track_id":"wk:syl:0","echo_suppressed":false,"tempo_delta":0.000,
 *    "status":"active"}
 *
 * Exactly eight keys, scalar values only.  No PCM, no file name, no text and
 * no device/account identifier: a row carries event numbers and the fixed
 * producer id only.
 *
 * Field -> AppBot live-row contract (android-appbot .../ui):
 *   seq              monotonic row sequence (stale/duplicate rows are dropped)
 *   ts_ms            event time from stream start; maps to Row.startSeconds
 *                    (ts_ms / 1000f) and DictationLiveProgress tenths (ts_ms / 100)
 *   source           genuine producer stream id -> DictationLiveRows.Row.streamId
 *   kind             "syllable" | "rejected" | "echo_suppressed" | "tempo_hint"
 *   track_id         provider-owned transient track id -> Row.trackId (nullable)
 *   echo_suppressed  true only for kind "echo_suppressed" (echo must not open a row)
 *   tempo_delta      signed relative tempo estimate (ratio_est - 1), + = faster;
 *                    0.000 unless kind == "tempo_hint"
 *   status           "active" | "ignored" | "ended" -> Row.sourceState
 *                    (active -> ACTIVE, ended -> ENDED, ignored -> no row change)
 *
 * Sink: one complete line (including '\n') per call.  A NULL sink writes the
 * same lines to stdout (NDJSON stream).
 */
#ifndef WK_SHORTHAND_PIPE_H
#define WK_SHORTHAND_PIPE_H

#include <stddef.h>
#include <stdint.h>

#include "wk_shorthand_capi.h"

#ifdef __cplusplus
extern "C" {
#endif

#define WK_PIPE_SCHEMA_VERSION 1
#define WK_PIPE_FP_SCHEMA_VERSION 1
#define WK_PIPE_SELF_SCHEMA_VERSION 1

/* Fixed producer id carried by every row (never a speaker label). */
#define WK_PIPE_SOURCE_ID "wk-shorthand"
/* Producer id of a self-voice tag row (the wkhush --speak voice came back). */
#define WK_PIPE_SELF_SOURCE_ID "wkhush_voice"

/* Receives one complete NDJSON line (trailing '\n' included). */
typedef void (*WkPipeSink)(const char* line, size_t len, void* user);

/* Pipe options.  wk_pipe_config_default() fills every flag with 1: all four
 * event kinds are mapped 1:1 (the pipe itself is the opt-in, see below). */
typedef struct WkPipeConfig {
    int32_t emit_syllable; /* WK_EV_SYLLABLE       -> status "active" */
    int32_t emit_rejected; /* WK_EV_REJECTED       -> status "ignored" */
    int32_t emit_echo;     /* WK_EV_ECHO_SUPPRESSED -> status "ignored", echo_suppressed true */
    int32_t emit_tempo;    /* WK_EV_TEMPO_HINT     -> status "active", tempo_delta != 0 */
    int32_t emit_ended;    /* wk_pipe_finish() emits one terminal row: kind "syllable", status "ended" */
} WkPipeConfig;

typedef struct WkPipe WkPipe;

void wk_pipe_config_default(WkPipeConfig* cfg);
WkPipe* wk_pipe_create(const WkPipeConfig* cfg /* NULL = defaults */, WkPipeSink sink /* NULL = stdout */, void* user);
void wk_pipe_destroy(WkPipe* p);
void wk_pipe_set_sink(WkPipe* p, WkPipeSink sink, void* user);
/* New stream/session: clears seq, timestamps, parent ring and counters. */
void wk_pipe_reset(WkPipe* p);

/* Feed one C-ABI event.  Returns 1 when a row was written, 0 when filtered out. */
int wk_pipe_push_event(WkPipe* p, const WkCapiEvent* ev);
/* Close the stream: emits one status "ended" row for the last accepted track
 * (when enabled and any syllable row exists).  Calling it again is a no-op. */
int wk_pipe_finish(WkPipe* p);

uint64_t wk_pipe_rows_emitted(const WkPipe* p);
uint64_t wk_pipe_rows_filtered(const WkPipe* p);
int32_t wk_pipe_schema_version(void);
const char* wk_pipe_source_id(void);

/* ---- opt-in fingerprint extension (default OFF) ---------------------------
 * When enabled every row keeps the eight base keys in the same order and
 * appends twelve scalar keys (tempo_delta stays in the base set):
 *   speaker_hint  anonymous 0..255 session tag from running mean bc1/bc2
 *   rhythm_hz     1 / period_s (Hz); carried for rows without a boundary period
 *   noise_mask    bit0 low energy (rms < 0.001), bit1 noise-like (valley >= 0.70),
 *                 bit2 masked event (rejected / echo-suppressed)
 *   echo_parent   parent candidate id (integer) or null
 *   bc1..bc6      8-band log-energy DCT-II k=1..6 of the boundary frame
 *   vtl_est       uncalibrated 8-band centroid VTL proxy (cm, 0 = no frame)
 *   rps_delta     syllable rhythm change vs the previous accepted syllable (Hz)
 * Still scalar-only: no PCM, no path, no text, no device/account identifier.
 * Default OFF -> rows remain the exact eight-key schema v1 above. */
void wk_pipe_set_fingerprints(WkPipe* p, int enabled);
int wk_pipe_fingerprints_enabled(const WkPipe* p);

/* ---- opt-in self-voice extension (default OFF) ----------------------------
 * When enabled every row keeps its existing keys and appends four scalar keys:
 *   self_suppressed  true only for kind "self_voice" (dropped from the user transcript)
 *   self_lag_ms      detected loopback delay in ms (0.000 on other rows)
 *   self_sim         self-voice match score 0..1 (0.000 on other rows)
 *   self_ref         reference (speak) id for a self_voice row, null otherwise
 * A self-voice row itself is:
 *   source "wkhush_voice", kind "self_voice", track_id "wk:self:<ref-id>",
 *   echo_suppressed false, tempo_delta 0.000, status "ignored".
 * Default OFF -> rows remain the exact eight-key schema v1. */
void wk_pipe_set_self_voice(WkPipe* p, int enabled);
int wk_pipe_self_voice_enabled(const WkPipe* p);

/* ---- opt-in syllable T-zero extension (default OFF) ------------------------
 * When enabled every row keeps its existing keys and appends four scalar keys
 * (from the event-triggered onset FFT of the accepted syllable event):
 *   t0_ms             syllable T-zero: common phase-zero origin, stream ms (0.1 ms)
 *   ipc               inter-band phase coherence 0..1
 *   mixed_guard       Mixed Guard Band energy share 0..1
 *   aligned_residual  energy-weighted mean |wrapped phase residual| after the
 *                     t0 zero-point alignment phi_aligned[k] = wrap(phi[k] + 2*pi*k*t0/N),
 *                     radians 0..pi (3.142 when no coherent t0 estimate exists)
 * Non-syllable rows (rejected / echo_suppressed / tempo_hint / self_voice / ended)
 * carry 0.000 for all four (no onset FFT was executed for them).
 * Default OFF -> rows remain the exact eight-key schema v1 above. */
void wk_pipe_set_phase0(WkPipe* p, int enabled);
int wk_pipe_phase0_enabled(const WkPipe* p);

/* ---- opt-in speaker-hint grid recalibration (default OFF) ------------------
 * speaker_hint stays the anonymous 4-bit x 4-bit session grid (0..255) over
 * the running mean bc1 / bc2 of accepted syllables.  The original bc2 (low
 * nibble) grid assumed a running mean in [-12, -4] and saturated at q2 = 15
 * (4 of the 8 bits dead) on real speech and music.  When enabled only, the
 * bc2 grid becomes 16 bins of 0.4 over running mean bc2 [-5.4, +1.0]
 * (centre 0.4*k - 5.2, k = 0..15), covering the measured real-audio range.
 * The q1 (bc1) grid is unchanged.  Affects speaker_hint on fingerprint rows
 * only; default OFF -> every row is byte-identical to the default path. */
void wk_pipe_set_hint_calib(WkPipe* p, int enabled);
int wk_pipe_hint_calib_enabled(const WkPipe* p);

/* ---- opt-in orthogonal token extension (default OFF) ----------------------
 * When enabled every row keeps its existing keys in the same order and appends
 * four scalar keys from the opt-in syllable token (wk_runner_set_ortho):
 *   ortho_coda   0 open | 1 plosive | 2 nasal | 3 liquid
 *   ortho_hell   0 | 1 (diphthong / formant transition)
 *   ortho_voice  0 unvoiced | 1 breathy | 2 voiced
 *   ortho_bits   5-bit binary string "cc h vv" (MSB -> LSB: coda, hell, voice)
 * Non-syllable rows (rejected / echo_suppressed / tempo_hint / self_voice /
 * ended) carry 0, 0, 0, "00000".  There is no duration bit.  The token is
 * passed beside the unchanged WkCapiEvent (wk_pipe_push_event_ortho); a plain
 * wk_pipe_push_event() row carries zeros.  Default OFF -> rows are unchanged. */
void wk_pipe_set_ortho(WkPipe* p, int enabled);
int wk_pipe_ortho_enabled(const WkPipe* p);
int wk_pipe_push_event_ortho(WkPipe* p, const WkCapiEvent* ev, const WkOrthoToken* ortho);

/* ---- runner integration (opt-in, default OFF) -----------------------------
 * A runner created by wk_runner_create() has no pipe: its event path is the
 * existing callback only.  wk_runner_enable_pipe() attaches a pipe to that
 * handle; from then on every event is formatted to NDJSON rows (in addition
 * to the callback, when one is set).  wk_runner_destroy() frees the pipe. */
int wk_runner_enable_pipe(WkRunnerHandle* h, const WkPipeConfig* cfg /* NULL = defaults */,
                          WkPipeSink sink /* NULL = stdout */, void* user);
/* Fingerprint extension on the runner's pipe (default OFF; no-op without a pipe). */
void wk_runner_set_pipe_fingerprints(WkRunnerHandle* h, int enabled);
/* Self-voice extension on the runner's pipe (default OFF; no-op without a pipe). */
void wk_runner_set_pipe_self_voice(WkRunnerHandle* h, int enabled);
/* Syllable T-zero extension on the runner's pipe (default OFF; no-op without a pipe). */
void wk_runner_set_pipe_phase0(WkRunnerHandle* h, int enabled);
/* Speaker-hint grid recalibration on the runner's pipe (default OFF; no-op without a pipe). */
void wk_runner_set_pipe_hint_calib(WkRunnerHandle* h, int enabled);
void wk_runner_disable_pipe(WkRunnerHandle* h);
/* Emits the terminal status "ended" row.  Returns 1 when a row was written. */
int wk_runner_finish_pipe(WkRunnerHandle* h);
/* NULL when no pipe is attached (the default). */
WkPipe* wk_runner_pipe(WkRunnerHandle* h);

#ifdef __cplusplus
}  /* extern "C" */
#endif

#endif /* WK_SHORTHAND_PIPE_H */
