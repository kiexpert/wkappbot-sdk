// synth_korean.hpp — built-in deterministic Korean physical-formant prompt synthesizer.
//
// Header-only C++20, no external dependency beyond the C++ standard library.
// It reads UTF-8 Hangul text and renders 16 kHz mono int16 PCM (whisper / breathy /
// voiced), the inverse counterpart of the wkhush analysis path:
//
//   text (U+AC00..U+D7A3 syllables, 19 initial x 21 medial x 28 final, auto-decomposed;
//         non-Hangul characters become short silence / comma / sentence pauses)
//     -> per-syllable source-filter gestures
//          source : glottal harmonic pulse (voiced, f0 controlled, phase-0 per syllable)
//                   mixed with pink-tilted breath noise by breathy_ratio
//                   (f0_hz = 0 => pure voiceless whisper, breath only)
//          tract  : 4-cascade formant resonators (F1..F4) with tract_len_cm scaling
//                   (17.5 adult male / 14.1 adult female / 10.8 child / 17.8 elder)
//          wall   : optional soft oral-wall loss (wall_loss 0..1): F1-weighted formant
//                   bandwidth widening (B1 > B2 > B3 > B4) + first-order high-frequency
//                   tissue low-pass, to soften the metallic rigid-tube tone
//          coarticulation : 8 ms raised-cosine boundary crossfade between syllables,
//                   8..12 ms event envelopes, punctuation pauses
//     -> two-pass soft RMS normalisation (target -18 dBFS, soft limiter) -> int16 mono
//
// Determinism: splitmix64 PRNG (noise stream) + fixed-point-free arithmetic; the same
// config and seed give byte-identical PCM.  The streaming core performs no heap
// allocation (fixed stack state; the caller supplies the PCM buffer).
//
// Analysis <-> synthesis round-trip knobs (coarse, documented approximations):
//   speaker_hint 0..255 : wkhush speaker_hint byte (q1 high nibble = running-mean bc1
//       grid q1 + 8.0; q2 low nibble = calibrated bc2 grid 0.4*q2 - 5.2, [-5.4, +1.0]).
//       Inverse mapping: bc1 -> high-band shelf tilt / relative tract length / f0 scale
//       (dark low-band-heavy hint -> longer tract, lower f0, duller shelf; bright hint
//       -> the reverse); bc2 -> coarse breathy_ratio (mid-band-heavy -> clearer voiced,
//       edge-heavy -> breathier).  It is a 1-byte coarse spectral-envelope / phonation
//       style approximation, NOT individual timbre (identity) reconstruction.
//   ortho_voice 0|1|2 : inverse of the #1654 --ortho voice 2-bit token:
//       0 = pure voiceless whisper (f0 0, breathy 1.0), 1 = breathy (breathy ~0.5),
//       2 = voiced (breathy ~0.0).
//   pitch_track : optional per-syllable f0 list in Hz or note names (C4, D#4, ...;
//       A4 = 440 Hz); 0 = that syllable is whispered.  A short last note repeats; a
//       35 ms raised-cosine portamento glides between voiced syllables.
//
// Residual-v2 opt-in repairs (off by default => legacy output is byte-identical):
//   natural_glottal : rank-1 glottal low-band weight (H1 x 1.35, H2 x 1.1 via
//       h1_boost/h2_boost); adult_female preset stays 210 Hz (v2.1 real-human
//       calibration restored it from 180 Hz: 24 FLEURS ko_kr sentences, female median 211 Hz).
//   residual_v2     : rank-2/3 bundle (implies natural_glottal): voiced harmonics to
//       7.6 kHz + parallel F5/F6 (3.3/5.5 kHz) high-band resonance branch with radiation
//       pre-emphasis, breath-noise gating concentrated on the attack, 35 ms vowel
//       attack / 90 ms vowel release ramps, and natural f0 declination contour
//       capped at -0.5 semitone (v2.1 calibration).
//   f0_contour      : sentence/syllable f0 declination (auto-on with residual_v2; an
//       explicit pitch_track always wins).
//
// Explicit scalar options (f0_hz / breathy_ratio / tract_len_cm) take precedence over
// speaker_hint and ortho_voice fields; pitch_track overrides the per-syllable f0.
#ifndef WK_SYNTH_KOREAN_HPP
#define WK_SYNTH_KOREAN_HPP

