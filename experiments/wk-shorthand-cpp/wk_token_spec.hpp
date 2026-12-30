// ===========================================================================
// FROZEN REFERENCE SNAPSHOT - do not edit in this repository.
// Active development of wkhush / WK-Hush 1024 moved to the private WKAppBot
// core (kiexpert/WKAppBot, wkhush/shorthand-cpp/).  This header is kept here
// only as the stable token-specification reference for external readers.
// Updates are not real-time: the private core may already be ahead, and new
// work is not pushed here automatically.
// Frozen from wkappbot-sdk PR #1688 (commit 6da69f81, 2026-12-30).
// ===========================================================================
// wk_token_spec.hpp — single-header WK Shorthand token specification
// (C++20, header-only, constexpr, zero heap allocation).
//
// Single source of truth for the Rank15 token word layout and the token
// metadata agreed for WK-Hush 1024 / wkhush (owner-approved spec comments on
// PR #1678, 2026-12-30).  Existing tracker modules (lattice_runner.hpp,
// wk_shorthand_pipe.cpp, ...) are NOT modified by this header; they can adopt
// these definitions incrementally without changing wire format, ABI structures
// or default behaviour.  The offline `wkhush --token-spec` utility
// (tools/wkhush_cli.cpp) includes this header and uses these definitions
// directly; the streaming CLI path and its output are unchanged.
//
// ---------------------------------------------------------------------------
// 1) Rank15 frame word (uint16_t / int16_t, 16 bits)
//
//      bits 14..0  base15 (kTokenBaseMask = 0x7FFF)
//                  Existing 15-bit Rank15 signature: 8-band Top-5, five 3-bit
//                  band-index slots, most significant slot = strongest band
//                  (slot k = (word >> (12 - 3*k)) & 7, k = 0..4, band 0..7).
//                  This is the canonical hash / index key: frames_sha256 and
//                  the 114,575-row main_pool.sqlite are computed on
//                  word & 0x7FFF and stay byte-identical.
//      bit 15      non_t0_resonance (kTokenResonanceBit = 0x8000)
//                  0 = t0 direct hit (new syllable onset), 0..32767 as int16_t
//                  1 = non-t0 resonance syllable (tail / reverberation /
//                      linked ringing), negative as int16_t
//                  Read as int16_t the sign is the flag: a negative word is a
//                  resonance syllable, a non-negative word is a t0 hit.
//                  Default for every existing 15-bit row is 0.
//
// ---------------------------------------------------------------------------
// 2) B2_drop7_rank — 32,768-entry LUT (O(1), no Band 0, re-ranked)
//
//      The measured winner of the Band 0 (70..1021 Hz) exclusion A/B study
//      (B2_drop7_rank, 2026-12-30): drop every slot holding band 0 from
//      the 5-slot list, keep the relative order of the remaining bands
//      (1..7), shift them left and pad the tail slots with 0.
//        e.g. slots [0, a, b, c, d] -> [a, b, c, d, 0]  (a..d in 1..7)
//      This is exactly the derived frames_no_band0 representation:
//      f(c) = left-pack of the non-zero slots of c.  Under this encoding the
//      B2 distance between two frames is the number of bands 1..7 whose slot
//      position differs, so the existing DTW loop can use the LUT output
//      directly.
//      Mapping is deterministic, idempotent (f(f(c)) == f(c)), and touches
//      only the lower 15 bits: wk_token_drop_band0() preserves bit 15.
//
// ---------------------------------------------------------------------------
// 3) ortho 5-bit orthogonal syllable token (coda 2b + hell 1b + voice 2b)
//
//      bit 4..3  coda   0 open | 1 plosive | 2 nasal | 3 liquid
//      bit 2     hell   0 | 1 (diphthong / formant transition)
//      bit 1..0  voice  0 unvoiced | 1 breathy | 2 voiced (3 reserved)
//      No duration bit.  Bit-for-bit identical to the #1654 ortho_token.hpp
//      contract, whose NDJSON `ortho_bits` string is "cc h vv" printed
//      MSB -> LSB: (coda << 3) | (hell << 2) | voice.  A non-syllable row
//      carries 0 ("00000").
//
// ---------------------------------------------------------------------------
// 4) Three-tier DB join sort weights
//
//      official.sqlite       Tier::OfficialVerified  verified hits (official)
//      exp_<agent>.sqlite    Tier::ExpSandbox        sandbox (verified_hits = 0)
//      local_owner.sqlite    Tier::LocalCorrected    owner correction / error notebook
//                            Tier::LocalAsr          on-device ASR answer (unverified)
//      Sort key: accuracy_key ASC -> tier_weight DESC -> verified_hits DESC
//                -> tie_key ASC
//      official_verified / local_corrected outweigh local_asr / exp_sandbox.
//      The weight is only a sort tie-breaker: unverified or tied candidates
//      are never removed, and top-K boundary ties stay preserved.
//
//      Hits: verified_hits accumulates in local_owner.sqlite and the join
//      adds official + local at read time; exp_* sandbox hits are always 0
//      (not an argument).  Promoting a row into official.sqlite keeps
//      existing_hits only for OfficialVerified / LocalCorrected; LocalAsr
//      (unverified) and ExpSandbox (synthetic / experiment) promote with
//      verified_hits = 0.
// ---------------------------------------------------------------------------
#pragma once

