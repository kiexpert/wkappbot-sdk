#include <jni.h>
#include <whisper.h>
#include "lexical_probabilities.h"
#include "fixed_scrubbed.h"
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>
#include <sys/resource.h>
namespace {
struct Decoder {
    explicit Decoder(whisper_context *ptr) : model(ptr, whisper_free) {}
    std::unique_ptr<whisper_context, decltype(&whisper_free)> model;
    std::atomic<bool> stop{false};
};
void mute(enum ggml_log_level, const char *, void *) {}
void quiet_engine() {
    static std::once_flag quiet;
    std::call_once(quiet, [] { whisper_log_set(mute,nullptr); });
}
bool stopped(void *p) { return static_cast<Decoder *>(p)->stop.load(); }
struct DecodeBudget {
    Decoder *owner;
    bool bounded;
    std::chrono::steady_clock::time_point deadline;
    static bool abort(void *opaque) {
        auto &b = *static_cast<DecodeBudget *>(opaque);
        return stopped(b.owner) ||
            (b.bounded && std::chrono::steady_clock::now() >= b.deadline);
    }
};
// The sentence decode gives way to the live words: whisper's helper threads start inside the decode and take over this
// thread's nice value. 5 is below the default and above the background group, which would move it to the small cores.
struct GiveWay {
    int before = getpriority(PRIO_PROCESS, 0);
    explicit GiveWay(bool on) { if (on && before < 5) setpriority(PRIO_PROCESS, 0, 5); }
    ~GiveWay() { setpriority(PRIO_PROCESS, 0, before); }
};
Decoder *decoder(jlong n) { return reinterpret_cast<Decoder *>(static_cast<intptr_t>(n)); }
template<typename T> struct Scrubbed : std::vector<T> {
    explicit Scrubbed(size_t len) : std::vector<T>(len) {}
    ~Scrubbed() { volatile T *p = this->data(); for (size_t i=0; i<this->size(); ++i) p[i]=0; }
};
}
extern "C" JNIEXPORT jlong JNICALL
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_open(JNIEnv *j, jclass, jstring path) {
    if (!path) return 0;
    const char *name = j->GetStringUTFChars(path, nullptr);
    if (!name) return 0;
    struct Text { JNIEnv *jni; jstring value; const char *bytes;
        ~Text() { jni->ReleaseStringUTFChars(value, bytes); } } guard{j,path,name};
    try {
        quiet_engine();
        auto p = whisper_context_default_params(); p.use_gpu = false;
        auto ctx = std::unique_ptr<whisper_context,decltype(&whisper_free)>(
            whisper_init_from_file_with_params_no_state(name,p),whisper_free);
        if (!ctx || !whisper_is_multilingual(ctx.get())) return 0;
        auto result = std::make_unique<Decoder>(ctx.get()); ctx.release();
        return static_cast<jlong>(reinterpret_cast<intptr_t>(result.release()));
    } catch (...) { return 0; }
}
namespace {
jbyteArray decode(JNIEnv *j, jlong h, jshortArray data, jint n, jfloatArray lexical, jint preview_ms = 0, jint limit_ms = 0) {
    // Opt-in buffer layout: first float = exact count, -1 unavailable; then lexical p.
    if (lexical) {
        if (j->GetArrayLength(lexical) != wk_dictation::kLexicalCapacity + 1) return nullptr;
        std::array<float, wk_dictation::kLexicalCapacity + 1> unavailable{};
        unavailable[0] = -1.0f;
        j->SetFloatArrayRegion(lexical, 0, static_cast<jsize>(unavailable.size()), unavailable.data());
        if (j->ExceptionCheck()) return nullptr;
    }
    auto *d=decoder(h);
    if (!d || !data || n<=0 || n>288000 || n>j->GetArrayLength(data) || stopped(d) || limit_ms < 0) return nullptr;
    GiveWay give_way(preview_ms == 0);
    // The preview budget, or the final decode's own time limit (0 = none). It ends this decode only, never Decoder.stop.
    const jint budget_ms = preview_ms > 0 ? preview_ms : limit_ms;
    DecodeBudget budget{d, budget_ms > 0, std::chrono::steady_clock::now() + std::chrono::milliseconds(budget_ms)};
    try {
        Scrubbed<jshort> input(n); Scrubbed<float> samples(n);
        j->GetShortArrayRegion(data,0,n,input.data());
        if (j->ExceptionCheck()) return nullptr;
        for (int i=0;i<n;++i) samples[i]=input[i]/32768.0f;
        auto p=whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        // Two threads. The engine's threads spin at every step until the slowest arrives, and the live engine holds two cores:
        // beside it a one-second decode took 32 s with four threads and 1.7 s with two (1.0 and 1.1 s on idle cores).
        p.n_threads=2; p.language="ko"; p.translate=false; p.no_context=true; p.no_timestamps=true;
        p.print_special=p.print_progress=p.print_realtime=p.print_timestamps=false;
        // A sentence the engine doubts is read up to five more times. One sample per re-read, not five: the same text on every
        // clip it can read, half the time on the ones it cannot. No re-read at all loops one phrase (scripts/dictation-stream/final-retry).
        p.greedy.best_of=1;
        // A decode with a time limit keeps only its one greedy pass: every re-read costs another pass, which beside the live engine
        // runs past the limit, so doubtful sentences were cut off and saved from their live words instead (46 of 289 final decodes
        // in one field session), and the higher re-read temperatures sample a new phrase each time. A text the one pass repeats is
        // given no text by the caller (hasRepeatLoop) so the sentence keeps its live words, as the engine's re-read used to do.
        if (limit_ms > 0) p.temperature_inc=0.0f;
        // No max_tokens: a loop cut there counts as finished and is kept.
        p.abort_callback=DecodeBudget::abort; p.abort_callback_user_data=&budget;
        // Encode only the utterance, not the whole 30 s window: one encoder frame per 320 samples, a 64-frame margin,
        // rounded up to 64, at most the model's 1500. Final decode keeps the existing margin.
        // Preview only: omit extra context padding; result is provisional and may retract.
        p.audio_ctx=std::min(1500,std::max(64,(static_cast<int>(n)/320+(preview_ms > 0 ? 0 : 64)+63)/64*64));
        auto state=std::unique_ptr<whisper_state,decltype(&whisper_free_state)>(
            whisper_init_state(d->model.get()),whisper_free_state);
        // The time limit ends work still in progress (abort_callback inside the engine). A text the engine already finished
        // is kept even when the clock passed the deadline; a cancelled decoder (stopped) still gives no text.
        if (!state || DecodeBudget::abort(&budget) || whisper_full_with_state(d->model.get(),state.get(),p,samples.data(),n) || stopped(d)) return nullptr;
        std::string text;
        for(int i=0;i<whisper_full_n_segments_from_state(state.get());++i) {
            const char *s=whisper_full_get_segment_text_from_state(state.get(),i);
            if (!s || std::strlen(s)>8192-text.size()) return nullptr;
            text+=s;
        }
        if (text.empty() || stopped(d)) return nullptr;
        auto out=j->NewByteArray(static_cast<jsize>(text.size()));
        if (!out) return nullptr;
        j->SetByteArrayRegion(out,0,static_cast<jsize>(text.size()),reinterpret_cast<const jbyte *>(text.data()));
        if (j->ExceptionCheck()) return nullptr;
        if (lexical) {
            Scrubbed<float> probabilities(wk_dictation::kLexicalCapacity + 1);
            int count = wk_dictation::collect_lexical_probabilities(d->model.get(), state.get(), probabilities.data()+1);
            if (count > 0 && !stopped(d)) {
                probabilities[0] = static_cast<float>(count);
                j->SetFloatArrayRegion(lexical, 0, count+1, probabilities.data());
                if (j->ExceptionCheck()) return nullptr;
            }
            if (stopped(d)) return nullptr;
        }
        return out;
    } catch (...) {return nullptr;}
}
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_decode(JNIEnv *j, jclass, jlong h, jshortArray data, jint n, jint limit_ms) {
    return decode(j,h,data,n,nullptr,0,limit_ms);
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_decodeLivePrefix(JNIEnv *j, jclass, jlong h, jshortArray data, jint n, jint budget_ms) {
    if (budget_ms <= 0 || budget_ms > 1000) return nullptr;
    return decode(j,h,data,n,nullptr,budget_ms);
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_decodeWithLexicalProbabilities(JNIEnv *j, jclass, jlong h, jshortArray data, jint n, jfloatArray lexical, jint limit_ms) {
    if (!lexical) return nullptr;
    return decode(j,h,data,n,lexical,0,limit_ms);
}
extern "C" JNIEXPORT void JNICALL
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_cancel(JNIEnv *, jclass, jlong h) {
    if (auto *d=decoder(h)) d->stop.store(true);
}
extern "C" JNIEXPORT void JNICALL
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_close(JNIEnv *, jclass, jlong h) { delete decoder(h); }

extern "C" JNIEXPORT jlong JNICALL
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_openVad(JNIEnv *j, jclass, jstring path) {
    if (!path) return 0;
    const char *name = j->GetStringUTFChars(path,nullptr);
    if (!name) return 0;
    struct Text { JNIEnv *jni; jstring value; const char *bytes;
        ~Text() { jni->ReleaseStringUTFChars(value,bytes); } } guard{j,path,name};
    try {
        quiet_engine();
        auto p=whisper_vad_default_context_params(); p.n_threads=1; p.use_gpu=false;
        auto ctx=std::unique_ptr<whisper_vad_context,decltype(&whisper_vad_free)>(
            whisper_vad_init_from_file_with_params(name,p),whisper_vad_free);
        if (!ctx) return 0;
        // The streaming API deliberately preserves LSTM state; initialize the freshly
        // allocated recurrent buffer before the first 512-sample observation.
        whisper_vad_reset_state(ctx.get());
        return static_cast<jlong>(reinterpret_cast<intptr_t>(ctx.release()));
    } catch (...) { return 0; }
}
extern "C" JNIEXPORT jfloat JNICALL
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_probability(JNIEnv *j, jclass, jlong h, jshortArray values) {
    constexpr int count=512;
    auto *v=reinterpret_cast<whisper_vad_context *>(static_cast<intptr_t>(h));
    if (!v || !values || j->GetArrayLength(values)!=count) return -1;
    try {
        // Fixed 512-sample VAD window: avoid two per-update heap allocations.
        // Keep exact initialization, JNI copy/conversion, recurrent state and wipe.
        FixedScrubbed<jshort, count> original; FixedScrubbed<float, count> input;
        j->GetShortArrayRegion(values,0,count,original.data());
        if (j->ExceptionCheck()) return -1;
        for(int i=0;i<count;++i) input[i]=original[i]/32768.0f;
        if(!whisper_vad_detect_speech_no_reset(v,input.data(),count) || whisper_vad_n_probs(v)!=1) return -1;
        const float *scores=whisper_vad_probs(v);
        return scores ? scores[0] : -1;
    } catch (...) { return -1; }
}
extern "C" JNIEXPORT void JNICALL
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_resetVad(JNIEnv *, jclass, jlong h) {
    if (h) whisper_vad_reset_state(reinterpret_cast<whisper_vad_context *>(static_cast<intptr_t>(h)));
}
extern "C" JNIEXPORT void JNICALL
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_closeVad(JNIEnv *, jclass, jlong h) {
    if (h) whisper_vad_free(reinterpret_cast<whisper_vad_context *>(static_cast<intptr_t>(h)));
}
