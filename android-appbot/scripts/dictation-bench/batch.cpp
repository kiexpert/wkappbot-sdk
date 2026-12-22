// Batch decode with the app's parameters (greedy, ko, sized audio_ctx, 4 threads). usage: batch MODEL LIST  (LIST: raw s16 16 kHz paths)
#include <whisper.h>
#include <algorithm>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <fstream>
#include <string>
#include <vector>
static void mute(enum ggml_log_level, const char *, void *) {}
int main(int argc, char **argv) {
    if (argc != 3) return 2;
    whisper_log_set(mute, nullptr);
    auto cp = whisper_context_default_params(); cp.use_gpu = false;
    auto *model = whisper_init_from_file_with_params_no_state(argv[1], cp);
    if (!model) return 3;
    std::ifstream list(argv[2]); std::string path;
    while (std::getline(list, path)) {
        FILE *f = std::fopen(path.c_str(), "rb");
        if (!f) return 4;
        std::vector<int16_t> pcm(288000); // the app's utterance limit (18 s)
        pcm.resize(std::fread(pcm.data(), 2, pcm.size(), f));
        std::fclose(f);
        std::vector<float> samples(pcm.size());
        for (size_t i = 0; i < pcm.size(); ++i) samples[i] = pcm[i] / 32768.0f;
        const int n = static_cast<int>(samples.size());
        auto p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        p.n_threads = 4; p.language = "ko"; p.translate = false; p.no_context = true; p.no_timestamps = true;
        p.print_special = p.print_progress = p.print_realtime = p.print_timestamps = false;
        p.audio_ctx = std::min(1500, (n / 320 + 64 + 63) / 64 * 64);
        const auto t0 = std::chrono::steady_clock::now();
        auto *state = whisper_init_state(model);
        if (!state || whisper_full_with_state(model, state, p, samples.data(), n)) return 5;
        const double s = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        std::string text;
        for (int i = 0; i < whisper_full_n_segments_from_state(state); ++i) text += whisper_full_get_segment_text_from_state(state, i);
        whisper_free_state(state);
        for (auto &c : text) if (c == '\n' || c == '\t') c = ' ';
        std::printf("%s\t%.3f\t%.3f\t%s\n", path.c_str(), s, n / 16000.0, text.c_str());
        std::fflush(stdout);
    }
    whisper_free(model);
    return 0;
}
