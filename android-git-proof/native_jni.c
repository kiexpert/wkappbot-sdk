/* Official Git JNI. The authenticated caller supplies the enrolled GitHub repository. */
#include <jni.h>
#include <stdio.h>
#include <string.h>
#include "owner_ops.h"
#include <stdlib.h>

JNIEXPORT jstring JNICALL
Java_kr_kivilab_appbot_OwnerGitWorkspace_nativeOperation(JNIEnv *env, jobject self, jint operation,
                                                        jobjectArray input)
{
    (void)self;
    if (!input || (*env)->GetArrayLength(env, input) != 8) return NULL;
    char *args[8] = {0};
    char result[48] = {0}, oid[42] = {0};
    int rc = WK_GIT_BAD_INPUT;
    for (jsize i = 0; i < 8; ++i) {
        jbyteArray bytes = (*env)->GetObjectArrayElement(env, input, i);
        if (!bytes) continue;
        jsize size = (*env)->GetArrayLength(env, bytes);
        int max_size = i >= 6 ? WK_GIT_TEXT_LIMIT : 8192;
        if (size > max_size || !(args[i] = calloc((size_t)size + 1, 1))) {
            (*env)->DeleteLocalRef(env, bytes);
            goto done;
        }
        (*env)->GetByteArrayRegion(env, bytes, 0, size, (jbyte *)args[i]);
        (*env)->DeleteLocalRef(env, bytes);
        if ((*env)->ExceptionCheck(env) || memchr(args[i], '\0', (size_t)size)) goto done;
    }
    int permitted = wk_git_is_github_remote(args[1]);
    if (permitted)
        rc = wk_git_owner_call(args[0], args[1], args[2], args[3], args[4], NULL,
                               operation, args[5], args[6], args[7], oid, sizeof(oid));
done:
    if (args[2]) {
        volatile char *secret = args[2];
        for (size_t i = 0, size = strlen(args[2]); i < size; ++i) secret[i] = 0;
    }
    for (size_t i = 0; i < 8; ++i) free(args[i]);
    if ((*env)->ExceptionCheck(env)) return NULL;
    snprintf(result, sizeof(result), "%d:%s", rc, oid);
    return (*env)->NewStringUTF(env, result);
}

/* Separate app-local archive entry point; deliberately not an OwnerGitWorkspace operation. */
#include "dictation_local_archive.h"
JNIEXPORT jstring JNICALL
Java_kr_kivilab_appbot_ui_DictationLocalGit_nativeArchiveFiles(JNIEnv *env, jobject self,
                                                             jstring path, jstring text, jstring review)
{
    (void)self;
    if (!path || !text || !review) return NULL;
    const char *dir = (*env)->GetStringUTFChars(env, path, NULL);
    const char *a = dir ? (*env)->GetStringUTFChars(env, text, NULL) : NULL;
    const char *b = a ? (*env)->GetStringUTFChars(env, review, NULL) : NULL;
    char oid[41] = {0};
    int rc = WK_DICTATION_ARCHIVE_REFUSED;
    if (dir && a && b && !(*env)->ExceptionCheck(env)) rc = wk_dictation_archive_files(dir,a,b,oid);
    if (b) (*env)->ReleaseStringUTFChars(env, review, b);
    if (a) (*env)->ReleaseStringUTFChars(env, text, a);
    if (dir) (*env)->ReleaseStringUTFChars(env, path, dir);
    if ((*env)->ExceptionCheck(env)) return NULL;
    char result[48];
    snprintf(result, sizeof(result), "%d:%s", rc, oid);
    return (*env)->NewStringUTF(env, result);
}
