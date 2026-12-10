#include <jni.h>
#include <android/log.h>
#include <mutex>
#include <string>
#include <espeak-ng/speak_lib.h>

#define ELOG_TAG "EspeakJNI"
#define ELOGI(...) __android_log_print(ANDROID_LOG_INFO, ELOG_TAG, __VA_ARGS__)
#define ELOGE(...) __android_log_print(ANDROID_LOG_ERROR, ELOG_TAG, __VA_ARGS__)

namespace {
std::mutex g_espeak_mutex;
bool g_espeak_initialized = false;
std::string g_current_voice;
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_dev_voicelauncher_EspeakPhonemizer_nativeInit(
        JNIEnv * env,
        jobject /*thiz*/,
        jstring jDataPath) {
    std::lock_guard<std::mutex> lock(g_espeak_mutex);
    if (g_espeak_initialized) return JNI_TRUE;

    const char * dataPath = env->GetStringUTFChars(jDataPath, nullptr);
    if (!dataPath) return JNI_FALSE;

    // AUDIO_OUTPUT_RETRIEVAL does not open any audio device; works cleanly with USE_ASYNC=OFF.
    int sr = espeak_Initialize(AUDIO_OUTPUT_RETRIEVAL, 0, dataPath, 0);
    env->ReleaseStringUTFChars(jDataPath, dataPath);

    if (sr < 0) {
        ELOGE("espeak_Initialize failed: %d", sr);
        return JNI_FALSE;
    }
    g_espeak_initialized = true;
    g_current_voice.clear();
    ELOGI("espeak-ng initialized (sr=%d)", sr);
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_dev_voicelauncher_EspeakPhonemizer_nativeTextToIpa(
        JNIEnv * env,
        jobject /*thiz*/,
        jstring jVoice,
        jstring jText) {
    std::lock_guard<std::mutex> lock(g_espeak_mutex);
    if (!g_espeak_initialized) {
        return env->NewStringUTF("");
    }

    const char * voice = env->GetStringUTFChars(jVoice, nullptr);
    const char * text = env->GetStringUTFChars(jText, nullptr);
    if (!voice || !text) {
        if (voice) env->ReleaseStringUTFChars(jVoice, voice);
        if (text) env->ReleaseStringUTFChars(jText, text);
        return env->NewStringUTF("");
    }

    if (g_current_voice != voice) {
        if (espeak_SetVoiceByName(voice) == EE_OK) {
            g_current_voice = voice;
        } else {
            espeak_SetVoiceByName("en");
            g_current_voice = "en";
        }
    }

    std::string out;
    const void * ptr = static_cast<const void *>(text);
    // phonememode = 0x02 requests IPA output.
    while (ptr != nullptr) {
        const char * cur = static_cast<const char *>(ptr);
        if (*cur == '\0') break;
        const char * ph = espeak_TextToPhonemes(&ptr, espeakCHARS_UTF8, 0x02);
        if (ph && *ph) {
            if (!out.empty()) out.push_back(' ');
            out.append(ph);
        }
        if (ptr == cur) break; // safety guard against no progress
    }

    env->ReleaseStringUTFChars(jVoice, voice);
    env->ReleaseStringUTFChars(jText, text);
    return env->NewStringUTF(out.c_str());
}

} // extern "C"
