// tests/test_theta_rebase.cpp — verifies the 127-slot monotonic deque rebase:
// a long slowly-increasing energy ramp makes the deque tail grow past cap-6,
// so rebase() must fire repeatedly while overflow stays 0.
#include <cstdio>
#include "theta_pll_bezier.hpp"

int main() {
    wk::ThetaPLLBezierLong d;
    int boundaries = 0;
    for (int i = 0; i < 5000; ++i) {
        double rms = 0.001 + 0.0002 * i * 0.01;  // slowly increasing -> tail grows, rebase must fire
        if (rms > 0.5) rms = 0.5;
        const auto o = d.step(rms, 0.1, 0.05);
        if (o.boundary) ++boundaries;
    }
    const bool ok = (d.rebase_count() > 0) && (d.overflow() == 0);
    std::printf("theta_rebase_test: frames=%d rebase=%lld overflow=%lld rate_sps=%.4f -> %s\n",
                d.frame_count(), (long long)d.rebase_count(), (long long)d.overflow(),
                d.rate_sps(), ok ? "PASS" : "FAIL");
    return ok ? 0 : 1;
}
