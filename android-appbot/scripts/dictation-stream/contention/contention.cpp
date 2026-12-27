// Live-word delay and update gaps of the streaming engine, alone and while a whisper final decodes beside it.
// Engine-level measurement with the app's settings (streaming 2 threads, whisper 4); NOT the app itself.
// Usage: contention STREAM_DIR WHISPER_MODEL RUNS WAV...   Prints numbers only, never recognized text.
#include "sherpa-onnx/c-api/c-api.h"
#include <whisper.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <thread>
#include <vector>

using Clock = std::chrono::steady_clock;
static double ms(Clock::duration d) { return std::chrono::duration<double, std::milli>(d).count(); }

// The test wavs are 16 kHz mono PCM16 with a plain 44-byte header.
static std::vector<float> wav(const char *path) {
    std::vector<float> out;
    FILE *f = std::fopen(path, "rb");
    if (!f || std::fseek(f, 44, SEEK_SET)) { std::fprintf(stderr, "cannot read %s\n", path); std::exit(1); }
    int16_t s;
    while (std::fread(&s, 2, 1, f) == 1) out.push_back(s / 32768.0f);
    std::fclose(f);
    return out;
}

static double pct(std::vector<double> v, double q) {
    if (v.empty()) return -1;
    std::sort(v.begin(), v.end());
    return v[std::min(v.size() - 1, static_cast<size_t>(q * v.size()))];
}

int main(int argc, char **argv) {
    if (argc < 5) { std::fprintf(stderr, "usage: contention STREAM_DIR WHISPER_MODEL RUNS WAV...\n"); return 2; }
    const std::string dir = argv[1];
    const std::string e = dir + "/encoder.onnx", d = dir + "/decoder.onnx", j = dir + "/joiner.onnx", t = dir + "/tokens.txt";
    SherpaOnnxOnlineRecognizerConfig config = {};
    config.feat_config.sample_rate = 16000;
    config.feat_config.feature_dim = 80;
    config.model_config.transducer.encoder = e.c_str();
    config.model_config.transducer.decoder = d.c_str();
    config.model_config.transducer.joiner = j.c_str();
    config.model_config.tokens = t.c_str();
    config.model_config.num_threads = 2;
    config.model_config.provider = "cpu";
    config.decoding_method = "greedy_search";
    const SherpaOnnxOnlineRecognizer *recognizer = SherpaOnnxCreateOnlineRecognizer(&config);
    auto cp = whisper_context_default_params();
    cp.use_gpu = false;
    whisper_context *whisper = whisper_init_from_file_with_params_no_state(argv[2], cp);
    if (!recognizer || !whisper) { std::fprintf(stderr, "engine not opened\n"); return 1; }
    const int runs = std::atoi(argv[3]);
    std::vector<std::vector<float>> clips;
    for (int i = 4; i < argc; i++) clips.push_back(wav(argv[i]));
    const auto &final_clip = clips.back(); // the sentence whose final is "running"

    for (int busy = 0; busy < 2; busy++) {
        std::atomic<bool> stop{false}, decoding{false};
        std::vector<double> finals;
        std::thread final_thread;
        if (busy) final_thread = std::thread([&] {
            while (!stop.load()) {
                const int n = static_cast<int>(final_clip.size());
                auto p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
                p.n_threads = std::max(2, std::min(4, static_cast<int>(std::thread::hardware_concurrency())));
                p.language = "ko"; p.no_context = true; p.no_timestamps = true;
                p.print_special = p.print_progress = p.print_realtime = p.print_timestamps = false;
                p.audio_ctx = std::min(1500, std::max(64, (n / 320 + 64 + 63) / 64 * 64));
                p.max_tokens = 48 + 16 * ((n + 15999) / 16000);
                const auto start = Clock::now();
                whisper_state *state = whisper_init_state(whisper);
                decoding.store(true);
                whisper_full_with_state(whisper, state, p, final_clip.data(), n);
                whisper_free_state(state);
                finals.push_back(ms(Clock::now() - start));
            }
        });
        while (busy && !decoding.load()) std::this_thread::sleep_for(std::chrono::milliseconds(5));
        std::vector<double> first, gaps, lag;
        for (int run = 0; run < runs; run++) for (const auto &clip : clips) {
            const SherpaOnnxOnlineStream *stream = SherpaOnnxCreateOnlineStream(recognizer);
            std::string shown;
            const auto begin = Clock::now();
            auto last = begin;
            bool any = false;
            double worst = 0;
            for (size_t at = 0; at < clip.size(); at += 320) {
                const int n = static_cast<int>(std::min<size_t>(320, clip.size() - at));
                // A 20 ms frame exists only once it has been spoken.
                std::this_thread::sleep_until(begin + std::chrono::microseconds((at + n) * 1000000 / 16000));
                SherpaOnnxOnlineStreamAcceptWaveform(stream, 16000, clip.data() + at, n);
                while (SherpaOnnxIsOnlineStreamReady(recognizer, stream)) SherpaOnnxDecodeOnlineStream(recognizer, stream);
                const SherpaOnnxOnlineRecognizerResult *r = SherpaOnnxGetOnlineStreamResult(recognizer, stream);
                const auto now = Clock::now();
                worst = std::max(worst, ms(now - begin) - (at + n) / 16.0);
                if (r && r->text && *r->text && shown != r->text) {
                    if (!any) first.push_back(ms(now - begin)); else gaps.push_back(ms(now - last));
                    any = true; last = now; shown = r->text;
                }
                if (r) SherpaOnnxDestroyOnlineRecognizerResult(r);
            }
            lag.push_back(worst);
            SherpaOnnxDestroyOnlineStream(stream);
        }
        stop.store(true);
        if (final_thread.joinable()) final_thread.join();
        std::printf("%s: utterances=%zu first_word_ms p50=%.0f p90=%.0f max=%.0f | update_gap_ms p50=%.0f p90=%.0f max=%.0f"
                    " | worst_frame_lag_ms p50=%.0f max=%.0f | final_decode_ms n=%zu p50=%.0f\n",
            busy ? "with_final" : "alone", lag.size(), pct(first, .5), pct(first, .9), pct(first, 1.0),
            pct(gaps, .5), pct(gaps, .9), pct(gaps, 1.0), pct(lag, .5), pct(lag, 1.0), finals.size(), pct(finals, .5));
        std::fflush(stdout);
    }
    whisper_free(whisper);
    SherpaOnnxDestroyOnlineRecognizer(recognizer);
    return 0;
}
