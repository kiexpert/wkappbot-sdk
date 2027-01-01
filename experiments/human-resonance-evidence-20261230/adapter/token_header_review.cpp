// Compile with the exact proposed #1681 wk_token_spec.hpp (not a duplicate codec).
// Review-only. The candidate adapter may never infer bit15 from span metadata.
#include "wk_token_spec.hpp"
#include <cstdint>
#include <iostream>
int main() {
    std::uint64_t checked = 0;
    for (std::uint32_t i = 0; i < 32768; ++i) {
        auto base = static_cast<std::uint16_t>(i);
        // Existing v1 is unknown regardless of the encoded zero bit.
        const auto unflagged = wk_token_pack(base, false);
        // Synthetic codec mechanics ONLY; no acoustic meaning assigned here.
        const auto flagged = wk_token_pack(base, true);
        if (wk_token_base(unflagged) != base || wk_token_base(flagged) != base ||
            wk_token_is_resonance(unflagged) || !wk_token_is_resonance(flagged) ||
            unflagged < 0 || flagged >= 0 ||
            wk_token_base(wk_token_drop_band0(unflagged)) != wk_token_base(wk_token_drop_band0(flagged)) ||
            wk_token_is_resonance(wk_token_drop_band0(unflagged)) ||
            !wk_token_is_resonance(wk_token_drop_band0(flagged))) return 1;
        checked += 2;
    }
    std::cout << "Header codec mechanics " << checked << "/65536; no real frame classification\n";
}
