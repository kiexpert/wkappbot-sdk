// tests/jni_stub/jni.h — host-only JNI surface for compiling and contract
// testing wk_shorthand_jni.cpp without the Android NDK.
//
// NOT the NDK header: on Android the real <jni.h> is used. This stub declares
// only the types and the JNIEnv calls the bridge makes, backed by plain C++
// containers, so tests/test_jni_contract.cpp can call the JNIEXPORT functions
// directly on a host build (zig/g++/clang).
//
// In this stub a jstring is a pointer to a std::string (see NewStringUTF).
#ifndef WK_HOST_JNI_STUB_H
#define WK_HOST_JNI_STUB_H

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#define JNIEXPORT
#define JNICALL

typedef uint8_t jboolean;
typedef int8_t jbyte;
typedef uint16_t jchar;
typedef int16_t jshort;
typedef int32_t jint;
typedef int64_t jlong;
typedef float jfloat;
typedef double jdouble;
typedef jint jsize;

#define JNI_TRUE 1
#define JNI_FALSE 0

struct _jobject;
typedef _jobject* jobject;
typedef jobject jclass;
typedef jobject jstring;
typedef jobject jarray;
typedef jarray jshortArray;
typedef jarray jbyteArray;
typedef jarray jlongArray;

struct JNIEnv {
    // Result of the most recent NewStringUTF (valid until the next one).
    std::string last_new_string;
    // Backing buffer for GetShortArrayRegion (set by the test before feed()).
    std::vector<jshort> array_source;

    jstring NewStringUTF(const char* utf) {
        last_new_string = utf ? utf : "";
        return reinterpret_cast<jstring>(&last_new_string);
    }
    const char* GetStringUTFChars(jstring s, jboolean* is_copy) {
        if (is_copy) *is_copy = JNI_FALSE;
        return s ? reinterpret_cast<std::string*>(s)->c_str() : nullptr;
    }
    void ReleaseStringUTFChars(jstring, const char*) {}
    jsize GetArrayLength(jarray) { return (jsize)array_source.size(); }
    void GetShortArrayRegion(jshortArray, jsize start, jsize len, jshort* buf) {
        for (jsize i = 0; i < len; ++i) {
            const size_t at = (size_t)start + (size_t)i;
            buf[i] = at < array_source.size() ? array_source[at] : (jshort)0;
        }
    }
};

#endif  // WK_HOST_JNI_STUB_H