#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace wk {
namespace ksynth {

inline constexpr int kSampleRate = 16000;
inline constexpr double kPi = 3.14159265358979323846;
inline constexpr double kTwoPi = 6.28318530717958647692;
inline constexpr int kXfade = 128;        // 8 ms syllable boundary crossfade
inline constexpr int kFormantBlock = 80;  // 5 ms formant/f0 interpolation step
inline constexpr int kFadeIn = 128;       // 8 ms utterance fade-in
inline constexpr int kFadeOut = 160;      // 10 ms utterance fade-out
inline constexpr int kMaxHarmonics = 96;  // residual-v2 harmonic cap (7.6 kHz at f0 >= 79 Hz)
inline constexpr int kLegacyMaxHarmonics = 48;  // default path harmonic cap (unchanged)
inline constexpr double kTargetRmsDbfs = -18.0;
inline constexpr double kTractRefCm = 17.5;

// ---- residual-v2 (rank 2/3 residual repairs) constants -------------------------
inline constexpr double kV2HarmonicMaxHz = 7600.0;  // was 3200 Hz
inline constexpr double kV2AttackMs = 35.0;         // vowel attack ramp (was 8 ms)
inline constexpr double kV2ReleaseMs = 90.0;        // vowel release ramp (was 10 ms; v2.1: 70 -> 90 ms)
inline constexpr double kV2VowelDecay = 0.24;       // v2 linear vowel decay (was 0.12)
inline constexpr double kV2BreathOnsetMs = 12.0;    // breath noise stays full at the attack
inline constexpr double kV2BreathRampMs = 40.0;     // smooth glide down into the steady vowel
inline constexpr double kV2BreathSteady = 0.62;     // breath weight multiplier in voiced steady state
inline constexpr double kV2BreathRelease = 0.90;    // breath weight multiplier at the vowel release
// Parallel high-band resonance branch (F5/F6 resonators, tract-scaled).  v2.1
// calibration against 24 real human FLEURS ko_kr sentences: F5 stays at 3.3 kHz
// (moving it to 4.5 kHz overfilled 4.8-7.1 kHz, where the human sentences already
// show synthetic excess in the ref-synth shape residual: human total 2297 -> 2423
// dB^2, Edge 2822 -> 2953, 18-item 1892 -> 1962); F6 moved 4.6 -> 5.5 kHz.
inline constexpr double kV2F5Hz = 3300.0;
inline constexpr double kV2F5Bw = 900.0;
inline constexpr double kV2F6Hz = 5500.0;
inline constexpr double kV2F6Bw = 1000.0;
inline constexpr double kV2F5Gain = 0.32;
inline constexpr double kV2F6Gain = 0.05;
inline constexpr double kV2RadCoef = 0.35;          // radiation pre-emphasis (1 - a z^-1)
inline constexpr double kV2F0ContourRate = 22.0;    // semitones / s of voiced time
inline constexpr double kV2F0ContourFloor = -0.5;   // semitones cap per phrase (v2.1: -6 -> -0.5)
// ---- natural glottal (rank 1) constants ----------------------------------------
// v2.1: H1 1.8 -> 1.35, H2 1.25 -> 1.1 (24-sentence human H1-H2 ~2.5-3 dB, not Edge's 7 dB)
inline constexpr double kNaturalH1Boost = 1.35;
inline constexpr double kNaturalH2Boost = 1.1;
inline constexpr double kNaturalFemaleF0 = 210.0;   // v2.1: adult_female preset stays 210 Hz (was 180)

// ---------------------------------------------------------------- age presets
enum AgeGroup : int {
    kAgeAdultMale = 0,
    kAgeAdultFemale = 1,
    kAgeChild = 2,
    kAgeElderMale = 3,
    kAgeElderFemale = 4,
    kAgeCount = 5,
};
struct AgePreset {
    double tract_len_cm;
    double f0_hz;
};
// Vocal-tract length presets from the brief: male 17.5 / female 14.1 / child 10.8 /
// elder male 17.8 (cm).  Elder female 14.4 cm, slightly longer as the tract relaxes.
inline constexpr AgePreset kAgePresets[kAgeCount] = {
    {17.5, 120.0},  // adult_male
    {14.1, 210.0},  // adult_female
    {10.8, 280.0},  // child
    {17.8, 105.0},  // elder_male
    {14.4, 190.0},  // elder_female
};

// ---------------------------------------------------------------- config
struct Config {
    int age_group = kAgeAdultMale;
    double f0_hz = -1.0;         // <0: age-group default; 0: pure voiceless whisper
    double breathy_ratio = -1.0; // <0: default 0.35 (1.0 when voiceless)
    double tempo = 1.0;          // duration scale 0.25..4.0
    double tract_len_cm = -1.0;  // <0: age-group default
    double wall_loss = -1.0;     // <0: auto (prompt_mode ? 0.4 : 0.0); 0..1
    uint64_t seed = 20261230ULL;
    bool prompt_mode = false;
    int speaker_hint = -1;       // -1: none; 0..255: coarse analysis -> synthesis hint
    int ortho_voice = -1;        // -1: none; 0 voiceless / 1 breathy / 2 voiced
    const double* pitch_hz = nullptr;  // optional per-syllable f0 Hz (0 = whisper)
    int pitch_count = 0;
    // residual-v2 opt-in repairs (defaults off => legacy output byte-identical)
    bool natural_glottal = false;
    bool residual_v2 = false;
    double h1_boost = -1.0;      // <0: auto (1.35 with natural_glottal, else 1.0); 0.25..4
    double h2_boost = -1.0;      // <0: auto (1.1; or derived from h1_boost); 0.25..4
    int f0_contour = -1;         // -1: auto (on with residual_v2); 0 off; 1 on
};

struct HintDecode {
    int q1 = 0;         // bc1 high nibble 0..15 (grid centre bc1 = q1 + 8.0)
    int q2 = 0;         // bc2 low nibble 0..15 (calibrated grid centre 0.4*q2 - 5.2)
    double bc1 = 8.0;
    double bc2 = -5.2;
    double tilt_db = 0.0;    // high-band shelf: q1=0 -> +9 dB bright, q1=15 -> -9 dB dark
    double tract_scale = 1.0;  // 0.90 .. 1.10 relative vocal-tract length
    double f0_scale = 1.0;     // 1.08 .. 0.88 coarse pitch scale
    double breathy = 0.12;     // 0.12 .. 0.70 coarse breathiness from bc2
};

inline HintDecode decode_speaker_hint(int hint) {
    HintDecode h;
    if (hint < 0) hint = 0;
    if (hint > 255) hint = 255;
    h.q1 = (hint >> 4) & 0xF;
    h.q2 = hint & 0xF;
    h.bc1 = (double)h.q1 + 8.0;                // wkhush q1 grid centre
    h.bc2 = 0.4 * (double)h.q2 - 5.2;          // #1586 hint-calib bc2 grid centre
    const double t1 = (double)h.q1 / 15.0;
    const double t2 = (double)h.q2 / 15.0;
    h.tilt_db = (1.0 - 2.0 * t1) * 9.0;        // bright (+9 dB) .. dark (-9 dB)
    h.tract_scale = 0.90 + 0.20 * t1;          // short/bright .. long/dark
    h.f0_scale = 1.08 - 0.20 * t1;
    h.breathy = 0.12 + 0.58 * t2;              // clear (bc2 low) .. breathy (bc2 high)
    return h;
}

struct Resolved {
    double f0_hz = 120.0;
    double breathy_ratio = 0.35;
    double tempo = 1.0;
    double tract_len_cm = 17.5;
    double wall_loss = 0.0;
    double tilt_db = 0.0;
    bool prompt_mode = false;
    bool has_hint = false;
    int ortho_voice = -1;
    const double* pitch_hz = nullptr;
    int pitch_count = 0;
    int voiced_mode = 1;  // summary: 1 voiced, 0 voiceless whisper
    uint64_t seed = 20261230ULL;
    bool natural_glottal = false;
    bool residual_v2 = false;
    bool f0_contour = false;
    double h1_boost = 1.0;
    double h2_boost = 1.0;
};

// Precedence (highest first): explicit scalar config fields (f0_hz, breathy_ratio,
// tract_len_cm) > ortho_voice > speaker_hint > age-group preset defaults.
// pitch_hz (when non-null) overrides the per-syllable f0 (0 = whispered syllable).
inline Resolved resolve_config(const Config& c) {
    Resolved r;
    int ag = c.age_group;
    if (ag < 0) ag = 0;
    if (ag >= kAgeCount) ag = kAgeCount - 1;
    const AgePreset& ap = kAgePresets[ag];
    const bool explicit_f0 = c.f0_hz >= 0.0;
    const bool explicit_br = c.breathy_ratio >= 0.0;
    const bool explicit_tract = c.tract_len_cm > 0.0;

    r.prompt_mode = c.prompt_mode;
    r.seed = c.seed;
    r.tempo = std::clamp(std::isfinite(c.tempo) ? c.tempo : 1.0, 0.25, 4.0);
    r.wall_loss = c.wall_loss >= 0.0 ? std::clamp(c.wall_loss, 0.0, 1.0)
                                     : (c.prompt_mode ? 0.4 : 0.0);
    // Residual-v2 opt-in repairs: natural_glottal is implied by residual_v2 or by an
    // explicit H1/H2 boost.  Defaults leave h1_boost = h2_boost = 1.0 (legacy path).
    const bool natural = c.natural_glottal || c.residual_v2 || c.h1_boost >= 0.0 || c.h2_boost >= 0.0;
    r.natural_glottal = natural;
    r.residual_v2 = c.residual_v2;
    if (natural) {
        const double h1 = std::isfinite(c.h1_boost) && c.h1_boost >= 0.0
                              ? std::clamp(c.h1_boost, 0.25, 4.0) : kNaturalH1Boost;
        r.h1_boost = h1;
        if (std::isfinite(c.h2_boost) && c.h2_boost >= 0.0) {
            r.h2_boost = std::clamp(c.h2_boost, 0.25, 4.0);
        } else if (std::isfinite(c.h1_boost) && c.h1_boost >= 0.0) {
            r.h2_boost = std::clamp(1.0 + (h1 - 1.0) * 0.3125, 0.25, 4.0);
        } else {
            r.h2_boost = kNaturalH2Boost;
        }
    }
    r.f0_hz = explicit_f0 ? c.f0_hz : ap.f0_hz;
    if (!explicit_f0 && natural && ag == kAgeAdultFemale) r.f0_hz = kNaturalFemaleF0;
    double tract = explicit_tract ? c.tract_len_cm : ap.tract_len_cm;
    double br = explicit_br ? c.breathy_ratio : 0.35;

    if (c.speaker_hint >= 0) {
        const HintDecode h = decode_speaker_hint(c.speaker_hint);
        r.has_hint = true;
        r.tilt_db = h.tilt_db;
        if (!explicit_f0) r.f0_hz *= h.f0_scale;
        if (!explicit_tract) tract *= h.tract_scale;
        if (!explicit_br) br = h.breathy;
    }

    if (c.ortho_voice >= 0 && c.ortho_voice <= 2) {
        r.ortho_voice = c.ortho_voice;
        if (c.ortho_voice == 0) {
            if (!explicit_f0 && !(c.pitch_hz && c.pitch_count > 0)) r.f0_hz = 0.0;
            if (!explicit_br) br = 1.0;
        } else if (c.ortho_voice == 1) {
            if (!explicit_br) br = 0.5;
        } else {
            if (!explicit_br) br = 0.0;
        }
    }

    if (explicit_f0) r.f0_hz = c.f0_hz;
    if (explicit_br) br = c.breathy_ratio;
    if (explicit_tract) tract = c.tract_len_cm;

    if (!std::isfinite(r.f0_hz) || r.f0_hz < 0.0) r.f0_hz = 0.0;
    if (r.f0_hz > 1500.0) r.f0_hz = 1500.0;
    if (!std::isfinite(br)) br = 0.35;
    br = std::clamp(br, 0.0, 1.0);
    if (r.pitch_count == 0 && r.f0_hz == 0.0) br = 1.0;  // voiceless -> breath only
    if (!std::isfinite(tract)) tract = ap.tract_len_cm;
    r.tract_len_cm = std::clamp(tract, 6.0, 30.0);
    r.breathy_ratio = br;
    r.pitch_hz = c.pitch_hz;
    r.pitch_count = c.pitch_hz ? std::max(0, c.pitch_count) : 0;

    if (r.pitch_count > 0) {
        bool any = false;
        for (int i = 0; i < r.pitch_count; ++i) {
            const double p = r.pitch_hz[i];
            if (std::isfinite(p) && p > 0.0) any = true;
        }
        r.voiced_mode = (any && r.breathy_ratio < 1.0) ? 1 : 0;
    } else {
        r.voiced_mode = (r.f0_hz > 0.0 && r.breathy_ratio < 1.0) ? 1 : 0;
    }
    // f0 declination contour: explicit request wins, else auto-on with residual_v2.
    // An explicit pitch track always takes precedence (the contour is suppressed).
    if (c.f0_contour >= 0) r.f0_contour = c.f0_contour != 0;
    else r.f0_contour = r.residual_v2;
    if (r.pitch_count > 0 || r.voiced_mode == 0) r.f0_contour = false;
    return r;
}

// ---------------------------------------------------------------- tables
enum Vowel : int { kVowelA = 0, kVowelEo = 1, kVowelO = 2, kVowelU = 3,
                   kVowelEu = 4, kVowelI = 5, kVowelAe = 6, kVowelE = 7 };

struct FormantSet {
    double f[4];
    double b[4];
};

// Four-cascade Korean formants.  ㅐ and ㅔ are separated (애 F1 550 / F2 2100 vs
// 에 F1 450 / F2 1900) instead of sharing one approximate formant set.
inline constexpr FormantSet kVowels[8] = {
    {{800.0, 1200.0, 2500.0, 3500.0}, {80.0, 90.0, 120.0, 150.0}},    // ㅏ 아
    {{600.0, 1000.0, 2500.0, 3500.0}, {70.0, 90.0, 120.0, 150.0}},    // ㅓ 어
    {{500.0, 900.0, 2500.0, 3500.0}, {65.0, 85.0, 120.0, 150.0}},     // ㅗ 오
    {{350.0, 800.0, 2400.0, 3400.0}, {60.0, 80.0, 120.0, 150.0}},     // ㅜ 우
    {{400.0, 1400.0, 2500.0, 3500.0}, {65.0, 90.0, 120.0, 150.0}},    // ㅡ 으
    {{300.0, 2300.0, 3000.0, 3800.0}, {55.0, 100.0, 140.0, 170.0}},   // ㅣ 이
    {{550.0, 2100.0, 2700.0, 3600.0}, {70.0, 100.0, 130.0, 160.0}},   // ㅐ 애
    {{450.0, 1900.0, 2600.0, 3600.0}, {65.0, 95.0, 130.0, 160.0}},    // ㅔ 에
};

struct Medial {
    uint8_t v1;
    int8_t v2;  // -1: monophthong; otherwise glide v1 -> v2
};
// 21 medial jamo in Unicode order.
inline constexpr Medial kMedials[21] = {
    {kVowelA, -1},  {kVowelAe, -1}, {kVowelI, kVowelA},  {kVowelI, kVowelAe},  // ㅏㅐㅑㅒ
    {kVowelEo, -1}, {kVowelE, -1},  {kVowelI, kVowelEo}, {kVowelI, kVowelE},   // ㅓㅔㅕㅖ
    {kVowelO, -1},  {kVowelU, kVowelA}, {kVowelU, kVowelAe}, {kVowelU, kVowelI}, // ㅗㅘㅙㅚ
    {kVowelI, kVowelO}, {kVowelU, -1}, {kVowelU, kVowelEo}, {kVowelU, kVowelE}, // ㅛㅜㅝㅞ
    {kVowelU, kVowelI}, {kVowelI, kVowelU}, {kVowelEu, -1}, {kVowelEu, kVowelI}, {kVowelI, -1}, // ㅟㅠㅡㅢㅣ
};

enum ConsClass : uint8_t {
    kCSilent = 0, kCStopLax, kCStopTense, kCStopAsp, kCFric, kCFricTense,
    kCAffrLax, kCAffrTense, kCAffrAsp, kCNasal, kCLiquid, kCGlottal,
};
enum MurmurKind : uint8_t { kMurmurN = 0, kMurmurM, kMurmurNg, kMurmurLiquid };

struct InitialSpec {
    uint8_t cls;
    uint8_t murmur;  // MurmurKind for nasal/liquid initials
    double fc, bw;   // burst/frication band
    double closure_ms, event_ms, asp_ms;
};
// 19 initials in Unicode order: ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ
inline constexpr InitialSpec kInitials[19] = {
    {kCStopLax, 0, 1800.0, 700.0, 22.0, 8.0, 16.0},     // ㄱ
    {kCStopTense, 0, 1800.0, 700.0, 28.0, 6.0, 4.0},    // ㄲ
    {kCNasal, kMurmurN, 0.0, 0.0, 0.0, 52.0, 0.0},      // ㄴ
    {kCStopLax, 0, 3600.0, 1200.0, 22.0, 8.0, 16.0},    // ㄷ
    {kCStopTense, 0, 3600.0, 1200.0, 28.0, 6.0, 4.0},   // ㄸ
    {kCLiquid, kMurmurLiquid, 0.0, 0.0, 0.0, 42.0, 0.0},// ㄹ
    {kCNasal, kMurmurM, 0.0, 0.0, 0.0, 52.0, 0.0},      // ㅁ
    {kCStopLax, 0, 1000.0, 500.0, 22.0, 8.0, 16.0},     // ㅂ
    {kCStopTense, 0, 1000.0, 500.0, 28.0, 6.0, 4.0},    // ㅃ
    {kCFric, 0, 5600.0, 2400.0, 8.0, 78.0, 2.0},        // ㅅ
    {kCFricTense, 0, 5600.0, 2400.0, 10.0, 86.0, 0.0},  // ㅆ
    {kCSilent, 0, 0.0, 0.0, 0.0, 0.0, 0.0},             // ㅇ
    {kCAffrLax, 0, 4200.0, 1800.0, 18.0, 30.0, 16.0},   // ㅈ
    {kCAffrTense, 0, 4200.0, 1800.0, 22.0, 26.0, 4.0},  // ㅉ
    {kCAffrAsp, 0, 4500.0, 2000.0, 18.0, 30.0, 55.0},   // ㅊ
    {kCStopAsp, 0, 2200.0, 800.0, 24.0, 10.0, 58.0},    // ㅋ
    {kCStopAsp, 0, 3800.0, 1400.0, 24.0, 10.0, 58.0},   // ㅌ
    {kCStopAsp, 0, 1200.0, 700.0, 24.0, 10.0, 58.0},    // ㅍ
    {kCGlottal, 0, 2200.0, 2800.0, 0.0, 70.0, 0.0},     // ㅎ
};

enum CodaKind : uint8_t { kCodaNone = 0, kCodaStop, kCodaNasal, kCodaLiquid };
struct CodaSpec {
    uint8_t kind;
    uint8_t murmur;  // MurmurKind for nasal/liquid codas
    double fc, bw;   // unreleased-stop burst band
};
// 28 finals (index 0 = no coda) mapped to the 4 coda categories
// none / stop (폐쇄) / nasal (비음) / liquid (유음) under 7-way neutralisation.
inline constexpr CodaSpec kCodas[28] = {
    {kCodaNone, 0, 0.0, 0.0},                 // (none)
    {kCodaStop, 0, 1800.0, 700.0},            // 1 ㄱ
    {kCodaStop, 0, 1800.0, 700.0},            // 2 ㄲ
    {kCodaStop, 0, 1800.0, 700.0},            // 3 ㄳ
    {kCodaNasal, kMurmurN, 0.0, 0.0},         // 4 ㄴ
    {kCodaNasal, kMurmurN, 0.0, 0.0},         // 5 ㄵ
    {kCodaNasal, kMurmurN, 0.0, 0.0},         // 6 ㄶ
    {kCodaStop, 0, 3600.0, 1200.0},           // 7 ㄷ
    {kCodaLiquid, kMurmurLiquid, 0.0, 0.0},   // 8 ㄹ
    {kCodaStop, 0, 1800.0, 700.0},            // 9 ㄺ
    {kCodaNasal, kMurmurM, 0.0, 0.0},         // 10 ㄻ
    {kCodaStop, 0, 1000.0, 500.0},            // 11 ㄼ
    {kCodaLiquid, kMurmurLiquid, 0.0, 0.0},   // 12 ㄽ
    {kCodaLiquid, kMurmurLiquid, 0.0, 0.0},   // 13 ㄾ
    {kCodaStop, 0, 1000.0, 500.0},            // 14 ㄿ
    {kCodaLiquid, kMurmurLiquid, 0.0, 0.0},   // 15 ㅀ
    {kCodaNasal, kMurmurM, 0.0, 0.0},         // 16 ㅁ
    {kCodaStop, 0, 1000.0, 500.0},            // 17 ㅂ
    {kCodaStop, 0, 1000.0, 500.0},            // 18 ㅄ
    {kCodaStop, 0, 3600.0, 1200.0},           // 19 ㅅ
    {kCodaStop, 0, 3600.0, 1200.0},           // 20 ㅆ
    {kCodaNasal, kMurmurNg, 0.0, 0.0},        // 21 ㅇ
    {kCodaStop, 0, 3600.0, 1200.0},           // 22 ㅈ
    {kCodaStop, 0, 3600.0, 1200.0},           // 23 ㅊ
    {kCodaStop, 0, 1800.0, 700.0},            // 24 ㅋ
    {kCodaStop, 0, 3600.0, 1200.0},           // 25 ㅌ
    {kCodaStop, 0, 1000.0, 500.0},            // 26 ㅍ
    {kCodaStop, 0, 3600.0, 1200.0},           // 27 ㅎ
};

inline FormantSet murmur_formants(int kind) {
    switch (kind) {
        case kMurmurN: return FormantSet{{300.0, 1400.0, 2500.0, 3500.0}, {70.0, 120.0, 160.0, 200.0}};
        case kMurmurM: return FormantSet{{280.0, 1000.0, 2300.0, 3400.0}, {70.0, 120.0, 160.0, 200.0}};
        case kMurmurNg: return FormantSet{{300.0, 900.0, 2300.0, 3300.0}, {70.0, 120.0, 160.0, 200.0}};
        default: return FormantSet{{350.0, 1200.0, 2500.0, 3500.0}, {80.0, 130.0, 160.0, 200.0}};
    }
}

// Soft oral-wall bandwidth widening weights: F1 widens most (B1 > B2 > B3 > B4).
inline constexpr double kWallBwWeights[4] = {2.0, 0.8, 0.45, 0.30};

// ---------------------------------------------------------------- PRNG (splitmix64)
struct Rng {
    uint64_t state;
    bool has_spare = false;
    double spare = 0.0;
    explicit Rng(uint64_t seed) : state(seed + 0x9E3779B97F4A7C15ULL) {}
    uint64_t next_u64() {
        uint64_t z = (state += 0x9E3779B97F4A7C15ULL);
        z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ULL;
        z = (z ^ (z >> 27)) * 0x94D049BB133111EBULL;
        return z ^ (z >> 31);
    }
    double uniform01() {
        return (double)(next_u64() >> 11) * (1.0 / 9007199254740992.0);
    }
    double gaussian() {
        if (has_spare) {
            has_spare = false;
            return spare;
        }
        double u1 = uniform01();
        if (u1 < 1e-12) u1 = 1e-12;
        const double u2 = uniform01();
        const double r = std::sqrt(-2.0 * std::log(u1));
        spare = r * std::sin(kTwoPi * u2);
        has_spare = true;
        return r * std::cos(kTwoPi * u2);
    }
};

// ---------------------------------------------------------------- DSP primitives
struct OnePole {
    double y = 0.0;
    static double coeff(double fc) {
        const double f = std::clamp(fc, 20.0, kSampleRate * 0.45);
        return 1.0 - std::exp(-kTwoPi * f / (double)kSampleRate);
    }
    void reset() { y = 0.0; }
    double run(double x, double a) {
        y += a * (x - y);
        return y;
    }
};

// RBJ biquad, transposed direct form II.
struct Biquad {
    double b0 = 1.0, b1 = 0.0, b2 = 0.0, a1 = 0.0, a2 = 0.0;
    double s1 = 0.0, s2 = 0.0;
    void reset() { s1 = s2 = 0.0; }
    void set_bandpass(double fc, double bw) {
        const double q = std::max(0.1, fc / std::max(1e-6, bw));
        const double w0 = kTwoPi * std::clamp(fc, 1.0, kSampleRate * 0.48) / (double)kSampleRate;
        const double alpha = std::sin(w0) / (2.0 * q);
        const double a0 = 1.0 + alpha;
        b0 = alpha / a0;
        b1 = 0.0;
        b2 = -alpha / a0;
        a1 = -2.0 * std::cos(w0) / a0;
        a2 = (1.0 - alpha) / a0;
    }
    void set_lowpass(double fc, double q = 0.7071067811865476) {
        const double w0 = kTwoPi * std::clamp(fc, 1.0, kSampleRate * 0.48) / (double)kSampleRate;
        const double alpha = std::sin(w0) / (2.0 * q);
        const double c = std::cos(w0);
        const double a0 = 1.0 + alpha;
        const double tb = (1.0 - c) * 0.5;
        b0 = tb / a0;
        b1 = 2.0 * tb / a0;
        b2 = tb / a0;
        a1 = -2.0 * c / a0;
        a2 = (1.0 - alpha) / a0;
    }
    void set_highpass(double fc, double q = 0.7071067811865476) {
        const double w0 = kTwoPi * std::clamp(fc, 1.0, kSampleRate * 0.48) / (double)kSampleRate;
        const double alpha = std::sin(w0) / (2.0 * q);
        const double c = std::cos(w0);
        const double a0 = 1.0 + alpha;
        const double tb = (1.0 + c) * 0.5;
        b0 = tb / a0;
        b1 = -2.0 * tb / a0;
        b2 = tb / a0;
        a1 = -2.0 * c / a0;
        a2 = (1.0 - alpha) / a0;
    }
    double run(double x) {
        const double y = b0 * x + s1;
        s1 = b1 * x - a1 * y + s2;
        s2 = b2 * x - a2 * y;
        return y;
    }
};

// Klatt two-pole cascade resonator (unity DC gain):
//   y[n] = A x[n] + B y[n-1] + C y[n-2]
//   C = -exp(-2*pi*BW/sr), B = 2 exp(-pi*BW/sr) cos(2*pi*F/sr), A = 1 - B - C.
struct Res {
    double y1 = 0.0, y2 = 0.0;
    double a = 1.0, b = 0.0, c = 0.0;
    void reset() { y1 = y2 = 0.0; }
    void set(double f, double bw) {
        const double ff = std::clamp(f, 50.0, kSampleRate * 0.45);
        const double bb = std::clamp(bw, 20.0, 3000.0);
        const double r = std::exp(-kPi * bb / (double)kSampleRate);
        c = -r * r;
        b = 2.0 * r * std::cos(kTwoPi * ff / (double)kSampleRate);
        a = 1.0 - b - c;
    }
    double run(double x) {
        const double y = a * x + b * y1 + c * y2;
        y2 = y1;
        y1 = y;
        return y;
    }
};

// ---------------------------------------------------------------- UTF-8 + pitch track
// Decodes one UTF-8 code point; invalid bytes decode to U+FFFD and advance 1 byte.
inline int decode_utf8(const unsigned char* s, uint32_t* cp) {
    const unsigned char c = s[0];
    if (c < 0x80) {
        *cp = c;
        return 1;
    }
    auto cont = [](unsigned char b) { return (b & 0xC0) == 0x80; };
    if ((c & 0xE0) == 0xC0 && cont(s[1])) {
        uint32_t v = ((uint32_t)(c & 0x1F) << 6) | (uint32_t)(s[1] & 0x3F);
        if (v >= 0x80) { *cp = v; return 2; }
    } else if ((c & 0xF0) == 0xE0 && cont(s[1]) && cont(s[2])) {
        uint32_t v = ((uint32_t)(c & 0x0F) << 12) | ((uint32_t)(s[1] & 0x3F) << 6) | (uint32_t)(s[2] & 0x3F);
        if (v >= 0x800) { *cp = v; return 3; }
    } else if ((c & 0xF8) == 0xF0 && cont(s[1]) && cont(s[2]) && cont(s[3])) {
        uint32_t v = ((uint32_t)(c & 0x07) << 18) | ((uint32_t)(s[1] & 0x3F) << 12) |
                     ((uint32_t)(s[2] & 0x3F) << 6) | (uint32_t)(s[3] & 0x3F);
        if (v >= 0x10000 && v <= 0x10FFFF) { *cp = v; return 4; }
    }
    *cp = 0xFFFD;
    return 1;
}

// Parses a comma-separated pitch list: Hz numbers ("220,330,440") or note names
// ("C4,D4,E4", optional # or b; A4 = 440 Hz).  0 = voiceless (whispered) syllable.
// Returns the number of values (>= 1), or -1 on a parse/range error.
inline int parse_pitch_track(const char* list, double* out_hz, int cap) {
    if (!list || !out_hz || cap <= 0) return -1;
    int count = 0;
    const char* p = list;
    while (true) {
        while (*p == ' ' || *p == '\t') ++p;
        const char* start = p;
        while (*p && *p != ',') ++p;
        const char* end = p;
        while (end > start && (end[-1] == ' ' || end[-1] == '\t')) --end;
        if (end <= start || count >= cap) return -1;
        char tok[32];
        const size_t len = (size_t)(end - start);
        if (len >= sizeof(tok)) return -1;
        std::memcpy(tok, start, len);
        tok[len] = '\0';
        double hz = -1.0;
        char* num_end = nullptr;
        const double num = std::strtod(tok, &num_end);
        if (num_end && *num_end == '\0') {
            hz = num;  // numeric Hz (0 = voiceless)
        } else {
            // Note name: [A-Ga-g][#b]?[0-9]
            const char letter = (char)std::toupper((unsigned char)tok[0]);
            static const int kSemitone[7] = {9, 11, 0, 2, 4, 5, 7};  // A B C D E F G
            int semi = -1;
            if (letter >= 'A' && letter <= 'G') semi = kSemitone[letter - 'A'];
            if (semi < 0) return -1;
            const char* q = tok + 1;
            if (*q == '#') { ++semi; ++q; }
            else if (*q == 'b') { --semi; ++q; }
            if (*q < '0' || *q > '9') return -1;
            char* oct_end = nullptr;
            const long octave = std::strtol(q, &oct_end, 10);
            if (!oct_end || *oct_end != '\0' || octave < 0 || octave > 9) return -1;
            const int midi = 12 * ((int)octave + 1) + semi;
            hz = 440.0 * std::pow(2.0, ((double)midi - 69.0) / 12.0);
        }
        if (!std::isfinite(hz)) return -1;
        if (hz != 0.0 && (hz < 40.0 || hz > 2000.0)) return -1;
        out_hz[count++] = hz;
        if (*p == '\0') break;
        ++p;  // skip ','
    }
    return count;
}

// ---------------------------------------------------------------- SHA-256 (hex)
inline void sha256_hex(const void* data, size_t len, char out_hex[65]) {
    static constexpr uint32_t K[64] = {
        0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
        0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
        0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
        0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
        0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
        0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
        0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
        0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u,
    };
    uint32_t h[8] = {0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
                     0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u};
    auto rotr = [](uint32_t x, int n) { return (x >> n) | (x << (32 - n)); };
    auto process = [&](const uint8_t* block) {
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            w[i] = ((uint32_t)block[4 * i] << 24) | ((uint32_t)block[4 * i + 1] << 16) |
                   ((uint32_t)block[4 * i + 2] << 8) | (uint32_t)block[4 * i + 3];
        }
        for (int i = 16; i < 64; ++i) {
            const uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
            const uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], hh = h[7];
        for (int i = 0; i < 64; ++i) {
            const uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            const uint32_t ch = (e & f) ^ (~e & g);
            const uint32_t t1 = hh + S1 + ch + K[i] + w[i];
            const uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            const uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            const uint32_t t2 = S0 + maj;
            hh = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2;
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
    };
    const uint8_t* bytes = static_cast<const uint8_t*>(data);
    size_t off = 0;
    while (off + 64 <= len) { process(bytes + off); off += 64; }
    uint8_t tail[128];
    std::memset(tail, 0, sizeof(tail));
    const size_t rem = len - off;
    if (rem > 0) std::memcpy(tail, bytes + off, rem);
    tail[rem] = 0x80;
    const size_t total_blocks = (rem + 1 + 8 <= 64) ? 1 : 2;
    const uint64_t bits = (uint64_t)len * 8ULL;
    uint8_t* lb = tail + (total_blocks - 1) * 64 + 56;
    for (int i = 0; i < 8; ++i) lb[i] = (uint8_t)(bits >> (56 - 8 * i));
    for (size_t blk = 0; blk < total_blocks; ++blk) process(tail + blk * 64);
    static const char* hex = "0123456789abcdef";
    for (int i = 0; i < 8; ++i) {
        for (int j = 0; j < 4; ++j) {
            const uint8_t byte = (uint8_t)(h[i] >> (24 - 8 * j));
            out_hex[(i * 4 + j) * 2] = hex[byte >> 4];
            out_hex[(i * 4 + j) * 2 + 1] = hex[byte & 0xF];
        }
    }
    out_hex[64] = '\0';
}

// ---------------------------------------------------------------- emitter
// push() runs every raw sample through an 8 ms boundary crossfade delay line.
// Pass 1 measures sum-of-squares + count; pass 2 applies gain, global fades, a soft
// limiter and writes int16 into the caller buffer; pass 3 streams raw doubles to a
// callback (finite-value checks in tests).  No heap allocation in any pass.
struct Emitter {
    int pass = 1;
    double sumsq = 0.0;
    size_t count = 0;
    // pass 2
    double gain = 1.0;
    size_t total = 0;
    int16_t* out = nullptr;
    size_t out_cap = 0;
    size_t written = 0;
    double out_sumsq = 0.0;
    // pass 3
    void (*sink_fn)(double, void*) = nullptr;
    void* sink_user = nullptr;
    // shared 128-sample delay line + raised-cosine boundary crossfade
    double ring[kXfade] = {0.0};
    int ring_head = 0;
    int ring_n = 0;
    double tail[kXfade] = {0.0};
    int xf_i = -1;

