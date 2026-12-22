// Decode-speed bench with the same greedy parameters as bridge.cpp. usage: bench MODEL WAV THREADS CTXMODE(full|sized)
#include <whisper.h>
#include <sys/resource.h>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <algorithm>
#include <cstdint>
#include <string>
#include <vector>
static void mute(enum ggml_log_level, const char *, void *) {}
int main(int argc, char **argv) {
    if (argc != 5) return 2;
    FILE *f = std::fopen(argv[2], "rb");
    if (!f) return 2;
    std::fseek(f, 44, SEEK_SET); // canonical 16 kHz mono s16 header written by ffmpeg -bitexact
    std::vector<int16_t> pcm(288000);
    pcm.resize(std::fread(pcm.data(), 2, pcm.size(), f));
    std::fclose(f);
    std::vector<float> samples(pcm.size());
    for (size_t i = 0; i < pcm.size(); ++i) samples[i] = pcm[i] / 32768.0f;
    whisper_log_set(mute, nullptr);
    auto cp = whisper_context_default_params(); cp.use_gpu = false;
    const auto l0 = std::chrono::steady_clock::now();
    auto *model = whisper_init_from_file_with_params_no_state(argv[1], cp);
    const double load = std::chrono::duration<double>(std::chrono::steady_clock::now() - l0).count();
    if (!model) return 3;
    const int threads = std::atoi(argv[3]);
    const int n = static_cast<int>(samples.size());
    int ctx = 0;
    if (!std::strcmp(argv[4], "sized")) ctx = std::min(1500, ((n / 320 + 64 + 63) / 64) * 64);
    std::vector<double> times; std::string text;
    for (int run = 0; run < 3; ++run) {
        auto p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        p.n_threads = threads; p.language = "ko"; p.translate = false; p.no_context = true; p.no_timestamps = true;
        p.print_special = p.print_progress = p.print_realtime = p.print_timestamps = false;
        p.audio_ctx = ctx;
        const auto t0 = std::chrono::steady_clock::now();
        auto *state = whisper_init_state(model);
        if (!state || whisper_full_with_state(model, state, p, samples.data(), n)) return 4;
        times.push_back(std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count());
        text.clear();
        for (int i = 0; i < whisper_full_n_segments_from_state(state); ++i) text += whisper_full_get_segment_text_from_state(state, i);
        whisper_free_state(state);
    }
    std::sort(times.begin(), times.end());
    rusage u{}; getrusage(RUSAGE_SELF, &u);
    std::printf("load=%.2f seconds=%.2f audio=%.1f ctx=%d peakMB=%ld text=%s\n", load, times[1], n / 16000.0, ctx, u.ru_maxrss / 1024, text.c_str());
    whisper_free(model);
    return 0;
}
