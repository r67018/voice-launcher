#include <jni.h>
#include <android/log.h>
#include <fcntl.h>
#include <sched.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <unistd.h>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
#include "transcribe.h"

extern "C" {
TRANSCRIBE_API int transcribe_cohere_v2_set_candidates(struct transcribe_session * session,
                                                       const char * const *        candidates,
                                                       int                         n_candidates);
TRANSCRIBE_API float transcribe_cohere_v2_last_avg_logp(const struct transcribe_session * session);
TRANSCRIBE_API float transcribe_cohere_v2_last_beam_margin(const struct transcribe_session * session);
TRANSCRIBE_API int transcribe_cohere_v2_last_nbest_count(const struct transcribe_session * session);
TRANSCRIBE_API const char * transcribe_cohere_v2_last_nbest_text(const struct transcribe_session * session, int index);
TRANSCRIBE_API float transcribe_cohere_v2_last_nbest_avg_logp(const struct transcribe_session * session, int index);
TRANSCRIBE_API int transcribe_sensevoice_set_candidates(struct transcribe_session * session,
                                                        const char * const *        candidates,
                                                        int                         n_candidates);
TRANSCRIBE_API float transcribe_sensevoice_last_avg_logp(const struct transcribe_session * session);
}

static bool is_sensevoice(const struct transcribe_session * session) {
    if (!session) return false;
    const struct transcribe_model * model = transcribe_get_model(session);
    const char * arch = model ? transcribe_model_arch_string(model) : nullptr;
    return arch && std::strcmp(arch, "sensevoice") == 0;
}

#define LOG_TAG "TranscribeJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static void android_log_cb(transcribe_log_level level, const char * msg, void * /*userdata*/) {
    if (!msg) return;
    int prio = ANDROID_LOG_INFO;
    if (level == TRANSCRIBE_LOG_LEVEL_WARN) prio = ANDROID_LOG_WARN;
    else if (level == TRANSCRIBE_LOG_LEVEL_ERROR) prio = ANDROID_LOG_ERROR;
    else if (level == TRANSCRIBE_LOG_LEVEL_DEBUG) prio = ANDROID_LOG_DEBUG;
    __android_log_print(prio, LOG_TAG, "%s", msg);
}

static bool g_log_installed = false;