    inline void deliver(double v) {
        if (!std::isfinite(v)) v = 0.0;
        if (pass == 1) {
            sumsq += v * v;
            ++count;
            return;
        }
        if (pass == 3) {
            if (sink_fn) sink_fn(v, sink_user);
            ++count;
            return;
        }
        const size_t i = count++;
        double y = v * gain;
        if (total >= (size_t)kFadeIn && i < (size_t)kFadeIn) {
            y *= 0.5 * (1.0 - std::cos(kPi * (double)(i + 1) / (double)kFadeIn));
        }
        if (total > (size_t)kFadeOut && i + (size_t)kFadeOut >= total) {
            const size_t j = total - 1 - i;
            if (j < (size_t)kFadeOut) y *= 0.5 * (1.0 - std::cos(kPi * (double)(j + 1) / (double)kFadeOut));
        }
        const double a = std::fabs(y);
        if (a > 0.8) {
            const double e = 0.8 + 0.2 * std::tanh((a - 0.8) / 0.2);
            y = (y < 0.0) ? -e : e;
        }
        long iv = std::lround(y * 32767.0);
        if (iv > 32767) iv = 32767;
        if (iv < -32768) iv = -32768;
        if (out && i < out_cap) {
            out[i] = (int16_t)iv;
            ++written;
            out_sumsq += (double)iv * (double)iv;
        }
    }
    // One raw sample from the synthesizer.  Normally a 128-sample delay line holds
    // the pending tail; crossing a boundary (xf_i >= 0) overlap-adds the saved tail
    // with the first 128 new samples (raised-cosine weights, true crossfade).
    inline void push(double x) {
        if (xf_i >= 0) {
            const double w = 0.5 * (1.0 - std::cos(kPi * (double)(xf_i + 1) / (double)kXfade));
            const double v = tail[xf_i] * (1.0 - w) + x * w;
            if (++xf_i >= kXfade) xf_i = -1;
            deliver(v);
            return;
        }
        if (ring_n < kXfade) {
            ring[(ring_head + ring_n) % kXfade] = x;
            ++ring_n;
        } else {
            deliver(ring[ring_head]);
            ring[ring_head] = x;
            ring_head = (ring_head + 1) % kXfade;
        }
    }
    // Smooth 8 ms crossfade from the pending tail into the next gesture.
    inline void boundary() {
        if (xf_i >= 0 || ring_n == 0) return;
        for (int i = 0; i < kXfade; ++i) tail[i] = 0.0;
        const int pad = kXfade - ring_n;
        for (int i = 0; i < ring_n; ++i) tail[pad + i] = ring[(ring_head + i) % kXfade];
        ring_n = 0;
        ring_head = 0;
        xf_i = 0;
    }
    inline void finish() {
        if (xf_i >= 0) xf_i = -1;
        for (int i = 0; i < ring_n; ++i) deliver(ring[(ring_head + i) % kXfade]);
        ring_n = 0;
        ring_head = 0;
    }
};

// ---------------------------------------------------------------- renderer state
struct SynthCore {
    const Resolved& r;
    Emitter& em;
    Rng rng;

