// ===========================================================================
// FROZEN REFERENCE SNAPSHOT - do not edit in this repository.
// Active development of wkhush / WK-Hush 1024 moved to the private WKAppBot
// core (kiexpert/WKAppBot, wkhush/shorthand-cpp/).  This test is kept here
// only as the stable token-specification reference for external readers.
// Updates are not real-time: the private core may already be ahead, and new
// work is not pushed here automatically.
// Frozen from wkappbot-sdk PR #1688 (commit 6da69f81, 2026-12-30).
// ===========================================================================
// tests/test_wk_token_spec.cpp — contract test for wk_token_spec.hpp, the
// single-header WK Shorthand token specification (Rank15 + bit 15
// non_t0_resonance, B2_drop7_rank 32,768-entry LUT, ortho 5-bit token,
// three-tier DB join sort weights).
//
//   wk_token_spec_test
//
// No external files.  Goldens were generated from the research sources
// (band0_ab.py RANK / SLOTS, rank15_core.py sketch() ordering rule); the
// full 32,768-row LUT is pinned by an FNV-1a 64 digest over its u16le bytes.
// Checks:
//   (1) Rank15 word bounds + bit 15 flag: pack/base/is_resonance boundary
//       values and a full 32,768 x 2 sweep (sign == flag, round-trip);
//   (2) B2_drop7_rank LUT: full-table FNV-1a 64 golden, 88 golden pairs,
//       independent reference over all 32,768 inputs, idempotence,
//       bit-15 preservation, left-pack structure, B2 distance goldens and
//       rank15_core.py energy-ordering goldens;
//   (3) ortho 5-bit pack/unpack round-trip over all 4 x 2 x 4 = 32
//       combinations, bit layout "cc h vv" (MSB -> LSB, #1654);
//   (4) wk_tier_weight ordering contract (OfficialVerified / LocalCorrected
//       > LocalAsr / ExpSandbox), sort-only tie-break behaviour, and the hit
//       helpers wk_total_hits (overflow-safe uint64 join sum) and
//       wk_promoted_verified_hits (ExpSandbox / LocalAsr promote to 0);
//   (5) zero heap allocations during every helper lookup.
#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <new>
#include <string>
#include <type_traits>

#include "wk_token_spec.hpp"

// ---- global allocation counter (counts heap allocations during lookups) ----
static std::atomic<uint64_t> g_allocs{0};
void* operator new(std::size_t sz) {
    g_allocs.fetch_add(1, std::memory_order_relaxed);
    void* p = std::malloc(sz ? sz : 1);
    if (!p) std::abort();
    return p;
}
void* operator new[](std::size_t sz) { return ::operator new(sz); }
void* operator new(std::size_t sz, const std::nothrow_t&) noexcept {
    g_allocs.fetch_add(1, std::memory_order_relaxed);
    return std::malloc(sz ? sz : 1);
}
void* operator new[](std::size_t sz, const std::nothrow_t&) noexcept { return ::operator new(sz, std::nothrow); }
void operator delete(void* p) noexcept { std::free(p); }
void operator delete[](void* p) noexcept { std::free(p); }
void operator delete(void* p, std::size_t) noexcept { std::free(p); }
void operator delete[](void* p, std::size_t) noexcept { std::free(p); }
void operator delete(void* p, const std::nothrow_t&) noexcept { std::free(p); }
void operator delete[](void* p, const std::nothrow_t&) noexcept { std::free(p); }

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

// ---- independent reference (not the header LUT) ---------------------------
std::uint16_t ref_left_pack(std::uint16_t code15) {
    std::uint16_t out = 0;
    int slot = 0;
    for (int k = 0; k < 5; ++k) {
        const std::uint16_t band = static_cast<std::uint16_t>((code15 >> (12 - 3 * k)) & 7u);
        if (band != 0u) {
            out = static_cast<std::uint16_t>(out | static_cast<std::uint16_t>(band << (12 - 3 * slot)));
            ++slot;
        }
    }
    return out;
}

// Slot position (0..4) of band 1..7 in a 15-bit code, or 5 when absent.
// Band 0 slots are skipped, matching band0_ab.py RANK (absent = 5).
int band_slot(std::uint16_t code15, int band) {
    int pos = 0;
    for (int k = 0; k < 5; ++k) {
        const int v = (code15 >> (12 - 3 * k)) & 7;
        if (v == 0) continue;
        if (v == band) return pos;
        ++pos;
    }
    return 5;
}

