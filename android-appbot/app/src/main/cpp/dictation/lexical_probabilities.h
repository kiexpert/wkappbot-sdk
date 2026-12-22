#pragma once
#include <whisper.h>
#include <array>
#include <cmath>

namespace wk_dictation {
constexpr int kLexicalCapacity = 2048;
// Only completed-state token probabilities, no token timestamps. A negative
// result invalidates ALL metadata, not text. Never truncate a long decode,
// include special/control tokens, or substitute estimates for absent values.
inline int collect_lexical_probabilities(whisper_context *context, whisper_state *state, float *probabilities) {
    if (!context || !state || !probabilities) return -1;
    const auto eot = whisper_token_eot(context);
    const int segments = whisper_full_n_segments_from_state(state);
    if (eot <= 0 || segments < 0) return -1;
    int count = 0;
    for (int i=0; i<segments; ++i) {
        const int tokens = whisper_full_n_tokens_from_state(state, i);
        if (tokens < 0) return -1;
        for (int t=0; t<tokens; ++t) {
            const auto id = whisper_full_get_token_id_from_state(state, i, t);
            if (id < 0) return -1;
            if (id >= eot) continue;
            const auto p = whisper_full_get_token_p_from_state(state, i, t);
            if (count == kLexicalCapacity || !std::isfinite(p) || p < 0 || p > 1) return -1;
            probabilities[count++] = p;
        }
    }
    return count > 0 ? count : -1;
}
}
