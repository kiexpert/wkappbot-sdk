// JNI for DictationStreamNative: a thin, single-threaded wrapper over the sherpa-onnx online (streaming) C API.
#include <jni.h>
#include <cstdio>
#include <string>
#include <vector>
#include "sherpa-onnx/c-api/c-api.h"

namespace {
// The model reads audio in chunks with look-ahead: a short clip needs silence around it or its last chunk is never decoded.
constexpr int kLead = 8000;  // 500 ms of zeros ahead of every utterance
constexpr int kTail = 10240; // 640 ms of zeros behind it, then end of input

struct Session {
    const SherpaOnnxOnlineRecognizer *recognizer;
    const SherpaOnnxOnlineStream *stream;
};

// True when [s] ends inside a UTF-8 character: the model can spell one Korean letter across two tokens.
bool Unfinished(const std::string &s) {
    size_t i = s.size();
    for (int back = 0; back < 4 && i > 0; back++) {
        unsigned char c = static_cast<unsigned char>(s[--i]);
        if ((c & 0xC0) == 0x80) continue;
        size_t need = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : c >= 0xC0 ? 2 : 1;
        return s.size() - i < need;
    }
    return false;
}

void Silence(const SherpaOnnxOnlineStream *stream, int count) {
    std::vector<float> zeros(count, 0.0f);
    SherpaOnnxOnlineStreamAcceptWaveform(stream, 16000, zeros.data(), count);
}

const SherpaOnnxOnlineStream *Open(const SherpaOnnxOnlineRecognizer *recognizer) {
    const SherpaOnnxOnlineStream *stream = SherpaOnnxCreateOnlineStream(recognizer);
    if (stream) Silence(stream, kLead);
    return stream;
}

// Decodes what is ready and returns "startSeconds\ttoken\n" lines, times counted from the first real sample.
jbyteArray Tokens(JNIEnv *env, Session *s) {
    while (SherpaOnnxIsOnlineStreamReady(s->recognizer, s->stream)) SherpaOnnxDecodeOnlineStream(s->recognizer, s->stream);
    std::string out;
    const SherpaOnnxOnlineRecognizerResult *r = SherpaOnnxGetOnlineStreamResult(s->recognizer, s->stream);
    if (r) {
        std::string piece;
        float at = 0.0f;
        for (int i = 0; i < r->count; i++) {
            if (piece.empty()) at = r->timestamps ? r->timestamps[i] - kLead / 16000.0f : 0.0f;
            piece += r->tokens_arr[i];
            if (Unfinished(piece)) continue; // the rest of the letter comes in the next token; a cut-off tail is not shown
            char start[32];
            std::snprintf(start, sizeof start, "%.2f\t", at > 0.0f ? at : 0.0f);
            out += start;
            out += piece;
            out += '\n';
            piece.clear();
        }
        SherpaOnnxDestroyOnlineRecognizerResult(r);
    }
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(out.size()));
    if (bytes) env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(out.size()), reinterpret_cast<const jbyte *>(out.data()));
    return bytes;
}

struct Utf {
    JNIEnv *env; jstring text; const char *chars;
    Utf(JNIEnv *e, jstring s) : env(e), text(s), chars(s ? e->GetStringUTFChars(s, nullptr) : nullptr) {}
    ~Utf() { if (chars) env->ReleaseStringUTFChars(text, chars); }
};
}

#define WK(name) Java_kr_kivilab_appbot_ui_DictationStreamNative_##name

extern "C" JNIEXPORT jlong JNICALL WK(create)(JNIEnv *env, jclass, jstring encoder, jstring decoder,
                                              jstring joiner, jstring tokens, jint threads,
                                              jfloat blankPenalty) {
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
    config.blank_penalty = blankPenalty;
    const SherpaOnnxOnlineRecognizer *recognizer = SherpaOnnxCreateOnlineRecognizer(&config);
    if (!recognizer) return 0;
    const SherpaOnnxOnlineStream *stream = Open(recognizer);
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
    return Tokens(env, s);
}

// End of the utterance: pad the tail so the last chunk is decoded. The stream takes no more audio until reset.
extern "C" JNIEXPORT jbyteArray JNICALL WK(finish)(JNIEnv *env, jclass, jlong handle) {
    Session *s = reinterpret_cast<Session *>(handle);
    if (!s) return nullptr;
    Silence(s->stream, kTail);
    SherpaOnnxOnlineStreamInputFinished(s->stream);
    return Tokens(env, s);
}

extern "C" JNIEXPORT void JNICALL WK(reset)(JNIEnv *, jclass, jlong handle) {
    Session *s = reinterpret_cast<Session *>(handle);
    if (!s) return;
    // A fresh stream, not SherpaOnnxOnlineStreamReset: that keeps buffered audio, which leaked the previous utterance's last word.
    const SherpaOnnxOnlineStream *next = Open(s->recognizer);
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