// B2_drop7_rank frame cost: number of bands 1..7 whose (re-ranked) position
// differs, as in band0_ab.py `(qr[None, :] != rr).sum(axis=1)`.
int b2_distance(std::uint16_t x, std::uint16_t y) {
    const std::uint16_t fx = wk_token_drop_band0_base(x);
    const std::uint16_t fy = wk_token_drop_band0_base(y);
    int d = 0;
    for (int b = 1; b <= 7; ++b) d += (band_slot(fx, b) != band_slot(fy, b)) ? 1 : 0;
    return d;
}

// rank15_core.py sketch() ordering rule: sorted(range(8), key=(-energy, band))[:5]
// packed as five 3-bit digits, most significant = strongest band.
std::uint16_t rank15_code_from_energy(const double e[8]) {
    bool used[8] = {false, false, false, false, false, false, false, false};
    std::uint16_t code = 0;
    for (int i = 0; i < 5; ++i) {
        int best = -1;
        for (int b = 0; b < 8; ++b) {
            if (used[b]) continue;
            if (best < 0 || e[b] > e[best]) best = b;  // strict: tie keeps the lower band
        }
        used[best] = true;
        code = static_cast<std::uint16_t>((code << 3) | static_cast<unsigned>(best));
    }
    return code;
}

// FNV-1a 64 over the 32,768 u16 entries (little-endian byte order).
std::uint64_t fnv1a64_lut() {
    std::uint64_t h = 0xcbf29ce484222325ULL;
    for (std::uint16_t v : wk_token_drop7_lut()) {
        for (int shift = 0; shift <= 8; shift += 8) {
            h ^= static_cast<std::uint64_t>((v >> shift) & 0xFFu);
            h *= 0x100000001b3ULL;
        }
    }
    return h;
}

// ---- goldens generated from .band0-ab-1230/band0_ab.py (B2_drop7_rank) ----
constexpr std::uint64_t kDrop7LutFnv1a64 = 0x2957cbcb7786d105ULL;

struct GoldenPair {
    std::uint16_t in;
    std::uint16_t out;
};
constexpr GoldenPair kDrop7Golden[] = {
    {0x0000u, 0x0000u}, {0x0001u, 0x1000u}, {0x0002u, 0x2000u}, {0x0003u, 0x3000u},
    {0x0004u, 0x4000u}, {0x0005u, 0x5000u}, {0x0006u, 0x6000u}, {0x0007u, 0x7000u},
    {0x0008u, 0x1000u}, {0x0053u, 0x14C0u}, {0x00FFu, 0x3FC0u}, {0x01C7u, 0x7E00u},
    {0x029Cu, 0x14E0u}, {0x02E4u, 0x1720u}, {0x03ECu, 0x1F60u}, {0x06FFu, 0x37F8u},
    {0x09DBu, 0x4ED8u}, {0x0C94u, 0x64A0u}, {0x0E30u, 0x7C00u}, {0x0FFFu, 0x7FF8u},
    {0x109Cu, 0x14E0u}, {0x1195u, 0x1CA8u}, {0x13B0u, 0x13B0u}, {0x141Cu, 0x14E0u},
    {0x14C4u, 0x14E0u}, {0x14E0u, 0x14E0u}, {0x14E5u, 0x14E5u}, {0x14E7u, 0x14E7u},
    {0x14EEu, 0x14EEu}, {0x1A61u, 0x1A61u}, {0x1A76u, 0x1A76u}, {0x1AD2u, 0x1AD2u},
    {0x1B2Au, 0x1B2Au}, {0x2194u, 0x2CA0u}, {0x226Au, 0x226Au}, {0x2A1Bu, 0x2AD8u},
    {0x2CC7u, 0x2CF8u}, {0x2F81u, 0x2F88u}, {0x3114u, 0x38A0u}, {0x31BAu, 0x3DD0u},
    {0x34E2u, 0x34E2u}, {0x36DFu, 0x36DFu}, {0x374Eu, 0x374Eu}, {0x39DBu, 0x39DBu},
    {0x3B40u, 0x3B40u}, {0x3F56u, 0x3F56u}, {0x3FDCu, 0x3FDCu}, {0x40E8u, 0x4740u},
    {0x4372u, 0x4372u}, {0x4862u, 0x4862u}, {0x496Au, 0x496Au}, {0x4B6Cu, 0x4B6Cu},
    {0x4C84u, 0x4CA0u}, {0x4CC8u, 0x4CC8u}, {0x4E5Bu, 0x4E5Bu}, {0x5028u, 0x5A00u},
    {0x53C0u, 0x53C0u}, {0x541Cu, 0x54E0u}, {0x544Bu, 0x544Bu}, {0x5542u, 0x5550u},
    {0x58BFu, 0x58BFu}, {0x58D1u, 0x58D1u}, {0x5A1Bu, 0x5AD8u}, {0x5B96u, 0x5B96u},
    {0x5BBFu, 0x5BBFu}, {0x5BDBu, 0x5BDBu}, {0x5ED1u, 0x5ED1u}, {0x62BAu, 0x62BAu},
    {0x6449u, 0x6449u}, {0x684Fu, 0x684Fu}, {0x6876u, 0x6876u}, {0x69DDu, 0x69DDu},
    {0x6AFDu, 0x6AFDu}, {0x6C3Bu, 0x6DD8u}, {0x6D98u, 0x6D98u}, {0x6E1Bu, 0x6ED8u},
    {0x6E98u, 0x6E98u}, {0x7068u, 0x7340u}, {0x70C6u, 0x7780u}, {0x7508u, 0x7508u},
    {0x7516u, 0x7516u}, {0x77D5u, 0x77D5u}, {0x7880u, 0x7880u}, {0x7A27u, 0x7B38u},
    {0x7CA6u, 0x7CA6u}, {0x7D63u, 0x7D63u}, {0x7F00u, 0x7F00u}, {0x7FFFu, 0x7FFFu},
};