#include <array>
#include <bit>
#include <concepts>
#include <cstddef>
#include <cstdint>

// ---- 1) Rank15 word + bit 15 non_t0_resonance -----------------------------

inline constexpr std::uint16_t kTokenBaseMask = 0x7FFFu;
inline constexpr std::uint16_t kTokenResonanceBit = 0x8000u;
inline constexpr int kTokenBaseBits = 15;

// Lower 15 bits (base15).  Accepts uint16_t / int16_t (and any integral).
template <std::integral T>
inline constexpr std::uint16_t wk_token_base(T w) noexcept {
    return static_cast<std::uint16_t>(static_cast<std::uint16_t>(w) & kTokenBaseMask);
}

// bit 15: true when the word is a non-t0 resonance syllable.
template <std::integral T>
inline constexpr bool wk_token_is_resonance(T w) noexcept {
    return (static_cast<std::uint16_t>(w) & kTokenResonanceBit) != 0u;
}

// Pack base15 + flag into int16_t: positive (0..32767) for t0, negative for
// non-t0 resonance.  base15 is masked with kTokenBaseMask.
inline constexpr std::int16_t wk_token_pack(std::uint16_t base15, bool non_t0_resonance) noexcept {
    const std::uint16_t word =
        static_cast<std::uint16_t>((base15 & kTokenBaseMask) | (non_t0_resonance ? kTokenResonanceBit : 0u));
    return std::bit_cast<std::int16_t>(word);
}

// ---- 2) B2_drop7_rank LUT -------------------------------------------------

