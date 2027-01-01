#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <jni.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string>
#include <vector>
#include <android/log.h>

#include "tinyasr.h"
#include "tinylid.h"

#define LOG_TAG "TinyASR_JNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

static int pin_to_big_cores(void) {
    int cap[CPU_SETSIZE];
    int n = 0, max_cap = 0, big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == nullptr) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max_cap) max_cap = cap[n];
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (max_cap > 0 && cap[i] * 10 >= max_cap * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big > 0) {
        sched_setaffinity(0, sizeof(set), &set);
    }
    return big;
}

static void throwIllegalState(JNIEnv *env, const char *msg) {
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls != nullptr) {
        env->ThrowNew(cls, msg ? msg : "TinyASR native error");
    }
}

extern "C" {

JNIEXPORT jint JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeVersion(JNIEnv *, jobject) {
    return static_cast<jint>(tinyasr_version());
}

JNIEXPORT jint JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativePinBigCores(JNIEnv *, jobject) {
    return static_cast<jint>(pin_to_big_cores());
}

JNIEXPORT jlong JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeLoadModels(
        JNIEnv *env, jobject, jstring jAsrPath, jstring jVadPath, jstring jParaPath) {
    if (jAsrPath == nullptr || jVadPath == nullptr) {
        throwIllegalState(env, "ASR and VAD paths are required");
        return 0;
    }
    const char *asrPath = env->GetStringUTFChars(jAsrPath, nullptr);
    const char *vadPath = env->GetStringUTFChars(jVadPath, nullptr);
    const char *paraPath = jParaPath ? env->GetStringUTFChars(jParaPath, nullptr) : nullptr;

    char err[512] = {0};
    tinyasr_models *m = tinyasr_load_file(asrPath, vadPath, err, sizeof(err));

    env->ReleaseStringUTFChars(jAsrPath, asrPath);
    env->ReleaseStringUTFChars(jVadPath, vadPath);

    if (m == nullptr) {
        if (paraPath) env->ReleaseStringUTFChars(jParaPath, paraPath);
        LOGE("tinyasr_load_file failed: %s", err);
        throwIllegalState(env, err[0] ? err : "Failed to load TinyASR model");
        return 0;
    }

    if (paraPath != nullptr && paraPath[0] != '\0') {
        char paraErr[512] = {0};
        if (tinyasr_set_para_file(m, paraPath, paraErr, sizeof(paraErr)) == 0) {
            LOGE("tinyasr_set_para_file warning: %s", paraErr);
        }
    }
    if (paraPath) env->ReleaseStringUTFChars(jParaPath, paraPath);

    int big = pin_to_big_cores();
    uint32_t threads = (big > 0 && big <= 4) ? static_cast<uint32_t>(big) : 2u;
    tinyasr_set_threads(m, threads);
    LOGI("Loaded TinyASR models (threads=%u, big_cores=%d)", threads, big);

    return reinterpret_cast<jlong>(m);
}

JNIEXPORT void JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeFreeModels(JNIEnv *, jobject, jlong ptr) {
    if (ptr != 0) {
        tinyasr_free(reinterpret_cast<tinyasr_models *>(ptr));
    }
}

JNIEXPORT jobjectArray JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeGetLanguages(JNIEnv *env, jobject, jlong ptr) {
    auto *m = reinterpret_cast<tinyasr_models *>(ptr);
    uint32_t count = m ? tinyasr_lang_count(m) : 0;
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(count), strCls, nullptr);
    for (uint32_t i = 0; i < count; i++) {
        const char *lang = tinyasr_lang(m, i);
        jstring jLang = env->NewStringUTF(lang ? lang : "");
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), jLang);
        env->DeleteLocalRef(jLang);
    }
    return arr;
}

JNIEXPORT jint JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeChunkMs(JNIEnv *, jobject, jlong ptr) {
    auto *m = reinterpret_cast<tinyasr_models *>(ptr);
    return static_cast<jint>(tinyasr_chunk_ms(m));
}