struct DistGolden {
    std::uint16_t a;
    std::uint16_t b;
    int d;
};
// Valid Rank15 codes only (rank15_core.valid_code: five distinct band slots);
// the B2 distance is defined on those words.
constexpr DistGolden kDistGolden[] = {
    {0x029Cu, 0x029Cu, 0}, {0x029Cu, 0x14E5u, 1}, {0x029Cu, 0x14E0u, 0}, {0x282Eu, 0x380Fu, 6},
    {0x20E7u, 0x709Cu, 4}, {0x28C7u, 0x10ECu, 6}, {0x312Fu, 0x4E81u, 6}, {0x709Du, 0x5217u, 5},
    {0x3BE0u, 0x4D78u, 5}, {0x6738u, 0x457Bu, 5}, {0x71A3u, 0x5E8Cu, 7}, {0x513Eu, 0x531Fu, 5},
    {0x2E2Eu, 0x17E2u, 7}, {0x0777u, 0x266Cu, 7}, {0x53A0u, 0x59CAu, 5}, {0x474Au, 0x56B4u, 5},
    {0x267Cu, 0x6E54u, 4}, {0x44F1u, 0x2667u, 6}, {0x531Au, 0x7B0Eu, 6}, {0x1F33u, 0x72E6u, 5},
    {0x3872u, 0x1AFAu, 6}, {0x1D5Fu, 0x3BCAu, 6},
};

struct EnergyGolden {
    double e[8];
    std::uint16_t code;
    std::uint16_t drop7;
};
constexpr EnergyGolden kEnergyGolden[] = {
    {{10, 9, 8, 7, 6, 5, 4, 3}, 0x029Cu, 0x14E0u},
    {{1, 10, 2, 10, 3, 10, 4, 10}, 0x177Eu, 0x177Eu},
    {{0, 0, 0, 0, 0, 0, 0, 0}, 0x029Cu, 0x14E0u},
    {{3.5, 1.2, 9.9, 0.0, 0.0, 0.1, 7.7, 7.7}, 0x2DC1u, 0x2DC8u},
};

