// JNI bridge for llama.cpp: load a small instruct model once, then run short
// chat-style generations (the dictation cleanup pass) with streaming output.
#include <jni.h>
#include <algorithm>
#include <atomic>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>
#include "llama.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "LlamaJNI", __VA_ARGS__)
#else
#include <cstdio>
#define LOGI(...) (fprintf(stderr, __VA_ARGS__), fputc('\n', stderr))
#endif

namespace {

struct Handle {
    llama_model *       model = nullptr;
    llama_context *     ctx   = nullptr;
    const llama_vocab * vocab = nullptr;
    std::string         tmpl;          // model's built-in chat template ("" if none)
    int                 n_ctx   = 0;
    int                 n_batch = 0;
    std::atomic<bool>   cancel{false};
};

std::once_flag g_backend_once;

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

// ChatML fallback (Qwen, SmolLM, many others) if the model ships no usable template.
std::string chatml(const std::string & sys, const std::string & user) {
    return "<|im_start|>system\n" + sys + "<|im_end|>\n<|im_start|>user\n" + user +
           "<|im_end|>\n<|im_start|>assistant\n";
}

std::string format_chat(const Handle & h, const std::string & sys, const std::string & user) {
    if (h.tmpl.empty()) return chatml(sys, user);
    llama_chat_message msgs[2] = {{"system", sys.c_str()}, {"user", user.c_str()}};
    std::vector<char> buf((sys.size() + user.size()) * 2 + 512);
    int32_t n = llama_chat_apply_template(h.tmpl.c_str(), msgs, 2, true, buf.data(), (int32_t) buf.size());
    if (n > (int32_t) buf.size()) {
        buf.resize(n + 1);
        n = llama_chat_apply_template(h.tmpl.c_str(), msgs, 2, true, buf.data(), (int32_t) buf.size());
    }
    if (n < 0) {
        LOGI("chat template not supported by llama_chat_apply_template, using ChatML");
        return chatml(sys, user);
    }
    return std::string(buf.data(), n);
}

// Decode tokens [0, n) starting at position pos0, in chunks of n_batch.
// Logits are requested only for the very last token.
bool decode_tokens(Handle & h, llama_batch_ext * batch, const std::vector<llama_token> & toks, llama_pos pos0) {
    const int n = (int) toks.size();
    for (int start = 0; start < n; start += h.n_batch) {
        const int end = std::min(n, start + h.n_batch);
        llama_batch_ext_clear(batch);
        for (int i = start; i < end; ++i) {
            int32_t idx = llama_batch_ext_add_token(batch, 0, toks[i]);
            if (idx < 0) return false;
            llama_pos pos = pos0 + i;
            llama_batch_ext_set_pos(batch, idx, &pos);
            if (i == n - 1) llama_batch_ext_set_output_logits(batch, idx, true);
        }
        if (llama_process(h.ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) return false;
        if (h.cancel) return false;
    }
    return true;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_matt_localdictate_llama_LlamaNative_nativeLoad(JNIEnv * env, jclass, jstring jpath, jint nCtx, jint threads) {
    std::call_once(g_backend_once, [] { llama_backend_init(); });

    const char * path = env->GetStringUTFChars(jpath, nullptr);
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    llama_model * model = llama_model_load_from_file(path, mp);
    env->ReleaseStringUTFChars(jpath, path);
    if (!model) return 0;

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx           = nCtx > 0 ? nCtx : 2048;
    cp.n_batch         = 512;
    cp.n_ubatch        = 512;
    cp.n_threads       = threads > 0 ? threads : 4;
    cp.n_threads_batch = cp.n_threads;
    llama_context * ctx = llama_init_from_model(model, cp);
    if (!ctx) { llama_model_free(model); return 0; }

    auto * h = new Handle();
    h->model   = model;
    h->ctx     = ctx;
    h->vocab   = llama_model_get_vocab(model);
    h->n_ctx   = (int) cp.n_ctx;
    h->n_batch = (int) cp.n_batch;
    if (const char * t = llama_model_chat_template(model, nullptr)) h->tmpl = t;
    return reinterpret_cast<jlong>(h);
}

// Runs one system+user turn from an empty context. Calls listener.onPiece(byte[]) per token;
// returning false from it stops early. Returns the full UTF-8 reply, or null on failure/cancel.
JNIEXPORT jbyteArray JNICALL
Java_com_matt_localdictate_llama_LlamaNative_nativeGenerate(
        JNIEnv * env, jclass, jlong jh, jbyteArray jsys, jbyteArray juser, jint maxTokens, jobject listener) {
    auto * h = reinterpret_cast<Handle *>(jh);
    if (!h || !h->ctx) return nullptr;
    h->cancel = false;

    jmethodID onPiece = nullptr;
    if (listener) {
        jclass cls = env->GetObjectClass(listener);
        onPiece = env->GetMethodID(cls, "onPiece", "([B)Z");
        env->DeleteLocalRef(cls);
        if (!onPiece) return nullptr;
    }

    const std::string prompt = format_chat(*h, bytes_to_string(env, jsys), bytes_to_string(env, juser));

    // Tokenize (first call sizes the buffer).
    int n_tok = -llama_tokenize(h->vocab, prompt.c_str(), (int32_t) prompt.size(), nullptr, 0, true, true);
    std::vector<llama_token> toks(std::max(n_tok, 1));
    n_tok = llama_tokenize(h->vocab, prompt.c_str(), (int32_t) prompt.size(), toks.data(), (int32_t) toks.size(), true, true);
    if (n_tok <= 0) return nullptr;
    toks.resize(n_tok);

    const int budget = std::min<int>(maxTokens, h->n_ctx - n_tok - 1);
    if (budget <= 0) { LOGI("prompt too long: %d tokens, n_ctx %d", n_tok, h->n_ctx); return nullptr; }

    llama_memory_clear(llama_get_memory(h->ctx), true);
    llama_batch_ext * batch = llama_batch_ext_init(h->ctx);

    std::string out;
    bool ok = decode_tokens(*h, batch, toks, 0);
    if (ok) {
        // Greedy decoding: cleanup should be deterministic, not creative.
        llama_sampler * smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());

        llama_pos pos = n_tok;
        char piece[256];
        for (int i = 0; i < budget; ++i) {
            if (h->cancel) { ok = false; break; }
            llama_token t = llama_sampler_sample(smpl, h->ctx, -1);
            if (llama_vocab_is_eog(h->vocab, t)) break;

            int n = llama_token_to_piece(h->vocab, t, piece, sizeof(piece), 0, false);
            if (n > 0) {
                out.append(piece, n);
                if (onPiece) {
                    jbyteArray jb = string_to_bytes(env, std::string(piece, n));
                    jboolean keep = env->CallBooleanMethod(listener, onPiece, jb);
                    env->DeleteLocalRef(jb);
                    if (env->ExceptionCheck()) { ok = false; break; }
                    if (!keep) break;
                }
            }

            llama_batch_ext_clear(batch);
            int32_t idx = llama_batch_ext_add_token(batch, 0, t);
            llama_batch_ext_set_pos(batch, idx, &pos);
            llama_batch_ext_set_output_logits(batch, idx, true);
            if (llama_process(h->ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) { ok = false; break; }
            ++pos;
        }
        llama_sampler_free(smpl);
    }
    llama_batch_ext_free(batch);

    if (!ok) return nullptr;
    return string_to_bytes(env, out);
}

JNIEXPORT void JNICALL
Java_com_matt_localdictate_llama_LlamaNative_nativeCancel(JNIEnv *, jclass, jlong jh) {
    auto * h = reinterpret_cast<Handle *>(jh);
    if (h) h->cancel = true;
}

JNIEXPORT void JNICALL
Java_com_matt_localdictate_llama_LlamaNative_nativeFree(JNIEnv *, jclass, jlong jh) {
    auto * h = reinterpret_cast<Handle *>(jh);
    if (!h) return;
    if (h->ctx)   llama_free(h->ctx);
    if (h->model) llama_model_free(h->model);
    delete h;
}

JNIEXPORT jstring JNICALL
Java_com_matt_localdictate_llama_LlamaNative_nativeSystemInfo(JNIEnv * env, jclass) {
    return env->NewStringUTF(llama_print_system_info());
}

} // extern "C"