namespace wk_token_detail {

// The LUT is one operation: drop every 3-bit slot equal to band 0 and
// left-pack the remaining slots with 0 padding (band0_ab.py:
// `_bands = [b for b in SLOTS[c] if b != 0]`).  To keep the constexpr
// evaluation well inside every compiler's step budget the 15-bit word is
// split into the top 2 slots (6 bits, 64 rows) and the bottom 3 slots
// (9 bits, 512 rows), each left-packed and combined with one shift.
struct Drop7Hi {
    std::array<std::uint8_t, 64> pack6{};  // left-packed in the top of 6 bits
    std::array<std::uint8_t, 64> shift{};  // 3 * (2 - non-zero slots)
};

constexpr Drop7Hi make_drop7_hi() noexcept {
    Drop7Hi t{};
    for (unsigned v = 0; v < 64u; ++v) {
        const unsigned a = (v >> 3) & 7u;
        const unsigned b = v & 7u;
        unsigned out = 0, count = 0;
        if (a != 0u) {
            out = (out << 3) | a;
            ++count;
        }
        if (b != 0u) {
            out = (out << 3) | b;
            ++count;
        }
        const unsigned pad = 3u * (2u - count);
        t.pack6[v] = static_cast<std::uint8_t>(out << pad);
        t.shift[v] = static_cast<std::uint8_t>(pad);
    }
    return t;
}

constexpr std::array<std::uint16_t, 512> make_drop7_lo() noexcept {
    std::array<std::uint16_t, 512> t{};
    for (unsigned v = 0; v < 512u; ++v) {
        unsigned out = 0, count = 0;
        for (int k = 0; k < 3; ++k) {
            const unsigned x = (v >> (6 - 3 * k)) & 7u;
            if (x != 0u) {
                out = (out << 3) | x;
                ++count;
            }
        }
        t[v] = static_cast<std::uint16_t>(out << (3u * (3u - count)));
    }
    return t;
}

constexpr std::array<std::uint16_t, 32768> make_drop7_lut() noexcept {
    const Drop7Hi hi = make_drop7_hi();
    const std::array<std::uint16_t, 512> lo = make_drop7_lo();
    std::array<std::uint16_t, 32768> lut{};
    for (unsigned c = 0; c < 32768u; ++c) {
        const unsigned h = c >> 9;
        const unsigned l = c & 0x1FFu;
        lut[c] = static_cast<std::uint16_t>((hi.pack6[h] << 9) | (lo[l] << hi.shift[h]));
    }
    return lut;
}

inline constexpr std::array<std::uint16_t, 32768> kDrop7Lut = make_drop7_lut();

}  // namespace wk_token_detail

// Constant-initialised (read-only static storage): no heap allocation, no
// first-call initialisation.
inline constexpr const std::array<std::uint16_t, 32768>& wk_token_drop7_lut() noexcept {
    return wk_token_detail::kDrop7Lut;
}

// B2_drop7_rank on a 15-bit base word.  Output is a 15-bit word, bit 15 = 0.
inline constexpr std::uint16_t wk_token_drop_band0_base(std::uint16_t base15) noexcept {
    return wk_token_detail::kDrop7Lut[static_cast<std::size_t>(base15 & kTokenBaseMask)];
}

// Full-word form: bit 15 (non_t0_resonance) is preserved, bits 14..0 go
// through the LUT.  Accepts uint16_t / int16_t (and any integral).
template <std::integral T>
inline constexpr std::uint16_t wk_token_drop_band0(T raw_word) noexcept {
    const std::uint16_t w = static_cast<std::uint16_t>(raw_word);
    return static_cast<std::uint16_t>((w & kTokenResonanceBit) |
                                      wk_token_detail::kDrop7Lut[static_cast<std::size_t>(w & kTokenBaseMask)]);
}

// ---- 3) ortho 5-bit orthogonal syllable token -----------------------------

// 5-bit value "cc h vv": coda 2b, hell 1b, voice 2b.
// Out-of-range inputs are masked to their bit width.
inline constexpr std::uint8_t wk_ortho_pack(std::uint8_t coda, std::uint8_t hell, std::uint8_t voice) noexcept {
    return static_cast<std::uint8_t>(static_cast<std::uint8_t>((coda & 3u) << 3) |
                                     static_cast<std::uint8_t>((hell & 1u) << 2) |
                                     static_cast<std::uint8_t>(voice & 3u));
}
inline constexpr std::uint8_t wk_ortho_coda(std::uint8_t o) noexcept {
    return static_cast<std::uint8_t>((o >> 3) & 3u);
}
inline constexpr std::uint8_t wk_ortho_hell(std::uint8_t o) noexcept {
    return static_cast<std::uint8_t>((o >> 2) & 1u);
}
inline constexpr std::uint8_t wk_ortho_voice(std::uint8_t o) noexcept {
    return static_cast<std::uint8_t>(o & 3u);
}

// ---- 4) Three-tier DB join sort weights -----------------------------------

enum class Tier : std::uint8_t {
    OfficialVerified = 0,  // official.sqlite: verified exact answers (verified_hits)
    LocalCorrected = 1,    // local_owner.sqlite: owner correction / error notebook
    LocalAsr = 2,          // local device ASR answer (unverified)
    ExpSandbox = 3         // exp_<agent>.sqlite sandbox (verified_hits = 0)
};

