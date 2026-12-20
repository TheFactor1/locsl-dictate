// JNI bridge for whisper.cpp. Text crosses the boundary as UTF-8 byte[] (not jstring)
// so emoji and non-BMP characters survive intact.
#include <jni.h>
#include <atomic>
#include <cstring>
#include <string>
#include <vector>
#include "whisper.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "WhisperJNI", __VA_ARGS__)
#else
#include <cstdio>
#define LOGI(...) (fprintf(stderr, __VA_ARGS__), fputc('\n', stderr))
#endif

namespace {

struct Handle {
    whisper_context * ctx = nullptr;
    std::atomic<bool> abort{false};
};

std::string bytes_to_string(JNIEnv * env, jbyteArray arr) {
    if (!arr) return {};
    jsize n = env->GetArrayLength(arr);
    std::string s(static_cast<size_t>(n), '\0');
    if (n > 0) env->GetByteArrayRegion(arr, 0, n, reinterpret_cast<jbyte *>(&s[0]));
    return s;
}

jbyteArray string_to_bytes(JNIEnv * env, const std::string & s) {
    jbyteArray out = env->NewByteArray(static_cast<jsize>(s.size()));
    if (out && !s.empty()) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte *>(s.data()));
    }
    return out;
}

bool abort_cb(void * user) {
    return static_cast<Handle *>(user)->abort.load();
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_matt_localdictate_whisper_WhisperNative_nativeInit(JNIEnv * env, jclass, jstring jpath) {
    const char * path = env->GetStringUTFChars(jpath, nullptr);
    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    whisper_context * ctx = whisper_init_from_file_with_params(path, cparams);
    env->ReleaseStringUTFChars(jpath, path);
    if (!ctx) return 0;
    auto * h = new Handle();
    h->ctx = ctx;
    return reinterpret_cast<jlong>(h);
}

// Returns UTF-8 bytes of the transcript, or null on failure / abort.
JNIEXPORT jbyteArray JNICALL
Java_com_matt_localdictate_whisper_WhisperNative_nativeTranscribe(
        JNIEnv * env, jclass, jlong jh, jfloatArray jsamples,
        jstring jlang, jbyteArray jprompt, jint threads, jint beamSize) {
    auto * h = reinterpret_cast<Handle *>(jh);
    if (!h || !h->ctx) return nullptr;
    h->abort = false;

    const jsize n = env->GetArrayLength(jsamples);
    std::vector<float> pcm(static_cast<size_t>(n));
    env->GetFloatArrayRegion(jsamples, 0, n, pcm.data());

    const char * lang_c = env->GetStringUTFChars(jlang, nullptr);
    std::string lang(lang_c);
    env->ReleaseStringUTFChars(jlang, lang_c);
    std::string prompt = bytes_to_string(env, jprompt);

    whisper_full_params p = whisper_full_default_params(
            beamSize > 1 ? WHISPER_SAMPLING_BEAM_SEARCH : WHISPER_SAMPLING_GREEDY);
    if (beamSize > 1) p.beam_search.beam_size = beamSize;
    p.n_threads        = threads > 0 ? threads : 4;
    p.print_progress   = false;
    p.print_realtime   = false;
    p.print_special    = false;
    p.print_timestamps = false;
    p.no_timestamps    = true;
    p.no_context       = true;
    p.single_segment   = false;
    p.suppress_blank   = true;
    p.suppress_nst     = true;   // drop "[music]", "(coughs)" style tokens
    p.language         = (lang == "auto") ? nullptr : lang.c_str();
    p.detect_language  = false;
    p.initial_prompt   = prompt.empty() ? nullptr : prompt.c_str();
    p.carry_initial_prompt = true; // keep custom vocabulary active across 30s windows
    p.abort_callback   = abort_cb;
    p.abort_callback_user_data = h;

    if (whisper_full(h->ctx, p, pcm.data(), static_cast<int>(pcm.size())) != 0 || h->abort) {
        return nullptr;
    }

    std::string text;
    const int segs = whisper_full_n_segments(h->ctx);
    for (int i = 0; i < segs; ++i) {
        // Skip segments whisper itself thinks are silence (classic "Thank you." hallucination).
        if (whisper_full_get_segment_no_speech_prob(h->ctx, i) > 0.8f) continue;
        const char * t = whisper_full_get_segment_text(h->ctx, i);
        if (t) text += t;
    }
    return string_to_bytes(env, text);
}

JNIEXPORT void JNICALL
Java_com_matt_localdictate_whisper_WhisperNative_nativeAbort(JNIEnv *, jclass, jlong jh) {
    auto * h = reinterpret_cast<Handle *>(jh);
    if (h) h->abort = true;
}

JNIEXPORT void JNICALL
Java_com_matt_localdictate_whisper_WhisperNative_nativeFree(JNIEnv *, jclass, jlong jh) {
    auto * h = reinterpret_cast<Handle *>(jh);
    if (!h) return;
    if (h->ctx) whisper_free(h->ctx);
    delete h;
}

JNIEXPORT jstring JNICALL
Java_com_matt_localdictate_whisper_WhisperNative_nativeSystemInfo(JNIEnv * env, jclass) {
    return env->NewStringUTF(whisper_print_system_info());
}

} // extern "C"
