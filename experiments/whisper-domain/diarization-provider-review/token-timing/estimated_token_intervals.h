#pragma once
// Source-only experimental extractor; never an attribution permission.
#include <whisper.h>
#include <array>
#include <cstdint>
#include <limits>
#include <optional>
#include <cstddef>

namespace wk_token_review {
constexpr int64_t kSamplesPerTick = WHISPER_SAMPLE_RATE / 100;
static_assert(WHISPER_SAMPLE_RATE == 16000 && kSamplesPerTick == 160);
constexpr int64_t kMaxRetained = 288000;
constexpr int kMaxLexical = 2048;
constexpr int kMaxAllTokens = 4096;
constexpr int kMaxSegments = 2048;

struct Extent {
    int64_t epoch, operation, accepted_start, retained_count, accepted_end;
};
enum class Provenance { WHISPER_EXPERIMENTAL_ESTIMATE };
struct Interval {
    int segment, token, lexical_ordinal; // native indexes only; no text or token ID
    int64_t start, end; // half-open in caller's verified accepted-sample coordinates
    static constexpr Provenance provenance = Provenance::WHISPER_EXPERIMENTAL_ESTIMATE;
    static constexpr bool source_eligible = false;
};
struct Batch {
    int64_t epoch, operation;
    int count = 0;
    std::array<Interval, kMaxLexical> estimated{};
};

inline bool valid_extent(const Extent &e) {
    return e.epoch >= 0 && e.operation >= 0 && e.accepted_start >= 0 &&
           e.retained_count > 0 && e.retained_count <= kMaxRetained &&
           e.accepted_start <= std::numeric_limits<int64_t>::max() - e.retained_count &&
           e.accepted_end == e.accepted_start + e.retained_count;
}

// Only for successful fresh state owned by one explicit offline review decode.
// p must be the exact params passed to that decode; e must be an independently
// proven contiguous input extent and operation (not inferred by this helper).
// Call after success and before state free; caller must reject stale/revoked
// epoch/operation again at any later admission. No model/state is opened here.
inline std::optional<Batch> estimate(
    whisper_context *ctx, whisper_state *state, const whisper_full_params &p,
    const Extent &e, bool completed_successfully_current)
{
    if (!completed_successfully_current || !ctx || !state || !valid_extent(e) ||
        p.no_timestamps || !p.token_timestamps || p.vad ||
        p.offset_ms != 0 || p.duration_ms != 0 ||
        whisper_full_n_vad_segments_from_state(state) != 0)
        return std::nullopt;

    const int eot = whisper_token_eot(ctx);
    const int ns = whisper_full_n_segments_from_state(state);
    if (eot <= 0 || ns <= 0 || ns > kMaxSegments) return std::nullopt;
    const int64_t max_tick = e.retained_count / kSamplesPerTick;
    Batch out{e.epoch, e.operation};
    int all_tokens = 0;
    int64_t prev_end = 0, prev_segment_end = 0;
    for (int i=0; i<ns; ++i) {
        const int64_t s0 = whisper_full_get_segment_t0_from_state(state, i);
        const int64_t s1 = whisper_full_get_segment_t1_from_state(state, i);
        const int nt = whisper_full_n_tokens_from_state(state,i);
        if (s0 < prev_segment_end || s1 <= s0 || s1 > max_tick ||
            nt <= 0 || nt > kMaxAllTokens - all_tokens)
            return std::nullopt;
        prev_segment_end = s1;
        all_tokens += nt;
        for (int t=0; t<nt; ++t) {
            const auto id = whisper_full_get_token_id_from_state(state,i,t);
            if (id < 0) return std::nullopt;
            if (id >= eot) continue; // special/control/timestamp tokens not lexical
            const auto data = whisper_full_get_token_data_from_state(state,i,t);
            if (data.id != id || data.t0 < s0 || data.t0 < prev_end ||
                data.t1 <= data.t0 || data.t1 > s1 ||
                out.count == kMaxLexical) return std::nullopt;
            // Guarded above: no internal padding, clipping, interpolation or overflow here.
            const int64_t start = e.accepted_start + data.t0*kSamplesPerTick;
            const int64_t end = e.accepted_start + data.t1*kSamplesPerTick;
            out.estimated[out.count] = {i,t,out.count,start,end};
            ++out.count;
            prev_end = data.t1;
        }
    }
    if (!out.count) return std::nullopt;
    return out;
}
}