// ---- (1) Rank15 word + bit 15 ---------------------------------------------
void test_word_bounds() {
    check(kTokenBaseMask == 0x7FFFu, "kTokenBaseMask == 0x7FFF");
    check(kTokenResonanceBit == 0x8000u, "kTokenResonanceBit == 0x8000");
    check(kTokenBaseBits == 15, "kTokenBaseBits == 15");
    check((kTokenBaseMask & kTokenResonanceBit) == 0u, "base mask and resonance bit are disjoint");
    check(static_cast<std::uint16_t>(kTokenBaseMask | kTokenResonanceBit) == 0xFFFFu,
          "mask | resonance bit == 0xFFFF");

    // uint16_t boundaries
    check(wk_token_base(std::uint16_t(0x0000u)) == 0x0000u, "base(uint16 0) == 0");
    check(wk_token_base(std::uint16_t(0x0001u)) == 0x0001u, "base(uint16 1) == 1");
    check(wk_token_base(std::uint16_t(0x7FFFu)) == 0x7FFFu, "base(uint16 0x7FFF) == 0x7FFF");
    check(wk_token_base(std::uint16_t(0x8000u)) == 0x0000u, "base(uint16 0x8000) == 0");
    check(wk_token_base(std::uint16_t(0x8001u)) == 0x0001u, "base(uint16 0x8001) == 1");
    check(wk_token_base(std::uint16_t(0xFFFFu)) == 0x7FFFu, "base(uint16 0xFFFF) == 0x7FFF");
    check(!wk_token_is_resonance(std::uint16_t(0x0000u)), "is_resonance(uint16 0) == false");
    check(!wk_token_is_resonance(std::uint16_t(0x0001u)), "is_resonance(uint16 1) == false");
    check(!wk_token_is_resonance(std::uint16_t(0x7FFFu)), "is_resonance(uint16 0x7FFF) == false");
    check(wk_token_is_resonance(std::uint16_t(0x8000u)), "is_resonance(uint16 0x8000) == true");
    check(wk_token_is_resonance(std::uint16_t(0x8001u)), "is_resonance(uint16 0x8001) == true");
    check(wk_token_is_resonance(std::uint16_t(0xFFFFu)), "is_resonance(uint16 0xFFFF) == true");

    // int16_t boundaries (negative == non-t0 resonance)
    check(wk_token_base(std::int16_t(0)) == 0x0000u, "base(int16 0) == 0");
    check(wk_token_base(std::int16_t(1)) == 0x0001u, "base(int16 1) == 1");
    check(wk_token_base(std::int16_t(32767)) == 0x7FFFu, "base(int16 32767) == 0x7FFF");
    check(wk_token_base(std::int16_t(-32768)) == 0x0000u, "base(int16 -32768) == 0");
    check(wk_token_base(std::int16_t(-32767)) == 0x0001u, "base(int16 -32767) == 1");
    check(wk_token_base(std::int16_t(-1)) == 0x7FFFu, "base(int16 -1) == 0x7FFF");
    check(!wk_token_is_resonance(std::int16_t(0)), "is_resonance(int16 0) == false");
    check(!wk_token_is_resonance(std::int16_t(32767)), "is_resonance(int16 32767) == false");
    check(wk_token_is_resonance(std::int16_t(-32768)), "is_resonance(int16 -32768) == true");
    check(wk_token_is_resonance(std::int16_t(-32767)), "is_resonance(int16 -32767) == true");
    check(wk_token_is_resonance(std::int16_t(-1)), "is_resonance(int16 -1) == true");

    // wk_token_pack boundaries
    check(wk_token_pack(0x0000u, false) == 0, "pack(0, false) == 0");
    check(wk_token_pack(0x0001u, false) == 1, "pack(1, false) == 1");
    check(wk_token_pack(0x7FFFu, false) == 32767, "pack(0x7FFF, false) == 32767");
    check(wk_token_pack(0x0000u, true) == -32768, "pack(0, true) == -32768");
    check(wk_token_pack(0x0001u, true) == -32767, "pack(1, true) == -32767");
    check(wk_token_pack(0x7FFFu, true) == -1, "pack(0x7FFF, true) == -1");
    check(wk_token_pack(0xFFFFu, false) == 32767, "pack masks base15 (0xFFFF -> 0x7FFF)");
    check(wk_token_pack(0x8001u, true) == -32767, "pack masks bit 15 out of base15");
    check(wk_token_pack(0x8000u, true) == -32768, "pack masks bit 15 out of base15 (0x8000)");

    // full sweep: 32,768 bases x 2 flags
    bool sweep_ok = true;
    for (std::uint32_t base = 0; base < 32768u; ++base) {
        for (int flag = 0; flag < 2; ++flag) {
            const std::int16_t p = wk_token_pack(static_cast<std::uint16_t>(base), flag == 1);
            const bool want_res = flag == 1;
            const std::uint16_t expected = static_cast<std::uint16_t>(base | (want_res ? 0x8000u : 0u));
            if (wk_token_base(p) != base) sweep_ok = false;
            if (wk_token_is_resonance(p) != want_res) sweep_ok = false;
            if ((p < 0) != want_res) sweep_ok = false;
            if (std::bit_cast<std::uint16_t>(p) != expected) sweep_ok = false;
            if (want_res) {
                if (static_cast<int>(p) != static_cast<int>(base) - 32768) sweep_ok = false;
            } else {
                if (static_cast<int>(p) != static_cast<int>(base)) sweep_ok = false;
            }
        }
    }
    check(sweep_ok, "pack/base/is_resonance round-trip + sign over all 32,768 x 2 words");
}

