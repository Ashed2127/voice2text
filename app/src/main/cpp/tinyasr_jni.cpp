// JNI bridge between Kotlin (dev.tinyasr.app.TinyAsrNative) and the TinyASR C API.
//
// Upstream: https://github.com/dkaraush/tinyasr (Apache-2.0)
// Headers: include/tinyasr.h, include/tinylid.h
//
// Threading contract: every native entry point is called from the app's single
// "asr-worker" thread, so the globals below need no locking. tinyasr itself is
// not thread-safe per object; models may serve several sessions.

#include <jni.h>

#include <android/log.h>

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "tinyasr.h"
#include "tinylid.h"

#define TAG "TinyAsrJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

TinylidModel *g_lid = nullptr;
tinyasr_models *g_models = nullptr;
uint32_t g_threads = 0;

std::string toStdString(JNIEnv *env, jstring s) {
    if (s == nullptr) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

jstring toJString(JNIEnv *env, const char *s) {
    return s ? env->NewStringUTF(s) : env->NewStringUTF("");
}

void throwRuntime(JNIEnv *env, const std::string &msg) {
    jclass cls = env->FindClass("java/lang/RuntimeException");
    env->ThrowNew(cls, msg.c_str());
}

// Reads a whole file into memory. Returns false on failure.
bool readFile(const std::string &path, std::vector<uint8_t> &out) {
    FILE *f = fopen(path.c_str(), "rb");
    if (!f) return false;
    fseek(f, 0, SEEK_END);
    long size = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (size <= 0) {
        fclose(f);
        return false;
    }
    out.resize(static_cast<size_t>(size));
    bool ok = fread(out.data(), 1, out.size(), f) == out.size();
    fclose(f);
    return ok;
}

jstring jsonOrEmpty(JNIEnv *env, const char *json) {
    // tinyasr returns "" or a JSON array owned by the session; copy it now.
    return toJString(env, (json && *json) ? json : "");
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_dev_tinyasr_app_TinyAsrNative_nativeSetThreads(JNIEnv *, jobject, jint threads) {
    g_threads = static_cast<uint32_t>(threads > 0 ? threads : 0);
    if (g_models) tinyasr_set_threads(g_models, g_threads);
    if (g_lid) tinylid_set_threads(g_lid, g_threads);
}

// ---------------- tinylid ----------------

JNIEXPORT jint JNICALL
Java_dev_tinyasr_app_TinyAsrNative_nativeLoadLid(JNIEnv *env, jobject, jstring lidPath, jstring vadPath) {
    if (g_lid) {
        tinylid_free(g_lid);
        g_lid = nullptr;
    }
    std::vector<uint8_t> lid, vad;
    const std::string lidP = toStdString(env, lidPath);
    const std::string vadP = toStdString(env, vadPath);
    if (!readFile(lidP, lid) || !readFile(vadP, vad)) {
        LOGE("nativeLoadLid: cannot read %s or %s", lidP.c_str(), vadP.c_str());
        return -1;
    }
    g_lid = tinylid_load(lid.data(), lid.size());
    if (!g_lid) {
        LOGE("nativeLoadLid: tinylid_load failed");
        return -1;
    }
    if (tinylid_set_vad(g_lid, vad.data(), vad.size()) != 0) {
        LOGE("nativeLoadLid: tinylid_set_vad failed (not a Silero VAD?)");
        tinylid_free(g_lid);
        g_lid = nullptr;
        return -1;
    }
    if (g_threads > 0) tinylid_set_threads(g_lid, g_threads);
    return static_cast<jint>(tinylid_num_languages(g_lid));
}

JNIEXPORT void JNICALL
Java_dev_tinyasr_app_TinyAsrNative_nativeFreeLid(JNIEnv *, jobject) {
    if (g_lid) {
        tinylid_free(g_lid);
        g_lid = nullptr;
    }
}

JNIEXPORT jstring JNICALL
Java_dev_tinyasr_app_TinyAsrNative_nativeLidDetect(JNIEnv *env, jobject, jfloatArray pcm) {
    if (!g_lid) return toJString(env, "");
    jsize n = env->GetArrayLength(pcm);
    if (n <= 0) return toJString(env, "");
    jfloat *data = env->GetFloatArrayElements(pcm, nullptr);
    if (!data) return toJString(env, "");

    char lang[32] = {0};
    float prob = 0.f;
    // Candidates are exactly the languages this app can recognize.
    int32_t r = tinylid_detect(g_lid, data, static_cast<size_t>(n), "en,am",
                             lang, sizeof(lang), &prob);
    env->ReleaseFloatArrayElements(pcm, data, JNI_ABORT);

    if (r != 1 || lang[0] == '\0') return toJString(env, "");
    char buf[64];
    snprintf(buf, sizeof(buf), "%s|%.3f", lang, prob);
    return toJString(env, buf);
}

// ---------------- tinyasr models ----------------

JNIEXPORT jint JNICALL
Java_dev_tinyasr_app_TinyAsrNative_nativeLoadAsr(JNIEnv *env, jobject, jstring asrPath, jstring vadPath) {
    if (g_models) {
        tinyasr_free(g_models);
        g_models = nullptr;
    }
    const std::string asrP = toStdString(env, asrPath);
    const std::string vadP = toStdString(env, vadPath);
    char err[512] = {0};
    g_models = tinyasr_load_file(asrP.c_str(), vadP.c_str(), err, sizeof(err));
    if (!g_models) {
        LOGE("nativeLoadAsr: %s", err[0] ? err : "unknown error");
        jclass cls = env->FindClass("java/lang/RuntimeException");
        env->ThrowNew(cls, err[0] ? err : "tinyasr_load_file failed");
        return -1;
    }
    if (g_threads > 0) tinyasr_set_threads(g_models, g_threads);
    return static_cast<jint>(tinyasr_lang_count(g_models));
}

JNIEXPORT void JNICALL
Java_dev_tinyasr_app_TinyAsrNative_nativeFreeAsr(JNIEnv *, jobject) {
    if (g_models) {
        tinyasr_free(g_models);
        g_models = nullptr;
    }
}

JNIEXPORT jstring JNICALL
Java_dev_tinyasr_app_TinyAsrNative_nativeAsrLang(JNIEnv *env, jobject, jint i) {
    if (!g_models) return toJString(env, "");
    const char *lang = tinyasr_lang(g_models, static_cast<uint32_t>(i));
    return lang ? toJString(env, lang) : toJString(env, "");
}

// ---------------- sessions ----------------

JNIEXPORT jlong JNICALL
Java_dev_tinyasr_app_TinyAsrNative_nativeSessionNew(JNIEnv *env, jobject, jstring lang,
                                                    jint beam, jboolean lowCpu) {
    if (!g_models) {
        jclass cls = env->FindClass("java/lang/RuntimeException");
        env->ThrowNew(cls, "no ASR model loaded");
        return 0;
    }
    const std::string l = toStdString(env, lang);
    char err[512] = {0};
    tinyasr_session *s = tinyasr_session_new(
        g_models, l.c_str(), nullptr, static_cast<uint32_t>(beam),
        lowCpu ? 1 : 0, err, sizeof(err));
    if (!s) {
        LOGE("nativeSessionNew(%s): %s", l.c_str(), err[0] ? err : "unknown error");
        jclass cls = env->FindClass("java/lang/RuntimeException");
        env->ThrowNew(cls, err[0] ? err : "tinyasr_session_new failed");
        return 0;
    }
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT jstring JNICALL
Java_dev_tinyasr_app_TinyAsrNative_nativeSessionPush(JNIEnv *env, jobject, jlong session,
                                                     jshortArray pcm, jint n) {
    auto *s = reinterpret_cast<tinyasr_session *>(session);
    if (!s || n <= 0) return toJString(env, "");
    jsize len = env->GetArrayLength(pcm);
    if (n > len) n = len;
    jshort *raw = env->GetShortArrayElements(pcm, nullptr);
    if (!raw) return toJString(env, "");

    // PCM16 -> float [-1, 1]; one JNI boundary crossing per ~128 ms chunk.
    std::vector<float> floats(static_cast<size_t>(n));
    for (int i = 0; i < n; i++) floats[i] = raw[i] / 32768.0f;
    env->ReleaseShortArrayElements(pcm, raw, JNI_ABORT);

    const char *json = tinyasr_session_push(s, floats.data(), floats.size());
    return jsonOrEmpty(env, json);
}

JNIEXPORT jstring JNICALL
Java_dev_tinyasr_app_TinyAsrNative_nativeSessionFinish(JNIEnv *env, jobject, jlong session) {
    auto *s = reinterpret_cast<tinyasr_session *>(session);
    if (!s) return toJString(env, "");
    const char *json = tinyasr_session_finish(s);
    return jsonOrEmpty(env, json);
}

JNIEXPORT void JNICALL
Java_dev_tinyasr_app_TinyAsrNative_nativeSessionFree(JNIEnv *, jobject, jlong session) {
    auto *s = reinterpret_cast<tinyasr_session *>(session);
    if (s) tinyasr_session_free(s);
}

} // extern "C"
