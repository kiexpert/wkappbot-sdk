// Capture-only numeric JNI bridge; no NDJSON, text, callbacks or retained JNI refs.
#include "wk_shorthand_capi.h"
#include <jni.h>
#include <algorithm>
#include <limits>

namespace {
using Runner = WkRunnerHandle;
Runner* handle(jlong value) { return reinterpret_cast<Runner*>(value); }
jlong saturated(uint64_t v) {
    return static_cast<jlong>(v > static_cast<uint64_t>(std::numeric_limits<jlong>::max())
        ? std::numeric_limits<jlong>::max() : v);
}
void wipe(jshort (&v)[320]) {
    volatile jshort* p = v;
    for (size_t i = 0; i < 320; ++i) p[i] = 0;
}
}
extern "C" {
JNIEXPORT jlong JNICALL Java_kr_kivilab_appbot_ui_WkHushCaptureTracker_00024Native_create(JNIEnv*, jclass) {
    try {
        if (wk_shorthand_abi_version() != 4) return 0;
        WkRunnerConfig cfg{};
        wk_config_default(&cfg);
        cfg.collect_events = 0;
        cfg.n_words = 5;
        cfg.max_tracks = 1024;
        cfg.max_echo_tracks = 1024;
        cfg.echo_shadow = 1;
        cfg.tempo_adapt = 1;
        auto* runner = wk_runner_create(&cfg);
        if (runner) wk_runner_set_resonance_enabled(runner, 1);
        return reinterpret_cast<jlong>(runner);
    } catch (...) { return 0; }
}
JNIEXPORT jboolean JNICALL Java_kr_kivilab_appbot_ui_WkHushCaptureTracker_00024Native_feed(
    JNIEnv* env, jclass, jlong id, jshortArray pcm, jint count, jlongArray out) {
    if (!id || !pcm || !out || count <= 0 || count > 320 ||
        env->GetArrayLength(pcm) < count || env->GetArrayLength(out) != 6) return JNI_FALSE;
    static_assert(sizeof(jshort) == sizeof(int16_t));
    jshort buf[320]{};
    env->GetShortArrayRegion(pcm, 0, count, buf);
    if (env->ExceptionCheck()) { wipe(buf); return JNI_FALSE; }
    try {
        wk_runner_feed(handle(id), reinterpret_cast<int16_t*>(buf), static_cast<size_t>(count));
        wipe(buf);
        WkResonanceStats acoustic{};
        WkRunnerStats lattice{};
        wk_runner_get_resonance_stats(handle(id), &acoustic);
        wk_runner_get_stats(handle(id), &lattice);
        const jlong values[6]{acoustic.active, acoustic.peak, saturated(acoustic.spawned), lattice.accepted,
            saturated(acoustic.expired), saturated(acoustic.cap_evictions)};
        env->SetLongArrayRegion(out, 0, 6, values);
        return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
    } catch (...) { wipe(buf); return JNI_FALSE; }
}
// A feed accepts at most two 10 ms hops; export only the newest two
// actual candidate metadata records, never a synthesized rank token.
JNIEXPORT jint JNICALL Java_kr_kivilab_appbot_ui_WkHushCaptureTracker_00024Native_candidates(
    JNIEnv* env, jclass, jlong id, jlongArray out) {
    if (!id || !out || env->GetArrayLength(out) != 10) return -1;
    try {
        WkResonanceStats stats{};
        wk_runner_get_resonance_stats(handle(id), &stats);
        const auto n = std::min<size_t>(stats.active, 2);
        jlong values[10]{};
        for (size_t i = 0; i < n; ++i) {
            WkResonanceCandidate c{};
            if (!wk_runner_get_resonance_candidate(handle(id), stats.active - n + i, &c)) return -1;
            values[i*5] = c.id; values[i*5+1] = c.born_ms; values[i*5+2] = c.last_support_ms;
            values[i*5+3] = c.evidence; values[i*5+4] = c.cross_support;
        }
        env->SetLongArrayRegion(out, 0, n*5, values);
        return env->ExceptionCheck() ? -1 : static_cast<jint>(n);
    } catch (...) { return -1; }
}
JNIEXPORT jboolean JNICALL Java_kr_kivilab_appbot_ui_WkHushCaptureTracker_00024Native_reset(JNIEnv*, jclass, jlong id) {
    if (!id) return JNI_FALSE;
    try { wk_runner_reset(handle(id), nullptr); return JNI_TRUE; }
    catch (...) { return JNI_FALSE; }
}
JNIEXPORT void JNICALL Java_kr_kivilab_appbot_ui_WkHushCaptureTracker_00024Native_destroy(JNIEnv*, jclass, jlong id) {
    if (id) {
        try { wk_runner_reset(handle(id), nullptr); } catch (...) {}
        wk_runner_destroy(handle(id));
    }
}
}