// Sort weight: official_verified / local_corrected > local_asr / exp_sandbox.
// Used only as `tier_weight DESC` tie-breaker after accuracy_key ASC; it never
// drops unverified or tied candidates.  Unknown values fall back to 0.
inline constexpr std::uint8_t wk_tier_weight(Tier tier) noexcept {
    switch (tier) {
        case Tier::OfficialVerified:
            return 3u;
        case Tier::LocalCorrected:
            return 2u;
        case Tier::LocalAsr:
            return 1u;
        case Tier::ExpSandbox:
            return 0u;
    }
    return 0u;
}

static_assert(wk_tier_weight(Tier::OfficialVerified) > wk_tier_weight(Tier::LocalAsr));
static_assert(wk_tier_weight(Tier::OfficialVerified) > wk_tier_weight(Tier::ExpSandbox));
static_assert(wk_tier_weight(Tier::LocalCorrected) > wk_tier_weight(Tier::LocalAsr));
static_assert(wk_tier_weight(Tier::LocalCorrected) > wk_tier_weight(Tier::ExpSandbox));

// Hit accumulation across the joined tiers (owner-approved 2026-12-30).
// verified_hits accumulates in local_owner.sqlite and the join adds official
// + local at read time.  exp_<agent>.sqlite sandbox hits are always 0, so they
// are deliberately not an argument (cannot be passed by mistake).  The sum is
// overflow-safe: two uint32_t maxima fit in uint64_t.
inline constexpr std::uint64_t wk_total_hits(std::uint32_t official_hits, std::uint32_t local_hits) noexcept {
    return static_cast<std::uint64_t>(official_hits) + static_cast<std::uint64_t>(local_hits);
}

// Promoting a row into official.sqlite: only trusted tiers keep existing_hits
// (OfficialVerified / LocalCorrected).  ExpSandbox (synthetic / experiment)
// ALWAYS promotes with verified_hits = 0 (invariant), and the unverified
// LocalAsr answer does not carry hits either.  Unknown tiers fall back to 0.
inline constexpr std::uint32_t wk_promoted_verified_hits(Tier source_tier, std::uint32_t existing_hits) noexcept {
    switch (source_tier) {
        case Tier::OfficialVerified:
        case Tier::LocalCorrected:
            return existing_hits;
        case Tier::LocalAsr:
        case Tier::ExpSandbox:
            return 0u;
    }
    return 0u;
}

static_assert(wk_total_hits(0xFFFFFFFFu, 0xFFFFFFFFu) == 0x1FFFFFFFEULL);
static_assert(wk_total_hits(0xFFFFFFFFu, 1u) == 0x100000000ULL);
static_assert(wk_promoted_verified_hits(Tier::ExpSandbox, 42u) == 0u);
static_assert(wk_promoted_verified_hits(Tier::LocalAsr, 42u) == 0u);
static_assert(wk_promoted_verified_hits(Tier::LocalCorrected, 7u) == 7u);

// Compile-time contract examples (also exercised by tests/test_wk_token_spec.cpp).
static_assert(wk_token_base(0x8001u) == 0x0001u);
static_assert(wk_token_base(std::int16_t(-1)) == 0x7FFFu);
static_assert(wk_token_is_resonance(0x8000u));
static_assert(!wk_token_is_resonance(std::int16_t(32767)));
static_assert(wk_token_pack(0x7FFFu, true) == -1);
static_assert(wk_token_pack(0u, false) == 0);
static_assert(wk_token_drop_band0_base(0x029Cu) == 0x14E0u);  // [0,1,2,3,4] -> [1,2,3,4,0]
static_assert(wk_token_drop_band0(0x8000u) == 0x8000u);        // bit 15 preserved
static_assert(wk_ortho_pack(3, 1, 2) == 0x1Eu);                // "11110"
static_assert(wk_ortho_coda(0x1Eu) == 3 && wk_ortho_hell(0x1Eu) == 1 && wk_ortho_voice(0x1Eu) == 2);
