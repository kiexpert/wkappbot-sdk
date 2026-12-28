// tests/test_reset_carry.cpp — reset() must drop the carried partial hop: samples of one stream
// must never enter the next one.
#include <cstdint>
#include <cstdio>
#include <memory>
#include <vector>
#include "lattice_runner.hpp"

int main() {
    auto r = std::make_unique<wk::LatticeRunner>();
    const std::vector<int16_t> pcm(160, 1000);
    r->feed(pcm.data(), 100);  // 100 samples stay in the carry buffer
    r->reset();
    const size_t hops = r->feed(pcm.data(), 60);  // a new stream of 60 samples holds no full hop
    const bool ok = hops == 0;
    std::printf("reset_carry_test: hops after reset=%zu -> %s\n", hops, ok ? "PASS" : "FAIL");
    return ok ? 0 : 1;
}
