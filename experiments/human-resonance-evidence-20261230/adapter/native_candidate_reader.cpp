// Review-only reader of the existing native C API. No PCM output or storage.
// stdin: mono 16kHz signed 16-bit LE. stdout: numerical candidate records.
// The 320-sample feed and latest-two snapshot match Android JNI producer.
#include "wk_shorthand_capi.h"
#include <array>
#include <cstdint>
#include <iostream>
int main(int argc, char**) {
    if (argc != 1) return 2;
    WkRunnerConfig cfg{};
    wk_config_default(&cfg);
    cfg.n_words = 5;
    cfg.tempo_adapt = 1;
    cfg.max_tracks = 1024;
    cfg.max_echo_tracks = 1024;
    cfg.echo_shadow = 1;
    cfg.collect_events = 0;
    auto* h = wk_runner_create(&cfg);
    if (!h) return 1;
    wk_runner_set_resonance_enabled(h, 1);
    std::uint64_t previous = 0, emitted = 0;
    std::int64_t last_id = -1;
    std::array<char, 640> bytes{};
    std::array<std::int16_t, 320> pcm{};
    int result = 0;
    while (std::cin.read(bytes.data(), bytes.size()) || std::cin.gcount()) {
        const auto n = std::cin.gcount();
        if (n <= 0 || (n % 2)) { result = 2; break; }
        for (std::streamsize i = 0; i < n/2; ++i) {
            unsigned word = static_cast<unsigned char>(bytes[2*i]) |
                         (static_cast<unsigned>(static_cast<unsigned char>(bytes[2*i+1])) << 8);
            pcm[i] = static_cast<std::int16_t>(word >= 32768 ? static_cast<int>(word)-65536 : static_cast<int>(word));
        }
        wk_runner_feed(h, pcm.data(), n/2);
        WkResonanceStats stats{};
        wk_runner_get_resonance_stats(h, &stats);
        if (stats.spawned != previous) {
            const auto keep = stats.active < 2 ? stats.active : 2;
            for (std::size_t i = stats.active-keep; i < stats.active; ++i) {
                WkResonanceCandidate c{};
                if (!wk_runner_get_resonance_candidate(h,i,&c)) { result = 1; break; }
                if (c.id <= last_id) continue;
                last_id = c.id;
                ++emitted;
                std::cout << "[" << c.id << "," << c.born_ms << "," << c.last_support_ms
                          << "," << c.evidence << "," << c.cross_support << "]\n";
            }
            if (result) break;
        }
        previous = stats.spawned;
    }
    // No flush padding: Android only captures causal native candidates while
    // authorized and cannot complete a retained span after its capture ends.
    WkResonanceStats stats{};
    wk_runner_get_resonance_stats(h, &stats);
    std::cerr << "native_spawned=" << stats.spawned << " emitted_records=" << emitted << "\n";
    wk_runner_destroy(h);
    return result || std::cin.bad() || !std::cout ? (result ? result : 1) : 0;
}