// ---- (2) B2_drop7_rank LUT -------------------------------------------------
void test_drop7_lut() {
    const auto& lut = wk_token_drop7_lut();
    check(lut.size() == 32768u, "LUT size == 32,768");
    check(&lut == &wk_token_drop7_lut(), "LUT has a single static instance");

    check(fnv1a64_lut() == kDrop7LutFnv1a64,
          "LUT FNV-1a 64 matches band0_ab.py golden 0x2957cbcb7786d105");

    bool golden_ok = true;
    for (const auto& g : kDrop7Golden) {
        if (wk_token_drop_band0_base(g.in) != g.out) golden_ok = false;
        if (lut[g.in] != g.out) golden_ok = false;
    }
    check(golden_ok, "88 golden LUT pairs match band0_ab.py");

    // Independent reference + structural properties over all 32,768 inputs.
    bool ref_ok = true, idem_ok = true, hi_ok = true, shape_ok = true, count_ok = true;
    for (std::uint32_t c = 0; c < 32768u; ++c) {
        const std::uint16_t code = static_cast<std::uint16_t>(c);
        const std::uint16_t out = wk_token_drop_band0_base(code);
        if (out != ref_left_pack(code)) ref_ok = false;
        if (wk_token_drop_band0_base(out) != out) idem_ok = false;
        if (wk_token_drop_band0(code) != out) hi_ok = false;  // bit 15 == 0 in
        // left-pack shape: no non-zero slot after a zero slot (zeros only trail)
        bool seen_zero = false;
        int in_nz = 0, out_nz = 0;
        for (int k = 0; k < 5; ++k) {
            const int in_b = (code >> (12 - 3 * k)) & 7;
            const int out_b = (out >> (12 - 3 * k)) & 7;
            if (in_b != 0) ++in_nz;
            if (out_b != 0) ++out_nz;
            if (out_b == 0) seen_zero = true;
            else if (seen_zero) shape_ok = false;
        }
        if (in_nz != out_nz) count_ok = false;
    }
    check(ref_ok, "LUT equals independent left-pack reference for all 32,768 inputs");
    check(idem_ok, "B2_drop7_rank is idempotent over all 32,768 inputs");
    check(hi_ok, "wk_token_drop_band0 == drop_band0_base on 15-bit words");
    check(shape_ok, "LUT output is left-packed (zeros only in trailing slots)");
    check(count_ok, "LUT preserves the number of non-zero (band 1..7) slots");

    // bit 15 preservation on the full-word helper
    bool flag_ok = true;
    for (std::uint32_t c = 0; c < 32768u; ++c) {
        const std::uint16_t base = static_cast<std::uint16_t>(c);
        const std::uint16_t out = lut[base];
        const std::uint16_t w = static_cast<std::uint16_t>(base | 0x8000u);
        if (wk_token_drop_band0(w) != static_cast<std::uint16_t>(out | 0x8000u)) flag_ok = false;
        if (wk_token_drop_band0(static_cast<std::int16_t>(w)) != static_cast<std::uint16_t>(out | 0x8000u))
            flag_ok = false;
        if (wk_token_base(wk_token_drop_band0(w)) != out) flag_ok = false;
        if (!wk_token_is_resonance(wk_token_drop_band0(w))) flag_ok = false;
    }
    check(flag_ok, "wk_token_drop_band0 preserves bit 15 (all 32,768 resonance words)");
    check(wk_token_drop_band0(std::int16_t(-1)) == 0xFFFFu,
          "drop_band0(int16 -1) keeps bit 15 (0xFFFF -> 0xFFFF)");

    // B2 distance goldens (band 1..7 rank-position mismatches)
    bool dist_ok = true;
    for (const auto& g : kDistGolden) {
        if (b2_distance(g.a, g.b) != g.d) dist_ok = false;
    }
    check(dist_ok, "22 B2 distance goldens (valid Rank15 codes) match band0_ab.py RANK");

    // rank15_core.py encoding layout cross-check
    bool layout_ok = true;
    for (const auto& g : kEnergyGolden) {
        const std::uint16_t code = rank15_code_from_energy(g.e);
        if (code != g.code) layout_ok = false;
        if (wk_token_drop_band0_base(code) != g.drop7) layout_ok = false;
    }
    check(layout_ok, "rank15_core.py energy-ordering goldens + drop7 output match");
}

