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
#include <thread>
#include <vector>
namespace {
struct Decoder {
    explicit Decoder(whisper_context *ptr) : model(ptr, whisper_free) {}
    std::unique_ptr<whisper_context, decltype(&whisper_free)> model;
    std::atomic<bool> stop{false};
    // Read-only counters for final (not preview) decodes: calls, temperature passes, worst call.
    std::atomic<int64_t> decodes{0}, passes{0}, max_passes{0};
};
// Every temperature pass starts with exactly one logits callback for an empty token sequence.
void count_pass(whisper_context *, whisper_state *, const whisper_token_data *, int n_tokens, float *, void *opaque) {
    if (n_tokens == 0) ++*static_cast<int *>(opaque);
}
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
jbyteArray decode(JNIEnv *j, jlong h, jshortArray data, jint n, jfloatArray lexical, jint preview_ms = 0) {
    // Opt-in buffer layout: first float = exact count, -1 unavailable; then lexical p.
    if (lexical) {
        if (j->GetArrayLength(lexical) != wk_dictation::kLexicalCapacity + 1) return nullptr;
        std::array<float, wk_dictation::kLexicalCapacity + 1> unavailable{};
        unavailable[0] = -1.0f;
        j->SetFloatArrayRegion(lexical, 0, static_cast<jsize>(unavailable.size()), unavailable.data());
        if (j->ExceptionCheck()) return nullptr;
    }
    auto *d=decoder(h);
    if (!d || !data || n<=0 || n>288000 || n>j->GetArrayLength(data) || stopped(d)) return nullptr;
    DecodeBudget budget{d, preview_ms > 0, std::chrono::steady_clock::now() + std::chrono::milliseconds(preview_ms)};
    try {
        Scrubbed<jshort> input(n); Scrubbed<float> samples(n);
        j->GetShortArrayRegion(data,0,n,input.data());
        if (j->ExceptionCheck()) return nullptr;
        for (int i=0;i<n;++i) samples[i]=input[i]/32768.0f;
        auto p=whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        p.n_threads=std::clamp(static_cast<int>(std::thread::hardware_concurrency()),2,4); p.language="ko"; p.translate=false; p.no_context=true; p.no_timestamps=true;
        p.print_special=p.print_progress=p.print_realtime=p.print_timestamps=false;
        p.abort_callback=DecodeBudget::abort; p.abort_callback_user_data=&budget;
        // Upstream only stops a repeating decode at 220 tokens, then repeats that at up to five temperatures with
        // five samplers each. Scale the limit with the audio: 48 plus 16 per started second (speech uses about 8 at most).
        // Reaching the limit fails the pass (see CMakeLists.txt), so it falls back exactly as upstream's loop guard does.
        p.max_tokens=48+16*((static_cast<int>(n)+15999)/16000);
        int passes=0;
        p.logits_filter_callback=count_pass; p.logits_filter_callback_user_data=&passes;
        // Encode only the utterance, not the whole 30 s window: one encoder frame per 320 samples, a 64-frame margin,
        // rounded up to 64, at most the model's 1500. Final decode keeps the existing margin.
        // Preview only: omit extra context padding; result is provisional and may retract.
        p.audio_ctx=std::min(1500,std::max(64,(static_cast<int>(n)/320+(preview_ms > 0 ? 0 : 64)+63)/64*64));
        auto state=std::unique_ptr<whisper_state,decltype(&whisper_free_state)>(
            whisper_init_state(d->model.get()),whisper_free_state);
        if (!state || DecodeBudget::abort(&budget)) return nullptr;
        const int failed = whisper_full_with_state(d->model.get(),state.get(),p,samples.data(),n);
        if (preview_ms == 0) { // one decoder thread writes; status only reads
            d->decodes.fetch_add(1); d->passes.fetch_add(passes);
            if (passes > d->max_passes.load()) d->max_passes.store(passes);
        }
        if (failed || DecodeBudget::abort(&budget)) return nullptr;
        std::string text;
        for(int i=0;i<whisper_full_n_segments_from_state(state.get());++i) {
            const char *s=whisper_full_get_segment_text_from_state(state.get(),i);
            if (!s || std::strlen(s)>8192-text.size()) return nullptr;
            text+=s;
        }
        if (text.empty() || DecodeBudget::abort(&budget)) return nullptr;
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
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_decode(JNIEnv *j, jclass, jlong h, jshortArray data, jint n) {
    return decode(j,h,data,n,nullptr);
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_decodeLivePrefix(JNIEnv *j, jclass, jlong h, jshortArray data, jint n, jint budget_ms) {
    if (budget_ms <= 0 || budget_ms > 1000) return nullptr;
    return decode(j,h,data,n,nullptr,budget_ms);
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_decodeWithLexicalProbabilities(JNIEnv *j, jclass, jlong h, jshortArray data, jint n, jfloatArray lexical) {
    if (!lexical) return nullptr;
    return decode(j,h,data,n,lexical);
}
extern "C" JNIEXPORT jlongArray JNICALL
Java_kr_kivilab_appbot_ui_WhisperPcmBridge_passCounts(JNIEnv *j, jclass, jlong h) {
    auto *d=decoder(h);
    if (!d) return nullptr;
    const jlong values[3]={d->decodes.load(), d->passes.load(), d->max_passes.load()};
    auto out=j->NewLongArray(3);
    if (out) j->SetLongArrayRegion(out,0,3,values);
    return out;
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