    // formant cascade + post chain state
    Res res[4];
    OnePole wl_lp;
    OnePole shelf_lp;
    double wl_a = 0.0;
    double shelf_a = 0.0;
    double shelf_gain = 1.0;
    // residual-v2 parallel high-band branch (F5/F6) + radiation pre-emphasis state
    Res hb5, hb6;
    double rad_prev = 0.0;
    // residual-v2 natural f0 declination (semitones, relative to the syllable f0)
    double contour_semi = 0.0;

    // glottal harmonic source state
    double phase = 0.0;
    double prev_voiced_f0 = 0.0;
    bool prev_voiced_valid = false;

    SynthCore(const Resolved& resolved, Emitter& emitter)
        : r(resolved), em(emitter), rng(resolved.seed) {
        if (r.wall_loss > 0.0) {
            const double fc = 7000.0 * std::exp(-1.6 * r.wall_loss);
            wl_a = OnePole::coeff(fc);
        }
        shelf_a = OnePole::coeff(1000.0);
        shelf_gain = std::pow(10.0, r.tilt_db / 20.0);
    }

    void reset_post() {
        wl_lp.reset();
        shelf_lp.reset();
    }
    inline double post(double x) {
        if (r.wall_loss > 0.0) x = wl_lp.run(x, wl_a);
        if (r.tilt_db != 0.0) {
            const double low = shelf_lp.run(x, shelf_a);
            x = low + shelf_gain * (x - low);
        }
        return x;
    }