// ---- (3) ortho 5-bit token -------------------------------------------------
void test_ortho() {
    bool roundtrip_ok = true, layout_ok = true;
    for (std::uint8_t coda = 0; coda < 4; ++coda) {
        for (std::uint8_t hell = 0; hell < 2; ++hell) {
            for (std::uint8_t voice = 0; voice < 4; ++voice) {
                const std::uint8_t o = wk_ortho_pack(coda, hell, voice);
                if (o > 0x1Fu) layout_ok = false;
                if (o != static_cast<std::uint8_t>((coda << 3) | (hell << 2) | voice)) layout_ok = false;
                // "cc h vv" MSB -> LSB: bit4..3 coda, bit2 hell, bit1..0 voice
                if (((o >> 4) & 1u) != ((coda >> 1) & 1u)) layout_ok = false;
                if (((o >> 3) & 1u) != (coda & 1u)) layout_ok = false;
                if (((o >> 2) & 1u) != hell) layout_ok = false;
                if (((o >> 1) & 1u) != ((voice >> 1) & 1u)) layout_ok = false;
                if ((o & 1u) != (voice & 1u)) layout_ok = false;
                if (wk_ortho_coda(o) != coda) roundtrip_ok = false;
                if (wk_ortho_hell(o) != hell) roundtrip_ok = false;
                if (wk_ortho_voice(o) != voice) roundtrip_ok = false;
            }
        }
    }
    check(roundtrip_ok, "ortho pack/unpack round-trip over all 32 combinations");
    check(layout_ok, "ortho bit layout cc h vv (bits 4..3 coda, 2 hell, 1..0 voice)");

    // #1654 ortho_bits string examples (MSB -> LSB "cc h vv")
    check(wk_ortho_pack(0, 0, 0) == 0x00u, "ortho bits 00000 == 0x00");
    check(wk_ortho_pack(0, 0, 2) == 0x02u, "ortho bits 00010 == 0x02 (README example)");
    check(wk_ortho_pack(2, 1, 0) == 0x14u, "ortho bits 10100 == 0x14");
    check(wk_ortho_pack(1, 0, 3) == 0x0Bu, "ortho bits 01011 == 0x0B");
    check(wk_ortho_pack(3, 1, 2) == 0x1Eu, "ortho bits 11110 == 0x1E (#1654 push_event_ortho)");
    check(wk_ortho_pack(0xFFu, 0xFFu, 0xFFu) == 0x1Fu, "ortho pack masks inputs to 5 bits");
    check(wk_ortho_coda(0xFFu) == 3u && wk_ortho_hell(0xFFu) == 1u && wk_ortho_voice(0xFFu) == 3u,
          "ortho unpack masks to field widths");
}

// ---- (4) tier weights ------------------------------------------------------
struct TierCandidate {
    int accuracy;
    Tier tier;
    int verified_hits;
    int tie;
};

