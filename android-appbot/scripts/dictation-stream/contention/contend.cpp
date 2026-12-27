// Final decode (bridge.cpp settings, nice 5) beside busy threads at the default priority, as the live word engine is on a phone.
#include "whisper.h"
#include <sys/resource.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <string>
#include <thread>
#include <vector>
int main(int argc, char **argv) {
    whisper_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
    auto cp = whisper_context_default_params(); cp.use_gpu = false;
    auto *ctx = whisper_init_from_file_with_params_no_state(argv[1], cp);
    FILE *f = fopen(argv[2], "rb"); if (!ctx || !f) return 2;
    std::vector<short> b(4 << 20); size_t n = fread(b.data(), 2, b.size(), f); fclose(f);
    std::vector<float> v; for (size_t i = 22; i < n; ++i) v.push_back(b[i] / 32768.f);  // 44 byte header, checked by retry.cpp
    printf("cores=%u build=%s audio=%.1f\n", std::thread::hardware_concurrency(), argv[3], v.size() / 16000.);
    for (int busy : {0, 1, 2, 4}) {
        std::atomic<bool> stop{false}; std::vector<std::thread> load;
        for (int i = 0; i < busy; ++i) load.emplace_back([&] { volatile double x = 1; while (!stop) for (int k = 0; k < 10000; ++k) x = x * 1.0000001; });
        for (int threads : {4, 3, 2, 1}) for (int nice : {5, 0}) {
            double best = 1e9, worst = 0;
            for (int turn = 0; turn < 3; ++turn) std::thread([&] {  // a fresh thread per decode: nice cannot be lowered back without rights
                setpriority(PRIO_PROCESS, 0, nice);
                auto p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
                p.n_threads = threads; p.language = "ko"; p.no_context = true; p.no_timestamps = true; p.greedy.best_of = 1;
                p.print_special = p.print_progress = p.print_realtime = p.print_timestamps = false;
                p.audio_ctx = std::min(1500, std::max(64, (int(v.size()) / 320 + 64 + 63) / 64 * 64));
                auto t = std::chrono::steady_clock::now();
                auto *s = whisper_init_state(ctx); whisper_full_with_state(ctx, s, p, v.data(), v.size()); whisper_free_state(s);
                double sec = std::chrono::duration<double>(std::chrono::steady_clock::now() - t).count();
                best = std::min(best, sec); worst = std::max(worst, sec);
            }).join();
            printf("%-6s busy=%d threads=%d nice=%d sec best=%6.2f worst=%6.2f\n", argv[3], busy, threads, nice, best, worst); fflush(stdout);
        }
        stop = true; for (auto &t : load) t.join();
    }
}