    int samples_of(double ms) const {
        const double n = ms * r.tempo * (double)kSampleRate / 1000.0;
        if (!std::isfinite(n) || n < 0.0) return 0;
        if (n > 2.0e7) return 20000000;
        return (int)std::llround(n);
    }

    void emit_silence(int n) {
        for (int i = 0; i < n; ++i) em.push(0.0);
    }

    // Band-limited + pink-tilted noise into hp1000 / lp7000 for breath segments.
    struct Breath {
        Biquad hp, lp;
        OnePole pink;
        double pink_a = 0.0;
        void init() {
            hp.set_highpass(1000.0);
            lp.set_lowpass(7000.0);
            pink_a = OnePole::coeff(600.0);
        }
        void reset() {
            hp.reset();
            lp.reset();
            pink.reset();
        }
        double run(double w) {
            double x = hp.run(w);
            x = lp.run(x);
            pink.y += pink_a * (x - pink.y);
            return 0.75 * x + 0.25 * pink.y;
        }
    };

    // ---- voiced / breathy vowel or sonorant murmur -------------------------
    // 4-cascade formant resonators, diphthong glide + f0 portamento blockwise.
    void emit_voiced_segment(const FormantSet& fa, const FormantSet& fb, bool glide,
                             int n, double gain, bool murmur, double pitch_hz) {
        if (n <= 0) return;
        const bool voiced_on = pitch_hz > 0.0 && r.breathy_ratio < 1.0;
        const double wv = voiced_on ? (1.0 - r.breathy_ratio) : 0.0;
        const double wb = voiced_on ? r.breathy_ratio : 1.0;
        const bool v2 = r.residual_v2;

        Breath breath;
        breath.init();
        breath.reset();
        Biquad byp;
        byp.set_highpass(3500.0);
        byp.reset();
        for (int j = 0; j < 4; ++j) res[j].reset();
        hb5.reset();
        hb6.reset();
        rad_prev = 0.0;
        reset_post();

        const double tscale = kTractRefCm / r.tract_len_cm;
        const double f0_target = pitch_hz;
        double f0_from = f0_target;
        int glide_len = 0;
        if (voiced_on && !r.f0_contour && !murmur && prev_voiced_valid && prev_voiced_f0 > 0.0 &&
            std::fabs(prev_voiced_f0 - f0_target) > 1e-6) {
            f0_from = prev_voiced_f0;
            glide_len = std::min(n, (int)std::llround(0.035 * (double)kSampleRate));
        }
        auto contour_at = [&](int i) -> double {
            const double off = std::max(kV2F0ContourFloor,
                                        contour_semi - kV2F0ContourRate * (double)i / (double)kSampleRate);
            return pitch_hz * std::pow(2.0, off / 12.0);
        };
        auto f0_at = [&](int i) -> double {
            if (!voiced_on) return 0.0;
            if (r.f0_contour) return contour_at(i);
            if (glide_len <= 0 || i >= glide_len) return f0_target;
            const double w = 0.5 * (1.0 - std::cos(kPi * (double)i / (double)glide_len));
            return f0_from + (f0_target - f0_from) * w;
        };

        // per-block harmonic tables
        double ha[kMaxHarmonics];
        int hk = 0;
        double hnorm = 1.0;

        const int att = std::min(n, murmur ? 160 : 128);
        const int rel = murmur ? std::min(n, 192) : 0;

        for (int start = 0; start < n; start += kFormantBlock) {
            const int end = std::min(n, start + kFormantBlock);
            // formant coefficients at block mid (tract-scaled, wall-loss widened)
            const double u_mid = n > 1 ? ((double)start + (double)(end - 1)) * 0.5 / (double)(n - 1) : 0.0;
            for (int j = 0; j < 4; ++j) {
                const double f = glide ? (fa.f[j] + (fb.f[j] - fa.f[j]) * u_mid) : fa.f[j];
                const double bw = glide ? (fa.b[j] + (fb.b[j] - fa.b[j]) * u_mid) : fa.b[j];
                const double wl_bw = 1.0 + r.wall_loss * kWallBwWeights[j];
                res[j].set(f * tscale, bw * tscale * wl_bw);
            }
            double f0_blk0 = voiced_on ? f0_at(start) : 0.0;
            double f0_blk1 = voiced_on ? f0_at(end - 1) : 0.0;
            if (voiced_on) {
                const double fmid = std::max(40.0, 0.5 * (f0_blk0 + f0_blk1));
                const int hcap = v2 ? kMaxHarmonics : kLegacyMaxHarmonics;
                hk = (int)std::floor((v2 ? kV2HarmonicMaxHz : 3200.0) / fmid);
                if (hk < 1) hk = 1;
                if (hk > hcap) hk = hcap;
                double sq = 0.0;
                for (int k = 0; k < hk; ++k) {
                    double ak = std::pow((double)(k + 1), -1.1);
                    if (k == 0) ak *= r.h1_boost;
                    if (k == 1) ak *= r.h2_boost;
                    ha[k] = ak;
                    sq += ak * ak;
                }
                hnorm = 1.0 / std::sqrt(0.5 * sq + 1e-18);
            }
            if (v2) {
                hb5.set(kV2F5Hz * tscale, kV2F5Bw * tscale);
                hb6.set(kV2F6Hz * tscale, kV2F6Bw * tscale);
            }
            const double df0 = (end > start + 1 && voiced_on) ? (f0_blk1 - f0_blk0) / (double)(end - start - 1) : 0.0;
            for (int i = start; i < end; ++i) {
                double voiced = 0.0;
                if (voiced_on) {
                    const double f0_now = f0_blk0 + df0 * (double)(i - start);
                    phase += f0_now / (double)kSampleRate;
                    if (phase >= 1.0) phase -= std::floor(phase);
                    if (phase < 0.0) phase = 0.0;
                    const double ang = kTwoPi * phase;
                    const double c1 = std::cos(ang), s1 = std::sin(ang);
                    double ck = 1.0, sk = 0.0, sum = 0.0;
                    for (int k = 0; k < hk; ++k) {
                        const double nc = ck * c1 - sk * s1;
                        const double ns = sk * c1 + ck * s1;
                        ck = nc;
                        sk = ns;
                        sum += ha[k] * sk;
                    }
                    voiced = sum * hnorm;
                }
                const double nb = breath.run(rng.gaussian()) * 1.15;
                double wb_t = wb;
                if (v2 && voiced_on && !murmur && wb > 0.0) {
                    // Breath gating: full breath noise localized on the attack, reduced
                    // smoothly in the voiced steady state, easing back at the release.
                    const int g_on = std::min(n, samples_of(kV2BreathOnsetMs));
                    const int g_tr = std::max(1, std::min(n, samples_of(kV2BreathRampMs)));
                    const int g_rl = std::min(n, samples_of(kV2ReleaseMs));
                    double g = kV2BreathSteady;
                    if (i < g_on) {
                        g = 1.0;
                    } else if (i < g_on + g_tr) {
                        const double w = 0.5 * (1.0 - std::cos(kPi * (double)(i - g_on) / (double)g_tr));
                        g = 1.0 + (kV2BreathSteady - 1.0) * w;
                    }
                    if (i >= n - g_rl) {
                        const double w = 0.5 * (1.0 - std::cos(kPi * (double)(n - 1 - i) / (double)g_rl));
                        g = g + (kV2BreathRelease - g) * w;
                    }
                    wb_t = wb * g;
                }
                const double mix = wv * voiced + wb_t * nb;
                double y = mix;
                for (int j = 0; j < 4; ++j) y = res[j].run(y);
                if (wb > 0.0) y += 0.35 * wb_t * byp.run(nb);
                if (v2 && voiced_on) {
                    // Parallel F5/F6 high-band branch with radiation pre-emphasis (+6 dB/oct
                    // style 1 - a z^-1) so 3.2-7.6 kHz harmonics follow the voiced envelope.
                    const double rad = voiced - kV2RadCoef * rad_prev;
                    rad_prev = voiced;
                    y += kV2F5Gain * hb5.run(rad) + kV2F6Gain * hb6.run(rad);
                }
                y = post(y);

                double env;
                if (murmur) {
                    env = 1.0;
                    if (i < att) env *= 0.5 * (1.0 - std::cos(kPi * (double)(i + 1) / (double)att));
                    if (i >= n - rel) {
                        const int j = n - 1 - i;
                        env *= 0.5 * (1.0 - std::cos(kPi * (double)(j + 1) / (double)rel));
                    }
                } else if (v2) {
                    const double u = n > 1 ? (double)i / (double)(n - 1) : 0.0;
                    env = 1.0 - kV2VowelDecay * u;
                    const int a2 = std::min(n, samples_of(kV2AttackMs));
                    const int r2 = std::min(n, samples_of(kV2ReleaseMs));
                    if (i < a2) env *= 0.5 * (1.0 - std::cos(kPi * (double)(i + 1) / (double)a2));
                    if (i >= n - r2) {
                        const int j = n - 1 - i;
                        env *= 0.5 * (1.0 - std::cos(kPi * (double)(j + 1) / (double)r2));
                    }
                } else {
                    const double u = n > 1 ? (double)i / (double)(n - 1) : 0.0;
                    env = 1.0 - 0.12 * u;
                    if (i < att) env *= 0.5 * (1.0 - std::cos(kPi * (double)(i + 1) / (double)att));
                }
                em.push(y * env * gain);
            }
        }
        if (voiced_on) {
            if (r.f0_contour) {
                contour_semi = std::max(kV2F0ContourFloor,
                                        contour_semi - kV2F0ContourRate * (double)n / (double)kSampleRate);
            }
            if (!murmur) {
                prev_voiced_f0 = r.f0_contour ? contour_at(n - 1) : f0_target;
                prev_voiced_valid = true;
            }
        }
    }