JNIEXPORT jlong JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeSessionNew(
        JNIEnv *env, jobject, jlong modelsPtr, jstring jLang, jint beam, jboolean lowCpu) {
    auto *m = reinterpret_cast<tinyasr_models *>(modelsPtr);
    if (m == nullptr || jLang == nullptr) {
        throwIllegalState(env, "Models or language is null");
        return 0;
    }
    const char *lang = env->GetStringUTFChars(jLang, nullptr);
    char err[512] = {0};
    tinyasr_session *s = tinyasr_session_new(
        m, lang, nullptr, static_cast<uint32_t>(beam), lowCpu ? 1 : 0, err, sizeof(err));
    env->ReleaseStringUTFChars(jLang, lang);

    if (s == nullptr) {
        LOGE("tinyasr_session_new failed: %s", err);
        throwIllegalState(env, err[0] ? err : "Failed to start TinyASR session");
        return 0;
    }
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT void JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeSessionSetContext(
        JNIEnv *env, jobject, jlong sessionPtr, jstring jTitle, jstring jDesc, jstring jCaption, jfloat score) {
    auto *s = reinterpret_cast<tinyasr_session *>(sessionPtr);
    if (s == nullptr) return;
    const char *title = jTitle ? env->GetStringUTFChars(jTitle, nullptr) : nullptr;
    const char *desc = jDesc ? env->GetStringUTFChars(jDesc, nullptr) : nullptr;
    const char *caption = jCaption ? env->GetStringUTFChars(jCaption, nullptr) : nullptr;

    tinyasr_session_set_context(s, title, desc, caption, score);

    if (title) env->ReleaseStringUTFChars(jTitle, title);
    if (desc) env->ReleaseStringUTFChars(jDesc, desc);
    if (caption) env->ReleaseStringUTFChars(jCaption, caption);
}

JNIEXPORT jstring JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeSessionPush(
        JNIEnv *env, jobject, jlong sessionPtr, jfloatArray jPcm, jint length) {
    auto *s = reinterpret_cast<tinyasr_session *>(sessionPtr);
    if (s == nullptr || jPcm == nullptr || length <= 0) return nullptr;

    jfloat *pcm = env->GetFloatArrayElements(jPcm, nullptr);
    const char *json = tinyasr_session_push(s, pcm, static_cast<size_t>(length));
    env->ReleaseFloatArrayElements(jPcm, pcm, JNI_ABORT);

    return json ? env->NewStringUTF(json) : nullptr;
}

JNIEXPORT jstring JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeSessionFinish(JNIEnv *env, jobject, jlong sessionPtr) {
    auto *s = reinterpret_cast<tinyasr_session *>(sessionPtr);
    if (s == nullptr) return nullptr;
    const char *json = tinyasr_session_finish(s);
    return json ? env->NewStringUTF(json) : nullptr;
}

JNIEXPORT void JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeSessionFree(JNIEnv *, jobject, jlong sessionPtr) {
    if (sessionPtr != 0) {
        tinyasr_session_free(reinterpret_cast<tinyasr_session *>(sessionPtr));
    }
}

JNIEXPORT jlong JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeFileNew(
        JNIEnv *env, jobject, jlong modelsPtr, jstring jLang, jint beam) {
    auto *m = reinterpret_cast<tinyasr_models *>(modelsPtr);
    if (m == nullptr || jLang == nullptr) {
        throwIllegalState(env, "Models or language is null");
        return 0;
    }
    const char *lang = env->GetStringUTFChars(jLang, nullptr);
    char err[512] = {0};
    tinyasr_file *f = tinyasr_file_new(m, lang, static_cast<uint32_t>(beam), err, sizeof(err));
    env->ReleaseStringUTFChars(jLang, lang);
    if (f == nullptr) {
        throwIllegalState(env, err[0] ? err : "Failed to start file transcription");
        return 0;
    }
    return reinterpret_cast<jlong>(f);
}

JNIEXPORT void JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeFilePush(
        JNIEnv *env, jobject, jlong filePtr, jfloatArray jPcm, jint length) {
    auto *f = reinterpret_cast<tinyasr_file *>(filePtr);
    if (f == nullptr || jPcm == nullptr || length <= 0) return;
    jfloat *pcm = env->GetFloatArrayElements(jPcm, nullptr);
    tinyasr_file_push(f, pcm, static_cast<size_t>(length));
    env->ReleaseFloatArrayElements(jPcm, pcm, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeFileFinish(JNIEnv *, jobject, jlong filePtr) {
    auto *f = reinterpret_cast<tinyasr_file *>(filePtr);
    if (f != nullptr) tinyasr_file_finish(f);
}

JNIEXPORT jstring JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeFileNext(JNIEnv *env, jobject, jlong filePtr) {
    auto *f = reinterpret_cast<tinyasr_file *>(filePtr);
    if (f == nullptr) return nullptr;
    const char *json = tinyasr_file_next(f);
    return json ? env->NewStringUTF(json) : nullptr;
}

JNIEXPORT jfloat JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeFileProgress(JNIEnv *, jobject, jlong filePtr) {
    auto *f = reinterpret_cast<tinyasr_file *>(filePtr);
    return tinyasr_file_progress(f);
}

JNIEXPORT void JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeFileFree(JNIEnv *, jobject, jlong filePtr) {
    if (filePtr != 0) {
        tinyasr_file_free(reinterpret_cast<tinyasr_file *>(filePtr));
    }
}

JNIEXPORT jlong JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeLidLoad(
        JNIEnv *env, jobject, jbyteArray jModelBytes, jbyteArray jVadBytes) {
    if (jModelBytes == nullptr) return 0;
    jsize len = env->GetArrayLength(jModelBytes);
    jbyte *bytes = env->GetByteArrayElements(jModelBytes, nullptr);
    TinylidModel *lid = tinylid_load(reinterpret_cast<const uint8_t *>(bytes), static_cast<size_t>(len));
    env->ReleaseByteArrayElements(jModelBytes, bytes, JNI_ABORT);

    if (lid != nullptr && jVadBytes != nullptr) {
        jsize vLen = env->GetArrayLength(jVadBytes);
        jbyte *vBytes = env->GetByteArrayElements(jVadBytes, nullptr);
        tinylid_set_vad(lid, reinterpret_cast<const uint8_t *>(vBytes), static_cast<size_t>(vLen));
        env->ReleaseByteArrayElements(jVadBytes, vBytes, JNI_ABORT);
    }
    return reinterpret_cast<jlong>(lid);
}

JNIEXPORT jstring JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeLidDetect(
        JNIEnv *env, jobject, jlong lidPtr, jfloatArray jPcm, jint length, jstring jCandidates) {
    auto *lid = reinterpret_cast<TinylidModel *>(lidPtr);
    if (lid == nullptr || jPcm == nullptr || length <= 0) return nullptr;

    const char *candidates = jCandidates ? env->GetStringUTFChars(jCandidates, nullptr) : nullptr;
    jfloat *pcm = env->GetFloatArrayElements(jPcm, nullptr);

    char out[64] = {0};
    float prob = 0.0f;
    int32_t res = tinylid_detect(lid, pcm, static_cast<size_t>(length), candidates, out, sizeof(out), &prob);

    env->ReleaseFloatArrayElements(jPcm, pcm, JNI_ABORT);
    if (candidates) env->ReleaseStringUTFChars(jCandidates, candidates);

    if (res == 1 && out[0] != '\0') {
        return env->NewStringUTF(out);
    }
    return nullptr;
}

JNIEXPORT void JNICALL
Java_com_tinyasr_flow_asr_TinyAsrNative_nativeLidFree(JNIEnv *, jobject, jlong lidPtr) {
    if (lidPtr != 0) {
        tinylid_free(reinterpret_cast<TinylidModel *>(lidPtr));
    }
}

} // extern "C"
