// JNI for DictationWindowNative: reads one whole clip with SenseVoice through the sherpa-onnx offline C API.
// The streaming model stays silent on far, echoing speech; this one reads the utterance so far, again and again.
#include <jni.h>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
#include "sherpa-onnx/c-api/c-api.h"

namespace {
struct Utf {
    JNIEnv *env; jstring text; const char *chars;
    Utf(JNIEnv *e, jstring s) : env(e), text(s), chars(s ? e->GetStringUTFChars(s, nullptr) : nullptr) {}
    ~Utf() { if (chars) env->ReleaseStringUTFChars(text, chars); }
};

bool Tag(const char *token) { return std::strncmp(token, "<|", 2) == 0; }
}

#define WK(name) Java_kr_kivilab_appbot_ui_DictationWindowNative_##name

extern "C" JNIEXPORT jlong JNICALL WK(create)(JNIEnv *env, jclass, jstring model, jstring tokens, jint threads) {
    Utf m(env, model), t(env, tokens);
    if (!m.chars || !t.chars) return 0;
    SherpaOnnxOfflineRecognizerConfig config = {};
    config.feat_config.sample_rate = 16000;
    config.feat_config.feature_dim = 80;
    config.model_config.sense_voice.model = m.chars;
    config.model_config.sense_voice.language = "ko";
    // Sentence marks come only with this on; LiveWindowAsr decides when the last one is shown.
    config.model_config.sense_voice.use_itn = 1;
    config.model_config.tokens = t.chars;
    config.model_config.num_threads = threads;
    config.model_config.provider = "cpu";
    config.decoding_method = "greedy_search";
    return reinterpret_cast<jlong>(SherpaOnnxCreateOfflineRecognizer(&config));
}

// "startSeconds\ttoken\n" for every token of the clip; no line at all when the model says there is no speech.
extern "C" JNIEXPORT jbyteArray JNICALL WK(decode)(JNIEnv *env, jclass, jlong handle, jshortArray pcm, jint count) {
    const SherpaOnnxOfflineRecognizer *recognizer = reinterpret_cast<const SherpaOnnxOfflineRecognizer *>(handle);
    if (!recognizer || !pcm || count <= 0 || count > 480000 || count > env->GetArrayLength(pcm)) return nullptr;
    std::vector<jshort> raw(count);
    std::vector<float> samples(count);
    env->GetShortArrayRegion(pcm, 0, count, raw.data());
    for (int i = 0; i < count; i++) samples[i] = raw[i] / 32768.0f;
    const SherpaOnnxOfflineStream *stream = SherpaOnnxCreateOfflineStream(recognizer);
    if (!stream) return nullptr;
    SherpaOnnxAcceptWaveformOffline(stream, 16000, samples.data(), count);
    SherpaOnnxDecodeOfflineStream(recognizer, stream);
    std::string out;
    const SherpaOnnxOfflineRecognizerResult *r = SherpaOnnxGetOfflineStreamResult(stream);
    if (r) {
        const bool speech = !r->lang || std::strcmp(r->lang, "<|nospeech|>") != 0;
        for (int i = 0; speech && i < r->count; i++) {
            if (Tag(r->tokens_arr[i])) continue;
            char start[32];
            std::snprintf(start, sizeof start, "%.2f\t", r->timestamps ? r->timestamps[i] : 0.0f);
            out += start;
            out += r->tokens_arr[i];
            out += '\n';
        }
        SherpaOnnxDestroyOfflineRecognizerResult(r);
    }
    SherpaOnnxDestroyOfflineStream(stream);
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(out.size()));
    if (bytes) env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(out.size()), reinterpret_cast<const jbyte *>(out.data()));
    return bytes;
}

extern "C" JNIEXPORT void JNICALL WK(destroy)(JNIEnv *, jclass, jlong handle) {
    if (handle) SherpaOnnxDestroyOfflineRecognizer(reinterpret_cast<const SherpaOnnxOfflineRecognizer *>(handle));
}