    // ---- plosive / affricate burst: band noise + phase-0 sine transient ----
    void emit_burst(int n, double fc, double bw, double gain) {
        if (n <= 0) return;
        Biquad bp;
        bp.set_bandpass(fc, bw);
        const double norm = std::sqrt(5093.0 / std::max(100.0, bw));
        const double tau = std::max(1.0, (double)n / 3.5);
        reset_post();
        for (int i = 0; i < n; ++i) {
            const double y = bp.run(rng.gaussian()) * norm;
            const double ph = kTwoPi * fc * (double)i / (double)kSampleRate;
            const double e = std::exp(-(double)i / tau);
            em.push(post((0.7 * y + 0.3 * std::sin(ph)) * e * gain));
        }
    }

    // ---- sustained fricative noise (ㅅ/ㅆ) --------------------------------
    void emit_frication(int n, double fc, double bw, double gain) {
        if (n <= 0) return;
        Biquad bp;
        bp.set_bandpass(fc, bw);
        const double norm = std::sqrt(5093.0 / std::max(100.0, bw));
        const int ni = std::min(n, 48);  // 3 ms onset
        const int no = std::min(n, 80);  // 5 ms release
        reset_post();
        for (int i = 0; i < n; ++i) {
            double env = 1.0;
            if (i < ni) env *= 0.5 * (1.0 - std::cos(kPi * (double)(i + 1) / (double)ni));
            if (i >= n - no) {
                const int j = n - 1 - i;
                env *= 0.5 * (1.0 - std::cos(kPi * (double)(j + 1) / (double)no));
            }
            em.push(post(bp.run(rng.gaussian()) * norm * env * gain));
        }
    }

