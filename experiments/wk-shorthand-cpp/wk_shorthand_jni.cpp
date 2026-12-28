// wk_shorthand_jni.cpp — thin JNI bridge over the opt-in NDJSON pipe (schema v1).
//
// Paired Kotlin declaration: bridges/jni/WkShorthandNative.kt
//   package kr.kivilab.appbot.ui; object WkShorthandNative (@JvmStatic external)
//
// The bridge only converts JNI values and buffers emitted NDJSON lines; the
// event -> row mapping lives in wk_shorthand_pipe.cpp.  Every returned string
// is pure ASCII NDJSON (one row per line, '\n' terminated).
//
// Build (Android): add this file and wk_shorthand_capi.cpp + wk_shorthand_pipe.cpp
// to the NDK CMake target and load the resulting library before calling.
// Host verification: compiled and contract-tested against tests/jni_stub/jni.h.
#include <jni.h>

#include <cstdint>
#include <string>
#include <vector>

#include "wk_shorthand_pipe.h"

namespace {

// One native session: a runner handle with the pipe attached, plus the rows
// emitted since the last takeRows()/finish().
struct JniSession {
    WkRunnerHandle* runner = nullptr;
    std::string pending;
};

void jni_sink(const char* line, size_t len, void* user) {
    JniSession* s = static_cast<JniSession*>(user);
    if (!s || !line || len == 0) return;
    s->pending.append(line, len);
}

jstring take_pending(JNIEnv* env, JniSession* s) {
    if (!env) return nullptr;
    const char* text = s ? s->pending.c_str() : "";
    jstring out = env->NewStringUTF(text);
    if (s) s->pending.clear();
    return out;
}

}  // namespace

extern "C" {

/* create(nWords: Int, echoShadow: Boolean): Long — 0 when allocation fails. */
JNIEXPORT jlong JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_create(JNIEnv* env, jclass,
                                                                           jint nWords, jboolean echoShadow) {
    (void)env;
    WkRunnerConfig rc;
    wk_config_default(&rc);
    rc.mode_baseline = 0;  /* Overlapping Per-Syllable Lattice */
    rc.n_words = nWords > 0 ? (int32_t)nWords : 2;
    rc.echo_shadow = echoShadow ? 1 : 0;
    rc.collect_events = 1;

    JniSession* s = new JniSession();
    s->runner = wk_runner_create(&rc);
    if (!s->runner) {
        delete s;
        return 0;
    }
    WkPipeConfig pc;
    wk_pipe_config_default(&pc);
    if (!wk_runner_enable_pipe(s->runner, &pc, &jni_sink, s)) {
        wk_runner_destroy(s->runner);
        delete s;
        return 0;
    }
    return reinterpret_cast<jlong>(s);
}

/* feed(handle: Long, pcm: ShortArray, offset: Int, count: Int): Int
 * Feeds 16 kHz mono int16 samples; returns the number of 10 ms hops processed. */
JNIEXPORT jint JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_feed(JNIEnv* env, jclass,
                                                                        jlong handle, jshortArray pcm,
                                                                        jint offset, jint count) {
    JniSession* s = reinterpret_cast<JniSession*>(handle);
    if (!s || !s->runner || !pcm || count <= 0 || offset < 0 || count > env->GetArrayLength(pcm) - offset) return 0;
    std::vector<jshort> buf((size_t)count);
    env->GetShortArrayRegion(pcm, offset, count, buf.data());
    const size_t hops = wk_runner_feed(s->runner, reinterpret_cast<const int16_t*>(buf.data()), (size_t)count);
    return (jint)hops;
}

/* takeRows(handle: Long): String — NDJSON rows emitted since the last take. */
JNIEXPORT jstring JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_takeRows(JNIEnv* env, jclass, jlong handle) {
    JniSession* s = reinterpret_cast<JniSession*>(handle);
    if (!s) return env ? env->NewStringUTF("") : nullptr;
    return take_pending(env, s);
}

/* finish(handle: Long): String — flush the trailing partial hop, emit the
 * terminal status "ended" row, and return every row not yet taken. */
JNIEXPORT jstring JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_finish(JNIEnv* env, jclass, jlong handle) {
    JniSession* s = reinterpret_cast<JniSession*>(handle);
    if (!s || !s->runner) return env ? env->NewStringUTF("") : nullptr;
    wk_runner_flush_partial(s->runner);
    wk_runner_finish_pipe(s->runner);
    return take_pending(env, s);
}

/* reset(handle: Long) — new stream/session; seq restarts at 0. */
JNIEXPORT void JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_reset(JNIEnv* env, jclass, jlong handle) {
    (void)env;
    JniSession* s = reinterpret_cast<JniSession*>(handle);
    if (!s || !s->runner) return;
    wk_runner_reset(s->runner, nullptr);
    s->pending.clear();
}

JNIEXPORT void JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_destroy(JNIEnv* env, jclass, jlong handle) {
    (void)env;
    JniSession* s = reinterpret_cast<JniSession*>(handle);
    if (!s) return;
    if (s->runner) wk_runner_destroy(s->runner);
    delete s;
}

JNIEXPORT jint JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_schemaVersion(JNIEnv* env, jclass) {
    (void)env;
    return (jint)wk_pipe_schema_version();
}

JNIEXPORT jstring JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_sourceId(JNIEnv* env, jclass) {
    if (!env) return nullptr;
    return env->NewStringUTF(wk_pipe_source_id());
}

}  // extern "C"
