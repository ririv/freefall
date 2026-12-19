#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>

extern bool ff_android_accepts(const uint8_t *, size_t);
extern bool ff_android_media(uint8_t, double, uint32_t, const uint8_t *, size_t, uint8_t *);

JNIEXPORT jboolean JNICALL Java_run_freefall_android_NativeCore_accepts(
    JNIEnv *env, jobject self, jbyteArray input) {
    (void) self;
    if (!input) return JNI_FALSE;
    jsize n = (*env)->GetArrayLength(env, input);
    if (n <= 0 || n > 65536) return JNI_FALSE;
    jbyte *data = (*env)->GetByteArrayElements(env, input, NULL);
    if (!data) return JNI_FALSE;
    bool ok = ff_android_accepts((const uint8_t *) data, (size_t) n);
    (*env)->ReleaseByteArrayElements(env, input, data, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL Java_run_freefall_android_NativeCore_media(
    JNIEnv *env, jobject self, jint kind, jdouble ts, jint seq, jbyteArray input) {
    (void) self;
    if (!input || kind < 1 || kind > 3 || seq < 0) return NULL;
    jsize n = (*env)->GetArrayLength(env, input);
    if (n > 16 * 1024 * 1024) return NULL;
    jbyte *data = n ? (*env)->GetByteArrayElements(env, input, NULL) : NULL;
    if (n && !data) return NULL;
    uint8_t *out = malloc((size_t) n + 13);
    bool ok = out && ff_android_media((uint8_t) kind, ts, (uint32_t) seq,
                                      (const uint8_t *) data, (size_t) n, out);
    if (data) (*env)->ReleaseByteArrayElements(env, input, data, JNI_ABORT);
    jbyteArray result = ok ? (*env)->NewByteArray(env, n + 13) : NULL;
    if (result) (*env)->SetByteArrayRegion(env, result, 0, n + 13, (const jbyte *) out);
    free(out);
    return result;
}