    // ---- glottal onset (ㅎ): breath-only smooth noise rise ----------------
    void emit_glottal(int n, double gain) {
        if (n <= 0) return;
        Biquad hp, lp;
        hp.set_highpass(800.0);
        lp.set_lowpass(6000.0);
        OnePole pink;
        const double pa = OnePole::coeff(600.0);
        reset_post();
        for (int i = 0; i < n; ++i) {
            double x = hp.run(rng.gaussian());
            x = lp.run(x);
            pink.y += pa * (x - pink.y);
            x = (0.7 * x + 0.3 * pink.y) * 1.15;
            const double t = (double)i / (double)std::max(1, n - 1);
            const double env = 0.15 + 0.85 * (0.5 - 0.5 * std::cos(kPi * t));
            em.push(post(x * env * gain));
        }
    }

    // ---- aspiration transition noise ramping into the vowel ----------------
    void emit_aspiration(int n, double gain) {
        if (n <= 0) return;
        Biquad hp, lp;
        hp.set_highpass(1000.0);
        lp.set_lowpass(7000.0);
        OnePole pink;
        const double pa = OnePole::coeff(600.0);
        reset_post();
        for (int i = 0; i < n; ++i) {
            double x = hp.run(rng.gaussian());
            x = lp.run(x);
            pink.y += pa * (x - pink.y);
            x = (0.8 * x + 0.2 * pink.y) * 1.15;
            const double t = (double)(i + 1) / (double)n;
            em.push(post(x * (0.30 + 0.70 * t) * gain));
        }
    }

