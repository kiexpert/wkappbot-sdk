// tests/test_jni_contract.cpp — host contract test of the JNI bridge.
//
// Compiled against tests/jni_stub/jni.h (no Android NDK needed) and linked with
// wk_shorthand_capi.cpp + wk_shorthand_pipe.cpp + wk_shorthand_jni.cpp.
// It calls the exact JNIEXPORT entry points the Android library exposes:
//
//   Java_kr_kivilab_appbot_ui_WkShorthandNative_{create,feed,takeRows,finish,reset,destroy,schemaVersion,sourceId}
//
//   wk_jni_contract_test --raw <file.raw> [--expect-rows <n>]
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "jni_stub/jni.h"

extern "C" {
JNIEXPORT jlong JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_create(JNIEnv*, jclass, jint, jboolean);
JNIEXPORT jint JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_feed(JNIEnv*, jclass, jlong, jshortArray, jint, jint);
JNIEXPORT jstring JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_takeRows(JNIEnv*, jclass, jlong);
JNIEXPORT jstring JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_finish(JNIEnv*, jclass, jlong);
JNIEXPORT void JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_reset(JNIEnv*, jclass, jlong);
JNIEXPORT void JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_destroy(JNIEnv*, jclass, jlong);
JNIEXPORT jint JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_schemaVersion(JNIEnv*, jclass);
JNIEXPORT jstring JNICALL Java_kr_kivilab_appbot_ui_WkShorthandNative_sourceId(JNIEnv*, jclass);
}

namespace {

int g_checks = 0;
int g_failed = 0;

void check(bool ok, const char* what) {
    ++g_checks;
    if (!ok) {
        ++g_failed;
        std::printf("  FAIL: %s\n", what);
    }
}

std::string jstr(JNIEnv& env, jstring s) {
    const char* p = env.GetStringUTFChars(s, nullptr);
    return p ? std::string(p) : std::string();
}

bool load_raw(const std::string& path, std::vector<jshort>& out) {
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) return false;
    out.clear();
    int16_t buf[4096];
    size_t n;
    while ((n = std::fread(buf, sizeof(int16_t), 4096, f)) > 0) out.insert(out.end(), buf, buf + n);
    std::fclose(f);
    return !out.empty();
}

std::vector<std::string> split_lines(const std::string& text) {
    std::vector<std::string> out;
    size_t start = 0;
    while (start < text.size()) {
        const size_t nl = text.find('\n', start);
        if (nl == std::string::npos) break;
        out.push_back(text.substr(start, nl - start + 1));
        start = nl + 1;
    }
    return out;
}

bool has_field(const std::string& line, const char* key, const char* value) {
    const std::string pat = std::string("\"") + key + "\":\"" + value + "\"";
    return line.find(pat) != std::string::npos;
}

}  // namespace

