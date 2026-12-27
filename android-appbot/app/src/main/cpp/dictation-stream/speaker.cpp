// Speaker embedding bridge: a plain C++ core over the sherpa-onnx 2.0.4 C API, plus thin JNI functions over it.
// The core takes mono PCM16 at 16 kHz for one finished utterance and returns one float embedding.
// Define WK_SPEAKER_NO_JNI to build the core alone (the host proof does this).
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "sherpa-onnx/c-api/c-api.h"

#if !defined(WK_SPEAKER_NO_JNI)
#include <jni.h>
#endif

namespace wk_speaker {

constexpr int32_t kSampleRate = 16000;
constexpr size_t kMaxSamples = 16000 * 60; // one minute of audio: a larger utterance is rejected, not embedded

struct Extractor {
    const SherpaOnnxSpeakerEmbeddingExtractor *ex;
    int32_t dim;
};

void Set(std::string *err, const char *msg) {
    if (err) *err = msg;
}

// Overwrite a buffer after use so the audio does not stay in memory. The volatile stores are not optimised away.
template <typename T>
void SecureZero(std::vector<T> &v) {
    volatile T *p = v.data();
    for (size_t i = 0; i < v.size(); i++) p[i] = 0;
    v.clear();
}

// RAII owners for the C handles, so every early return frees them.
struct StreamGuard {
    const SherpaOnnxOnlineStream *s;
    ~StreamGuard() {
        if (s) SherpaOnnxDestroyOnlineStream(s);
    }
};

struct FloatsGuard {
    std::vector<float> &v;
    ~FloatsGuard() { SecureZero(v); }
};

// Returns a new extractor, or nullptr with the reason in [err]. Free it with Destroy().
Extractor *Create(const char *model_path, int32_t threads, std::string *err) {
    if (!model_path || !*model_path) {
        Set(err, "model path is empty");
        return nullptr;
    }
    if (threads < 1) {
        Set(err, "threads must be at least 1");
        return nullptr;
    }
    SherpaOnnxSpeakerEmbeddingExtractorConfig config = {};
    config.model = model_path;
    config.num_threads = threads;
    config.debug = 0;
    config.provider = "cpu";
    const SherpaOnnxSpeakerEmbeddingExtractor *ex = SherpaOnnxCreateSpeakerEmbeddingExtractor(&config);
    if (!ex) {
        Set(err, "SherpaOnnxCreateSpeakerEmbeddingExtractor failed: model missing or unreadable");
        return nullptr;
    }
    int32_t dim = SherpaOnnxSpeakerEmbeddingExtractorDim(ex);
    if (dim <= 0) {
        SherpaOnnxDestroySpeakerEmbeddingExtractor(ex);
        Set(err, "extractor reports no embedding dimension");
        return nullptr;
    }
    return new Extractor{ex, dim};
}

void Destroy(Extractor *e) {
    if (!e) return;
    SherpaOnnxDestroySpeakerEmbeddingExtractor(e->ex);
    delete e;
}

// Embeds one utterance. Returns true and fills [out] with Dim() floats; false with the reason in [err].
// [pcm] is read only; the float copy made here is wiped before return.
bool Embed(const Extractor *e, const int16_t *pcm, size_t count, int32_t sample_rate,
           std::vector<float> *out, std::string *err) {
    if (!e || !e->ex) {
        Set(err, "null handle");
        return false;
    }
    if (!pcm || count == 0) {
        Set(err, "empty audio");
        return false;
    }
    if (count > kMaxSamples) {
        Set(err, "audio longer than 60 seconds");
        return false;
    }
    if (sample_rate != kSampleRate) {
        Set(err, "sample rate must be 16000");
        return false;
    }
    std::vector<float> samples(count);
    FloatsGuard wipe_samples{samples};
    for (size_t i = 0; i < count; i++) samples[i] = pcm[i] / 32768.0f;

    StreamGuard stream{SherpaOnnxSpeakerEmbeddingExtractorCreateStream(e->ex)};
    if (!stream.s) {
        Set(err, "CreateStream failed");
        return false;
    }
    SherpaOnnxOnlineStreamAcceptWaveform(stream.s, sample_rate, samples.data(), static_cast<int32_t>(count));
    SherpaOnnxOnlineStreamInputFinished(stream.s);
    if (!SherpaOnnxSpeakerEmbeddingExtractorIsReady(e->ex, stream.s)) {
        Set(err, "not enough audio for one embedding");
        return false;
    }
    const float *v = SherpaOnnxSpeakerEmbeddingExtractorComputeEmbedding(e->ex, stream.s);
    if (!v) {
        Set(err, "ComputeEmbedding returned null");
        return false;
    }
    out->assign(v, v + e->dim);
    SherpaOnnxSpeakerEmbeddingExtractorDestroyEmbedding(v);
    return true;
}

}  // namespace wk_speaker

#if !defined(WK_SPEAKER_NO_JNI)

namespace {
// The last failure reason of the calling thread, read by lastError(). One thread per handle, as in bridge.cpp.
thread_local std::string g_last_error;
}

#define WK(name) Java_kr_kivilab_appbot_ui_SpeakerEmbeddingNative_##name

extern "C" JNIEXPORT jlong JNICALL WK(create)(JNIEnv *env, jclass, jstring model, jint threads) {
    g_last_error.clear();
    const char *chars = model ? env->GetStringUTFChars(model, nullptr) : nullptr;
    if (!chars) {
        g_last_error = "model path is null";
        return 0;
    }
    std::string err;
    wk_speaker::Extractor *e = wk_speaker::Create(chars, threads, &err);
    env->ReleaseStringUTFChars(model, chars);
    if (!e) {
        g_last_error = err;
        return 0;
    }
    return reinterpret_cast<jlong>(e);
}

extern "C" JNIEXPORT jfloatArray JNICALL WK(embed)(JNIEnv *env, jclass, jlong handle, jshortArray pcm,
                                                   jint offset, jint count, jint sample_rate) {
    g_last_error.clear();
    if (!pcm || offset < 0 || count < 0 || offset > env->GetArrayLength(pcm) - count) {
        g_last_error = "audio range is outside the array";
        return nullptr;
    }
    std::vector<jshort> raw(static_cast<size_t>(count));
    env->GetShortArrayRegion(pcm, offset, count, raw.data());
    std::vector<float> out;
    std::string err;
    bool ok = wk_speaker::Embed(reinterpret_cast<const wk_speaker::Extractor *>(handle), raw.data(), raw.size(),
                                sample_rate, &out, &err);
    wk_speaker::SecureZero(raw);
    if (!ok) {
        g_last_error = err;
        return nullptr;
    }
    jfloatArray result = env->NewFloatArray(static_cast<jsize>(out.size()));
    if (result) env->SetFloatArrayRegion(result, 0, static_cast<jsize>(out.size()), out.data());
    return result;
}

extern "C" JNIEXPORT jint JNICALL WK(dim)(JNIEnv *, jclass, jlong handle) {
    const wk_speaker::Extractor *e = reinterpret_cast<const wk_speaker::Extractor *>(handle);
    return e ? e->dim : 0;
}

extern "C" JNIEXPORT void JNICALL WK(destroy)(JNIEnv *, jclass, jlong handle) {
    wk_speaker::Destroy(reinterpret_cast<wk_speaker::Extractor *>(handle));
}

extern "C" JNIEXPORT jstring JNICALL WK(lastError)(JNIEnv *env, jclass) {
    return env->NewStringUTF(g_last_error.c_str());
}

#endif  // !WK_SPEAKER_NO_JNI
