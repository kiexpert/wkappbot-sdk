// JNI for DictationStreamNative: a thin, single-threaded wrapper over the sherpa-onnx online (streaming) C API.
#include <jni.h>
#include <cstdio>
#include <string>
#include <vector>
#include "sherpa-onnx/c-api/c-api.h"

namespace {
struct Session {
    const SherpaOnnxOnlineRecognizer *recognizer;
    const SherpaOnnxOnlineStream *stream;
};

struct Utf {
    JNIEnv *env; jstring text; const char *chars;
    Utf(JNIEnv *e, jstring s) : env(e), text(s), chars(s ? e->GetStringUTFChars(s, nullptr) : nullptr) {}
    ~Utf() { if (chars) env->ReleaseStringUTFChars(text, chars); }
};
}

#define WK(name) Java_kr_kivilab_appbot_ui_DictationStreamNative_##name

extern "C" JNIEXPORT jlong JNICALL WK(create)(JNIEnv *env, jclass, jstring encoder, jstring decoder,
                                              jstring joiner, jstring tokens, jint threads) {
    Utf e(env, encoder), d(env, decoder), j(env, joiner), t(env, tokens);
    if (!e.chars || !d.chars || !j.chars || !t.chars) return 0;
    SherpaOnnxOnlineRecognizerConfig config = {};
    config.feat_config.sample_rate = 16000;
    config.feat_config.feature_dim = 80;
    config.model_config.transducer.encoder = e.chars;
    config.model_config.transducer.decoder = d.chars;
    config.model_config.transducer.joiner = j.chars;
    config.model_config.tokens = t.chars;
    config.model_config.num_threads = threads;
    config.model_config.provider = "cpu";
    config.decoding_method = "greedy_search";
    const SherpaOnnxOnlineRecognizer *recognizer = SherpaOnnxCreateOnlineRecognizer(&config);
    if (!recognizer) return 0;
    const SherpaOnnxOnlineStream *stream = SherpaOnnxCreateOnlineStream(recognizer);
    if (!stream) { SherpaOnnxDestroyOnlineRecognizer(recognizer); return 0; }
    return reinterpret_cast<jlong>(new Session{recognizer, stream});
}

extern "C" JNIEXPORT jbyteArray JNICALL WK(feed)(JNIEnv *env, jclass, jlong handle, jshortArray pcm,
                                                 jint offset, jint count) {
    Session *s = reinterpret_cast<Session *>(handle);
    if (!s || !pcm || offset < 0 || count < 0 || count > 16000 || offset > env->GetArrayLength(pcm) - count)
        return nullptr;
    std::vector<jshort> raw(count);
    std::vector<float> samples(count);
    env->GetShortArrayRegion(pcm, offset, count, raw.data());
    for (int i = 0; i < count; i++) samples[i] = raw[i] / 32768.0f;
    SherpaOnnxOnlineStreamAcceptWaveform(s->stream, 16000, samples.data(), count);
    while (SherpaOnnxIsOnlineStreamReady(s->recognizer, s->stream)) SherpaOnnxDecodeOnlineStream(s->recognizer, s->stream);
    std::string out;
    const SherpaOnnxOnlineRecognizerResult *r = SherpaOnnxGetOnlineStreamResult(s->recognizer, s->stream);
    if (r) {
        for (int i = 0; i < r->count; i++) {
            char start[32];
            std::snprintf(start, sizeof start, "%.2f\t", r->timestamps ? r->timestamps[i] : 0.0f);
            out += start;
            out += r->tokens_arr[i];
            out += '\n';
        }
        SherpaOnnxDestroyOnlineRecognizerResult(r);
    }
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(out.size()));
    if (bytes) env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(out.size()), reinterpret_cast<const jbyte *>(out.data()));
    return bytes;
}

extern "C" JNIEXPORT void JNICALL WK(reset)(JNIEnv *, jclass, jlong handle) {
    Session *s = reinterpret_cast<Session *>(handle);
    if (!s) return;
    // A fresh stream, not SherpaOnnxOnlineStreamReset: that keeps buffered audio, which leaked the previous utterance's last word.
    const SherpaOnnxOnlineStream *next = SherpaOnnxCreateOnlineStream(s->recognizer);
    if (!next) return;
    SherpaOnnxDestroyOnlineStream(s->stream);
    s->stream = next;
}

extern "C" JNIEXPORT void JNICALL WK(destroy)(JNIEnv *, jclass, jlong handle) {
    Session *s = reinterpret_cast<Session *>(handle);
    if (!s) return;
    SherpaOnnxDestroyOnlineStream(s->stream);
    SherpaOnnxDestroyOnlineRecognizer(s->recognizer);
    delete s;
}