int main(int argc, char** argv) {
    std::string raw_path;
    int expect_rows = -1;
    for (int i = 1; i < argc; ++i) {
        if (std::strcmp(argv[i], "--raw") == 0 && i + 1 < argc) raw_path = argv[++i];
        else if (std::strcmp(argv[i], "--expect-rows") == 0 && i + 1 < argc) expect_rows = std::atoi(argv[++i]);
    }
    if (raw_path.empty()) {
        std::printf("usage: wk_jni_contract_test --raw <file.raw> [--expect-rows <n>]\n");
        return 2;
    }
    std::vector<jshort> pcm;
    if (!load_raw(raw_path, pcm)) {
        std::printf("wk_jni_contract_test: cannot read %s\n", raw_path.c_str());
        return 2;
    }

    JNIEnv env;
    env.array_source = pcm;
    jshortArray fake_array = reinterpret_cast<jshortArray>(&env);  // the host stub reads env.array_source

    check(Java_kr_kivilab_appbot_ui_WkShorthandNative_schemaVersion(&env, nullptr) == 1, "schemaVersion == 1");
    {
        jstring sid = Java_kr_kivilab_appbot_ui_WkShorthandNative_sourceId(&env, nullptr);
        check(jstr(env, sid) == "wk-shorthand", "sourceId == wk-shorthand");
    }

    const jlong h = Java_kr_kivilab_appbot_ui_WkShorthandNative_create(&env, nullptr, 5, JNI_TRUE);
    check(h != 0, "create returns a handle");

    // Feed the whole 16 kHz stream in 4096-sample chunks; take rows mid-stream.
    std::string stream;
    int hops = 0;
    for (jsize off = 0; off < (jsize)pcm.size(); off += 4096) {
        const jsize n = ((jsize)pcm.size() - off < 4096) ? ((jsize)pcm.size() - off) : 4096;
        hops += Java_kr_kivilab_appbot_ui_WkShorthandNative_feed(&env, nullptr, h, fake_array, off, n);
        if (off == 0) {
            jstring mid = Java_kr_kivilab_appbot_ui_WkShorthandNative_takeRows(&env, nullptr, h);
            const std::string mid_s = jstr(env, mid);
            stream += mid_s;
        }
    }
    check(hops == (int)(pcm.size() / 160), "feed processed every 10 ms hop");
    check(Java_kr_kivilab_appbot_ui_WkShorthandNative_feed(&env, nullptr, h, nullptr, 0, 0) == 0,
          "feed with count 0 is a no-op");

    {
        jstring tail = Java_kr_kivilab_appbot_ui_WkShorthandNative_finish(&env, nullptr, h);
        stream += jstr(env, tail);
    }
    // Taking again returns nothing: rows are handed over once.
    {
        jstring again = Java_kr_kivilab_appbot_ui_WkShorthandNative_takeRows(&env, nullptr, h);
        check(jstr(env, again).empty(), "takeRows is drain-once");
    }

    const std::vector<std::string> rows = split_lines(stream);
    std::printf("wk_jni_contract_test: file=%s rows=%zu hops=%d\n", raw_path.c_str(), rows.size(), hops);
    check(!rows.empty(), "rows emitted");
    if (expect_rows >= 0) check((int)rows.size() == expect_rows, "expected row count");

    // Row contract spot checks on the real JNI output.
    for (size_t i = 0; i < rows.size(); ++i) {
        const std::string& r = rows[i];
        if (r.rfind("{\"seq\":" + std::to_string(i) + ",", 0) != 0) check(false, "seq starts at 0 and is +1");
        if (!has_field(r, "source", "wk-shorthand")) check(false, "source field");
        if (r.find("\"echo_suppressed\":") == std::string::npos) check(false, "echo_suppressed field");
        if (r.find("\"tempo_delta\":") == std::string::npos) check(false, "tempo_delta field");
        if (r.find("\"track_id\":") == std::string::npos) check(false, "track_id field");
    }
    check(!rows.empty() && rows.back().find("\"status\":\"ended\"") != std::string::npos, "last row status ended");
    check(rows.size() >= 2 && rows[0].find("\"kind\":\"syllable\"") != std::string::npos, "first row is a syllable");
    for (const std::string& r : rows) {
        if (r.find('/') != std::string::npos || r.find('@') != std::string::npos) check(false, "no path/address text");
    }

    // Reset starts a fresh stream on the same handle (seq restarts at 0).
    Java_kr_kivilab_appbot_ui_WkShorthandNative_reset(&env, nullptr, h);
    stream.clear();
    for (jsize off = 0; off < (jsize)pcm.size(); off += 4096) {
        const jsize n = ((jsize)pcm.size() - off < 4096) ? ((jsize)pcm.size() - off) : 4096;
        Java_kr_kivilab_appbot_ui_WkShorthandNative_feed(&env, nullptr, h, fake_array, off, n);
    }
    {
        jstring tail = Java_kr_kivilab_appbot_ui_WkShorthandNative_finish(&env, nullptr, h);
        stream += jstr(env, tail);
    }
    const std::vector<std::string> rows2 = split_lines(stream);
    check(rows2.size() == rows.size(), "reset replays the same row count");
    check(!rows2.empty() && rows2[0].rfind("{\"seq\":0,", 0) == 0, "seq restarts at 0 after reset");
    check(rows2 == rows, "reset reproduces identical rows");

    Java_kr_kivilab_appbot_ui_WkShorthandNative_destroy(&env, nullptr, h);
    check(Java_kr_kivilab_appbot_ui_WkShorthandNative_feed(&env, nullptr, 0, fake_array, 0, 1) == 0, "null handle is safe");

    std::printf("wk_jni_contract_test: checks=%d failed=%d -> %s\n", g_checks, g_failed, g_failed == 0 ? "PASS" : "FAIL");
    return g_failed == 0 ? 0 : 1;
}
