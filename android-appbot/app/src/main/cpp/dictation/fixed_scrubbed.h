#pragma once
#include <array>
#include <cstddef>

// Fixed-size per-call scratch. Original vector scratch was zero-initialized
// and scrubbed with volatile stores; preserve both on every return path.
// No copy, move, persistent buffer or heap allocation.
template <typename T, std::size_t N>
class FixedScrubbed final {
    std::array<T, N> values{};
public:
    FixedScrubbed() = default;
    FixedScrubbed(const FixedScrubbed&) = delete;
    FixedScrubbed& operator=(const FixedScrubbed&) = delete;
    ~FixedScrubbed() noexcept {
        volatile T* p = values.data();
        for (std::size_t i = 0; i < N; ++i) p[i] = 0;
    }
    T* data() noexcept { return values.data(); }
    T& operator[](std::size_t i) noexcept { return values[i]; }
};