static void pin_to_perf_cores() {
    long ncpu = sysconf(_SC_NPROCESSORS_CONF);
    if (ncpu <= 2 || ncpu > CPU_SETSIZE) return;
    std::vector<long> max_freqs(static_cast<size_t>(ncpu), 0);
    long min_freq = -1;
    long max_freq = -1;
    for (long i = 0; i < ncpu; ++i) {
        char path[128];
        std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%ld/cpufreq/cpuinfo_max_freq", i);
        FILE * f = std::fopen(path, "r");
        if (!f) continue;
        long freq = 0;
        if (std::fscanf(f, "%ld", &freq) == 1 && freq > 0) {
            max_freqs[static_cast<size_t>(i)] = freq;
            if (min_freq < 0 || freq < min_freq) min_freq = freq;
            if (freq > max_freq) max_freq = freq;
        }
        std::fclose(f);
    }
    if (min_freq <= 0 || max_freq <= min_freq) return;
    cpu_set_t current;
    CPU_ZERO(&current);
    const bool has_current = (sched_getaffinity(0, sizeof(current), &current) == 0);
    cpu_set_t mask;
    CPU_ZERO(&mask);
    int perf_count = 0;
    for (long i = 0; i < ncpu; ++i) {
        if (max_freqs[static_cast<size_t>(i)] > min_freq &&
            (!has_current || CPU_ISSET(static_cast<int>(i), &current))) {
            CPU_SET(static_cast<int>(i), &mask);
            ++perf_count;
        }
    }
    if (perf_count >= 2) {
        sched_setaffinity(0, sizeof(mask), &mask);
    }
    setpriority(PRIO_PROCESS, 0, -8);
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_dev_voicelauncher_TranscribeEngine_nativeOpen(
        JNIEnv * env,
        jobject /*thiz*/,
        jstring jModelPath,
        jint nThreads,
        jstring jNativeLibDir) {
    if (!g_log_installed) {
        transcribe_log_set(android_log_cb, nullptr);
        g_log_installed = true;
    }
    pin_to_perf_cores();

    if (jNativeLibDir != nullptr) {
        const char * libDir = env->GetStringUTFChars(jNativeLibDir, nullptr);
        if (libDir != nullptr) {
            transcribe_status bSt = transcribe_init_backends(libDir);
            LOGI("transcribe_init_backends(%s) -> %d (%s)", libDir, bSt, transcribe_status_string(bSt));
            env->ReleaseStringUTFChars(jNativeLibDir, libDir);
        }
    }

    const char * path = env->GetStringUTFChars(jModelPath, nullptr);
    if (!path) return 0;

    struct transcribe_model_load_params load_params;
    transcribe_model_load_params_init(&load_params);
    load_params.no_mmap = false;

    struct transcribe_session_params session_params;
    transcribe_session_params_init(&session_params);
    session_params.n_threads = static_cast<int>(nThreads);

    struct transcribe_session * session = nullptr;
    transcribe_status st = transcribe_open(path, &load_params, &session_params, &session);
    env->ReleaseStringUTFChars(jModelPath, path);

    if (st != TRANSCRIBE_OK || !session) {
        LOGE("transcribe_open failed: %d (%s)", st, transcribe_status_string(st));
        return 0;
    }

    const struct transcribe_model * model = transcribe_get_model(session);
    LOGI("Loaded model arch=%s variant=%s backend=%s",
         transcribe_model_arch_string(model),
         transcribe_model_variant_string(model),
         transcribe_model_backend(model));

    return reinterpret_cast<jlong>(session);
}

JNIEXPORT jstring JNICALL
Java_dev_voicelauncher_TranscribeEngine_nativeTranscribe(
        JNIEnv * env,
        jobject /*thiz*/,
        jlong handle,
        jfloatArray jPcm,
        jstring jLanguage) {
    auto * session = reinterpret_cast<struct transcribe_session *>(handle);
    if (!session || !jPcm) return env->NewStringUTF("");
    pin_to_perf_cores();

    jsize n = env->GetArrayLength(jPcm);
    if (n <= 0) return env->NewStringUTF("");

    jfloat * pcm = env->GetFloatArrayElements(jPcm, nullptr);
    if (!pcm) return env->NewStringUTF("");

    const char * lang = nullptr;
    if (jLanguage != nullptr) {
        lang = env->GetStringUTFChars(jLanguage, nullptr);
    }

    struct transcribe_run_params run_params;
    transcribe_run_params_init(&run_params);
    run_params.timestamps = TRANSCRIBE_TIMESTAMPS_NONE;
    run_params.transcript_style = TRANSCRIBE_TRANSCRIPT_STYLE_CLEAN;
    run_params.language = (lang && lang[0] != '\0') ? lang : nullptr;
    if (is_sensevoice(session)) {
        run_params.itn = TRANSCRIBE_ITN_MODE_OFF;
    }

    transcribe_status st = transcribe_run(session, pcm, static_cast<int>(n), &run_params);

    if (lang) env->ReleaseStringUTFChars(jLanguage, lang);
    env->ReleaseFloatArrayElements(jPcm, pcm, JNI_ABORT);

    if (st != TRANSCRIBE_OK &&
        st != TRANSCRIBE_ERR_OUTPUT_TRUNCATED &&
        st != TRANSCRIBE_ERR_OUTPUT_REPETITION) {
        LOGE("transcribe_run failed: %d (%s)", st, transcribe_status_string(st));
        return env->NewStringUTF("");
    }

    const char * text = transcribe_full_text(session);
    return env->NewStringUTF(text ? text : "");
}

JNIEXPORT jint JNICALL
Java_dev_voicelauncher_TranscribeEngine_nativeSetCandidates(
        JNIEnv * env,
        jobject /*thiz*/,
        jlong handle,
        jobjectArray jCandidates) {
    auto * session = reinterpret_cast<struct transcribe_session *>(handle);
    if (!session) return -1;
    if (!jCandidates) {
        return is_sensevoice(session)
            ? transcribe_sensevoice_set_candidates(session, nullptr, 0)
            : transcribe_cohere_v2_set_candidates(session, nullptr, 0);
    }

    jsize n = env->GetArrayLength(jCandidates);
    std::vector<std::string> storage;
    storage.reserve(static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        auto jStr = reinterpret_cast<jstring>(env->GetObjectArrayElement(jCandidates, i));
        if (!jStr) continue;
        const char * utf = env->GetStringUTFChars(jStr, nullptr);
        if (utf) {
            storage.emplace_back(utf);
            env->ReleaseStringUTFChars(jStr, utf);
        }
        env->DeleteLocalRef(jStr);
    }

    std::vector<const char *> ptrs;
    ptrs.reserve(storage.size());
    for (const auto & s : storage) {
        ptrs.push_back(s.c_str());
    }
    int nodes = is_sensevoice(session)
        ? transcribe_sensevoice_set_candidates(session, ptrs.data(), static_cast<int>(ptrs.size()))
        : transcribe_cohere_v2_set_candidates(session, ptrs.data(), static_cast<int>(ptrs.size()));
    LOGI("Built constraint trie: %zu candidates -> %d nodes", ptrs.size(), nodes);
    return nodes;
}

JNIEXPORT jfloat JNICALL
Java_dev_voicelauncher_TranscribeEngine_nativeLastAvgLogProb(
        JNIEnv * /*env*/,
        jobject /*thiz*/,
        jlong handle) {
    auto * session = reinterpret_cast<struct transcribe_session *>(handle);
    if (!session) return -100.0f;
    return is_sensevoice(session)
        ? transcribe_sensevoice_last_avg_logp(session)
        : transcribe_cohere_v2_last_avg_logp(session);
}

JNIEXPORT jfloat JNICALL
Java_dev_voicelauncher_TranscribeEngine_nativeLastBeamMargin(
        JNIEnv * /*env*/,
        jobject /*thiz*/,
        jlong handle) {
    auto * session = reinterpret_cast<struct transcribe_session *>(handle);
    if (!session || is_sensevoice(session)) return 0.0f;
    return transcribe_cohere_v2_last_beam_margin(session);
}

JNIEXPORT jobjectArray JNICALL
Java_dev_voicelauncher_TranscribeEngine_nativeLastNBest(
        JNIEnv * env,
        jobject /*thiz*/,
        jlong handle) {
    jclass strCls = env->FindClass("java/lang/String");
    auto * session = reinterpret_cast<struct transcribe_session *>(handle);
    if (!session || is_sensevoice(session)) {
        return env->NewObjectArray(0, strCls, nullptr);
    }
    int n = transcribe_cohere_v2_last_nbest_count(session);
    if (n < 0) n = 0;
    jobjectArray arr = env->NewObjectArray(n, strCls, nullptr);
    for (int i = 0; i < n; ++i) {
        const char * txt = transcribe_cohere_v2_last_nbest_text(session, i);
        float lp = transcribe_cohere_v2_last_nbest_avg_logp(session, i);
        char buf[64];
        std::snprintf(buf, sizeof(buf), "\t%.4f", lp);
        std::string entry = (txt ? txt : "") + std::string(buf);
        jstring jEntry = env->NewStringUTF(entry.c_str());
        env->SetObjectArrayElement(arr, i, jEntry);
        env->DeleteLocalRef(jEntry);
    }
    return arr;
}

JNIEXPORT void JNICALL
Java_dev_voicelauncher_TranscribeEngine_nativePrefetch(
        JNIEnv * env,
        jobject /*thiz*/,
        jstring jModelPath) {
    if (!jModelPath) return;
    const char * path = env->GetStringUTFChars(jModelPath, nullptr);
    if (!path) return;
    int fd = open(path, O_RDONLY);
    env->ReleaseStringUTFChars(jModelPath, path);
    if (fd < 0) return;
    struct stat st;
    if (fstat(fd, &st) == 0 && st.st_size > 0) {
        posix_fadvise(fd, 0, st.st_size, POSIX_FADV_WILLNEED);
    }
    close(fd);
}

JNIEXPORT void JNICALL
Java_dev_voicelauncher_TranscribeEngine_nativeClose(
        JNIEnv * /*env*/,
        jobject /*thiz*/,
        jlong handle) {
    auto * session = reinterpret_cast<struct transcribe_session *>(handle);
    if (session) {
        transcribe_session_free(session);
    }
}

} // extern "C"