    // ---- one Hangul syllable ------------------------------------------------
    void render_syllable(int li, int mi, int fi, double pitch_hz) {
        if (li < 0 || li > 18) li = 11;
        if (mi < 0 || mi > 20) mi = 0;
        if (fi < 0 || fi > 27) fi = 0;
        const InitialSpec& ini = kInitials[li];
        const Medial& med = kMedials[mi];
        const CodaSpec& coda = kCodas[fi];

        // onset gesture
        if (ini.cls == kCNasal) {
            const FormantSet fs = murmur_formants(ini.murmur);
            emit_voiced_segment(fs, fs, false, samples_of(ini.event_ms), 0.30, true, pitch_hz);
        } else if (ini.cls == kCLiquid) {
            const FormantSet fs = murmur_formants(kMurmurLiquid);
            emit_voiced_segment(fs, fs, false, samples_of(ini.event_ms), 0.30, true, pitch_hz);
        } else if (ini.cls != kCSilent) {
            emit_silence(samples_of(ini.closure_ms));
            const int n_ev = samples_of(ini.event_ms);
            if (ini.cls == kCGlottal) {
                emit_glottal(n_ev, 0.50);
            } else if (ini.cls == kCFric || ini.cls == kCFricTense) {
                emit_frication(n_ev, ini.fc, ini.bw, 0.60);
            } else {
                double bg = 0.55;
                if (ini.cls == kCStopTense || ini.cls == kCAffrTense) bg = 0.65;
                else if (ini.cls == kCStopAsp || ini.cls == kCAffrAsp) bg = 0.60;
                emit_burst(n_ev, ini.fc, ini.bw, bg);
            }
            const int n_asp = samples_of(ini.asp_ms);
            if (n_asp > 0) {
                const double ag = (ini.cls == kCStopAsp || ini.cls == kCAffrAsp) ? 0.50 : 0.30;
                emit_aspiration(n_asp, ag);
            }
        }

        // vowel nucleus: monophthong or diphthong glide; a closed syllable is shorter
        const bool glide = med.v2 >= 0;
        const double base_v = glide ? 175.0 : 138.0;
        const int nv = std::max(16, samples_of(base_v * (fi != 0 ? 0.85 : 1.0)));
        const FormantSet& fa = kVowels[med.v1];
        const FormantSet& fb = glide ? kVowels[(int)med.v2] : fa;
        emit_voiced_segment(fa, fb, glide, nv, 1.0, false, pitch_hz);

        // optional coda (4 categories: stop / nasal / liquid)
        if (coda.kind != kCodaNone) {
            em.boundary();
            if (coda.kind == kCodaStop) {
                emit_silence(samples_of(32.0));
                emit_burst(samples_of(7.0), coda.fc, coda.bw, 0.20);
            } else {
                const FormantSet fs = murmur_formants(coda.murmur);
                emit_voiced_segment(fs, fs, false,
                                    samples_of(coda.kind == kCodaLiquid ? 48.0 : 55.0),
                                    0.28, true, pitch_hz);
            }
        }
    }

    double pause_ms(uint32_t cp) const {
        const bool p = r.prompt_mode;
        if (cp == 0x20 || cp == 0x09) return p ? 45.0 : 30.0;
        if (cp == '\n' || cp == '\r') return p ? 180.0 : 100.0;
        if (cp == ',' || cp == ';' || cp == ':' || cp == 0x00B7 || cp == 0x3001) return p ? 130.0 : 70.0;
        if (cp == '.' || cp == '!' || cp == '?' || cp == 0x3002) return p ? 240.0 : 120.0;
        return p ? 25.0 : 20.0;
    }

    double syllable_pitch(int syllable_index) const {
        if (r.pitch_count > 0 && r.pitch_hz) {
            const int k = std::min(syllable_index, r.pitch_count - 1);
            const double p = r.pitch_hz[k];
            return (std::isfinite(p) && p > 0.0) ? p : 0.0;
        }
        return r.f0_hz;
    }

    void render(const char* text) {
        if (!text || !*text) return;
        const unsigned char* s = reinterpret_cast<const unsigned char*>(text);
        contour_semi = 0.0;
        emit_silence(samples_of(20.0));
        size_t pos = 0;
        int syl_idx = 0;
        while (s[pos] != 0) {
            uint32_t cp = 0;
            pos += (size_t)decode_utf8(s + pos, &cp);
            if (cp >= 0xAC00u && cp <= 0xD7A3u) {
                const int idx = (int)(cp - 0xAC00u);
                const int li = idx / 588;
                const int mi = (idx % 588) / 28;
                const int fi = idx % 28;
                em.boundary();
                render_syllable(li, mi, fi, syllable_pitch(syl_idx));
                ++syl_idx;
            } else {
                const double pms = pause_ms(cp);
                if (pms > 0.0) {
                    em.boundary();
                    emit_silence(samples_of(pms));
                }
                if (cp == '.' || cp == '!' || cp == '?' || cp == 0x3002u) contour_semi = 0.0;
            }
        }
        em.boundary();
        emit_silence(samples_of(30.0));
        em.finish();
    }
};

// ---------------------------------------------------------------- public core API
struct SynthResult {
    size_t samples = 0;
    size_t written = 0;
    double duration_ms = 0.0;
    double rms_dbfs = -120.0;
    int voiced_mode = 0;
    double f0_hz = 0.0;
    double breathy_ratio = 1.0;
    double tract_len_cm = 17.5;
    double tempo = 1.0;
    double wall_loss = 0.0;
    double tilt_db = 0.0;
};

// Total sample count for the text (pass 1 only).
inline size_t synthesize_length(const Config& cfg, const char* text) {
    const Resolved r = resolve_config(cfg);
    Emitter e;
    e.pass = 1;
    SynthCore core(r, e);
    core.render(text);
    return e.count;
}

// Synthesizes int16 mono 16 kHz PCM into out[out_cap] (caller-owned).  Returns the
// full sample count; *out_res reports written/truncation, RMS and resolved config.
// Zero heap allocation; identical config + seed => byte-identical output.
inline size_t synthesize_pcm(const Config& cfg, const char* text, int16_t* out, size_t out_cap,
                             SynthResult* out_res) {
    const Resolved r = resolve_config(cfg);
    Emitter e1;
    e1.pass = 1;
    {
        SynthCore core(r, e1);
        core.render(text);
    }
    const size_t total = e1.count;
    const double rms_raw = total > 0 ? std::sqrt(e1.sumsq / (double)total) : 0.0;
    const double target = std::pow(10.0, kTargetRmsDbfs / 20.0);
    const double gain = rms_raw > 1e-12 ? target / rms_raw : 1.0;

    size_t written = 0;
    double out_rms = 0.0;
    if (out && out_cap > 0 && total > 0) {
        Emitter e2;
        e2.pass = 2;
        e2.gain = gain;
        e2.total = total;
        e2.out = out;
        e2.out_cap = out_cap;
        SynthCore core(r, e2);
        core.render(text);
        written = e2.written;
        out_rms = written > 0 ? std::sqrt(e2.out_sumsq / (double)written) : 0.0;
    }
    if (out_res) {
        out_res->samples = total;
        out_res->written = written;
        out_res->duration_ms = (double)total * 1000.0 / (double)kSampleRate;
        out_res->rms_dbfs = written > 0 ? 20.0 * std::log10(std::max(out_rms, 1e-12) / 32768.0) : -120.0;
        out_res->voiced_mode = r.voiced_mode;
        out_res->f0_hz = r.f0_hz;
        out_res->breathy_ratio = r.breathy_ratio;
        out_res->tract_len_cm = r.tract_len_cm;
        out_res->tempo = r.tempo;
        out_res->wall_loss = r.wall_loss;
        out_res->tilt_db = r.tilt_db;
    }
    return total;
}

// Raw pre-normalisation stream (pass 3) for finite-value checks: calls fn(sample, user)
// for every crossfaded raw sample.  Returns the sample count.
inline size_t render_raw(const Config& cfg, const char* text, void (*fn)(double, void*), void* user) {
    const Resolved r = resolve_config(cfg);
    Emitter e;
    e.pass = 3;
    e.sink_fn = fn;
    e.sink_user = user;
    SynthCore core(r, e);
    core.render(text);
    return e.count;
}

}  // namespace ksynth
}  // namespace wk

#endif  // WK_SYNTH_KOREAN_HPP