void test_tier() {
    const std::uint8_t w_ov = wk_tier_weight(Tier::OfficialVerified);
    const std::uint8_t w_lc = wk_tier_weight(Tier::LocalCorrected);
    const std::uint8_t w_la = wk_tier_weight(Tier::LocalAsr);
    const std::uint8_t w_es = wk_tier_weight(Tier::ExpSandbox);
    check(w_ov == 3u && w_lc == 2u && w_la == 1u && w_es == 0u,
          "tier weight table OfficialVerified=3 LocalCorrected=2 LocalAsr=1 ExpSandbox=0");
    check(w_ov > w_la && w_ov > w_es, "OfficialVerified > LocalAsr / ExpSandbox");
    check(w_lc > w_la && w_lc > w_es, "LocalCorrected > LocalAsr / ExpSandbox");
    check(w_ov >= w_lc && w_la >= w_es, "tier weight is non-increasing in enum order");
    check(wk_tier_weight(static_cast<Tier>(200)) == 0u, "unknown tier falls back to weight 0");

    // Sort-only contract: accuracy ASC -> tier_weight DESC -> verified_hits DESC -> tie ASC.
    std::array<TierCandidate, 5> c = {{
        {1, Tier::ExpSandbox, 0, 20},
        {0, Tier::LocalAsr, 0, 10},
        {0, Tier::OfficialVerified, 1, 50},
        {0, Tier::LocalCorrected, 0, 40},
        {0, Tier::OfficialVerified, 0, 30},
    }};
    std::stable_sort(c.begin(), c.end(), [](const TierCandidate& a, const TierCandidate& b) {
        if (a.accuracy != b.accuracy) return a.accuracy < b.accuracy;
        const auto wa = wk_tier_weight(a.tier), wb = wk_tier_weight(b.tier);
        if (wa != wb) return wa > wb;
        if (a.verified_hits != b.verified_hits) return a.verified_hits > b.verified_hits;
        return a.tie < b.tie;
    });
    check(c[4].tier == Tier::ExpSandbox && c[4].accuracy == 1, "sort keeps accuracy first");
    check(c[0].tier == Tier::OfficialVerified && c[0].verified_hits == 1,
          "official_verified with hits sorts first within equal accuracy");
    check(c[1].tier == Tier::OfficialVerified && c[1].tie == 30, "official_verified before local_corrected");
    check(c[2].tier == Tier::LocalCorrected, "local_corrected sorts above local_asr");
    check(c[3].tier == Tier::LocalAsr, "local_asr sorts above exp sandbox");
    check(c.size() == 5u, "sort-only: no unverified or tied candidate is removed");
}

// ---- (4b) hit accumulation / promotion helpers -----------------------------
void test_hit_helpers() {
    static_assert(std::is_same_v<decltype(wk_total_hits(1u, 1u)), std::uint64_t>);
    static_assert(std::is_same_v<decltype(wk_promoted_verified_hits(Tier::ExpSandbox, 1u)), std::uint32_t>);

    check(wk_total_hits(0u, 0u) == 0ULL, "total_hits(0, 0) == 0");
    check(wk_total_hits(1u, 2u) == 3ULL, "total_hits(1, 2) == 3");
    check(wk_total_hits(0xFFFFFFFFu, 0u) == 0xFFFFFFFFULL, "total_hits(UINT32_MAX, 0) no truncation");
    check(wk_total_hits(0u, 0xFFFFFFFFu) == 0xFFFFFFFFULL, "total_hits(0, UINT32_MAX) no truncation");
    check(wk_total_hits(0xFFFFFFFFu, 1u) == 0x100000000ULL, "total_hits(UINT32_MAX, 1) carries into bit 32");
    check(wk_total_hits(0xFFFFFFFFu, 0xFFFFFFFFu) == 0x1FFFFFFFEULL,
          "total_hits(UINT32_MAX, UINT32_MAX) overflow-safe in uint64");
    check(wk_total_hits(123456789u, 987654321u) == 1111111110ULL, "total_hits typical join sum");

    check(wk_promoted_verified_hits(Tier::OfficialVerified, 0u) == 0u, "promote OfficialVerified keeps 0");
    check(wk_promoted_verified_hits(Tier::OfficialVerified, 17u) == 17u, "promote OfficialVerified keeps 17");
    check(wk_promoted_verified_hits(Tier::LocalCorrected, 17u) == 17u, "promote LocalCorrected keeps 17");
    check(wk_promoted_verified_hits(Tier::LocalCorrected, 0xFFFFFFFFu) == 0xFFFFFFFFu,
          "promote LocalCorrected keeps UINT32_MAX");
    check(wk_promoted_verified_hits(Tier::LocalAsr, 17u) == 0u, "promote LocalAsr (unverified) -> 0");
    check(wk_promoted_verified_hits(Tier::ExpSandbox, 17u) == 0u, "promote ExpSandbox -> 0");
    check(wk_promoted_verified_hits(Tier::ExpSandbox, 0xFFFFFFFFu) == 0u,
          "promote ExpSandbox -> 0 even with UINT32_MAX existing_hits");
    check(wk_promoted_verified_hits(static_cast<Tier>(200), 17u) == 0u, "promote unknown tier -> 0");

    // Boundary sweep: promotion invariants + exact uint64 join sum.
    const std::uint32_t vals[] = {0u, 1u, 2u, 1000u, 0x7FFFFFFFu, 0x80000000u, 0xFFFFFFFEu, 0xFFFFFFFFu};
    bool promo_ok = true, total_ok = true;
    for (std::uint32_t h : vals) {
        if (wk_promoted_verified_hits(Tier::OfficialVerified, h) != h) promo_ok = false;
        if (wk_promoted_verified_hits(Tier::LocalCorrected, h) != h) promo_ok = false;
        if (wk_promoted_verified_hits(Tier::LocalAsr, h) != 0u) promo_ok = false;
        if (wk_promoted_verified_hits(Tier::ExpSandbox, h) != 0u) promo_ok = false;
        if (wk_promoted_verified_hits(static_cast<Tier>(200), h) != 0u) promo_ok = false;
        for (std::uint32_t h2 : vals) {
            if (wk_total_hits(h, h2) != static_cast<std::uint64_t>(h) + static_cast<std::uint64_t>(h2)) total_ok = false;
        }
    }
    check(promo_ok, "ExpSandbox / LocalAsr / unknown always promote with verified_hits == 0 (invariant)");
    check(total_ok, "total_hits equals exact uint64 sum over 8x8 boundary values");
}

// ---- (5) zero heap allocation ---------------------------------------------
void test_zero_alloc() {
    const std::uint64_t before = g_allocs.load(std::memory_order_relaxed);
    std::uint64_t acc = 0;
    for (std::uint32_t c = 0; c < 32768u; ++c) {
        const std::uint16_t w = static_cast<std::uint16_t>(c | ((c & 1u) ? 0x8000u : 0u));
        acc += wk_token_base(w);
        acc += wk_token_is_resonance(w) ? 1u : 0u;
        acc += static_cast<std::uint16_t>(wk_token_pack(wk_token_base(w), wk_token_is_resonance(w)));
        acc += wk_token_drop_band0(w);
        acc += wk_token_drop_band0_base(wk_token_base(w));
        acc += wk_token_drop7_lut()[wk_token_base(w)];
    }
    for (std::uint8_t i = 0; i < 32; ++i) {
        const std::uint8_t o = wk_ortho_pack(i & 3u, (i >> 2) & 1u, i & 3u);
        acc += wk_ortho_coda(o) + wk_ortho_hell(o) + wk_ortho_voice(o);
        acc += wk_tier_weight(static_cast<Tier>(i & 3u));
        acc += wk_promoted_verified_hits(static_cast<Tier>(i & 3u), i);
        acc += wk_total_hits(i, i);
    }
    const std::uint64_t after = g_allocs.load(std::memory_order_relaxed);
    check(after == before, "zero heap allocations during every token spec lookup");
    check(acc != 0u, "lookup loop ran (accumulator non-zero)");
}

}  // namespace

int main() {
    test_word_bounds();
    test_drop7_lut();
    test_ortho();
    test_tier();
    test_hit_helpers();
    test_zero_alloc();
    std::printf("wk_token_spec_test: checks=%d failed=%d -> %s\n", g_checks, g_failed,
                g_failed == 0 ? "PASS" : "FAIL");
    return g_failed == 0 ? 0 : 1;
}
