#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <chrono>
#include <mutex>
#include <string>
#include <vector>
#include "llama.h"

#define LOG_TAG "LlamaJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::once_flag g_backend_once;
std::atomic<uint64_t> g_cancel_epoch{0};

bool load_progress_cb(float /* progress */, void * user_data) {
    auto * expected = static_cast<uint64_t *>(user_data);
    return !expected || g_cancel_epoch.load(std::memory_order_relaxed) == *expected;
}

bool decode_abort_cb(void * user_data) {
    auto * expected = static_cast<std::atomic<uint64_t> *>(user_data);
    return expected && g_cancel_epoch.load(std::memory_order_relaxed) != expected->load(std::memory_order_relaxed);
}

struct LlamaHandle {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    int32_t n_batch = 512;
    std::atomic<uint64_t> active_epoch{0};
    std::vector<llama_token> cached_tokens;
    std::mutex mu;
};

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_dev_voicelauncher_agent_LlamaEngine_nativeCancel(
        JNIEnv * /* env */,
        jclass /* clazz */) {
    g_cancel_epoch.fetch_add(1, std::memory_order_relaxed);
    LOGI("Cancel requested (aborting active load/decode)");
}

JNIEXPORT jlong JNICALL
Java_dev_voicelauncher_agent_LlamaEngine_nativeLoadModel(
        JNIEnv * env,
        jobject /* thiz */,
        jstring modelPath,
        jint nCtx,
        jint nThreads) {
    std::call_once(g_backend_once, []() {
        llama_backend_init();
    });
    uint64_t load_epoch = g_cancel_epoch.load(std::memory_order_relaxed);

    const char * path = env->GetStringUTFChars(modelPath, nullptr);
    if (!path) return 0;

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    mparams.progress_callback = load_progress_cb;
    mparams.progress_callback_user_data = &load_epoch;

    llama_model * model = llama_model_load_from_file(path, mparams);
    env->ReleaseStringUTFChars(modelPath, path);
    if (!model) {
        LOGE("Failed or cancelled loading GGUF model");
        return 0;
    }

    auto * h = new LlamaHandle();
    h->model = model;
    h->active_epoch.store(load_epoch, std::memory_order_relaxed);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = nCtx > 0 ? static_cast<uint32_t>(nCtx) : 2048;
    cparams.n_batch = 512;
    cparams.n_threads = nThreads > 0 ? std::min(nThreads, 4) : 4;
    cparams.n_threads_batch = nThreads > 0 ? std::max(nThreads, 6) : 6;
    cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
    cparams.abort_callback = decode_abort_cb;
    cparams.abort_callback_data = &h->active_epoch;

    llama_context * ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        LOGE("Failed to create llama_context");
        llama_model_free(model);
        delete h;
        return 0;
    }

    h->ctx = ctx;
    h->vocab = llama_model_get_vocab(model);
    h->n_batch = static_cast<int32_t>(cparams.n_batch);
    LOGI("Loaded GGUF model (n_ctx=%u, threads=%d)", cparams.n_ctx, cparams.n_threads);
    return reinterpret_cast<jlong>(h);
}

JNIEXPORT jstring JNICALL
Java_dev_voicelauncher_agent_LlamaEngine_nativeComplete(
        JNIEnv * env,
        jobject /* thiz */,
        jlong handlePtr,
        jstring promptStr,
        jstring grammarStr,
        jint maxTokens) {
    auto * h = reinterpret_cast<LlamaHandle *>(handlePtr);
    if (!h || !h->ctx || !h->vocab) {
        return env->NewStringUTF("");
    }

    std::lock_guard<std::mutex> lock(h->mu);
    const uint64_t my_epoch = g_cancel_epoch.load(std::memory_order_relaxed);
    h->active_epoch.store(my_epoch, std::memory_order_relaxed);
    auto is_cancelled = [my_epoch]() -> bool {
        return g_cancel_epoch.load(std::memory_order_relaxed) != my_epoch;
    };

    const char * promptChars = env->GetStringUTFChars(promptStr, nullptr);
    std::string prompt(promptChars ? promptChars : "");
    if (promptChars) env->ReleaseStringUTFChars(promptStr, promptChars);

    std::string grammar;
    if (grammarStr != nullptr) {
        const char * gChars = env->GetStringUTFChars(grammarStr, nullptr);
        if (gChars) {
            grammar.assign(gChars);
            env->ReleaseStringUTFChars(grammarStr, gChars);
        }
    }

    const auto t_start = std::chrono::steady_clock::now();

    int32_t n_est = static_cast<int32_t>(prompt.size()) + 16;
    std::vector<llama_token> tokens(n_est);
    int32_t n_tokens = llama_tokenize(
            h->vocab,
            prompt.c_str(),
            static_cast<int32_t>(prompt.size()),
            tokens.data(),
            static_cast<int32_t>(tokens.size()),
            true,
            true);
    if (n_tokens < 0) {
        tokens.resize(static_cast<size_t>(-n_tokens));
        n_tokens = llama_tokenize(
                h->vocab,
                prompt.c_str(),
                static_cast<int32_t>(prompt.size()),
                tokens.data(),
                static_cast<int32_t>(tokens.size()),
                true,
                true);
    }
    if (n_tokens <= 0) {
        LOGE("Tokenize failed: %d", n_tokens);
        return env->NewStringUTF("");
    }
    tokens.resize(static_cast<size_t>(n_tokens));

    // Reuse KV cache for the longest matching prefix (system prompt + goal) across steps!
    int32_t lcp = 0;
    const int32_t max_common = std::min(static_cast<int32_t>(h->cached_tokens.size()), n_tokens);
    while (lcp < max_common && h->cached_tokens[lcp] == tokens[lcp]) {
        ++lcp;
    }
    if (lcp >= n_tokens) {
        lcp = std::max(0, n_tokens - 1);
    }

    llama_memory_t mem = llama_get_memory(h->ctx);
    if (lcp == 0) {
        llama_memory_clear(mem, true);
    } else if (!llama_memory_seq_rm(mem, 0, lcp, -1)) {
        llama_memory_clear(mem, true);
        lcp = 0;
    }
    h->cached_tokens.resize(static_cast<size_t>(lcp));

    // Prefill only the new suffix tokens in chunks of n_batch.
    for (int32_t off = lcp; off < n_tokens; off += h->n_batch) {
        if (is_cancelled()) {
            return env->NewStringUTF("");
        }
        int32_t chunk = std::min(h->n_batch, n_tokens - off);
        llama_batch batch = llama_batch_get_one(tokens.data() + off, chunk);
        if (llama_decode(h->ctx, batch) != 0) {
            LOGE("llama_decode failed or aborted during prefill at offset %d", off);
            llama_memory_clear(mem, true);
            h->cached_tokens.clear();
            return env->NewStringUTF("");
        }
    }
    h->cached_tokens = tokens;

    const auto t_prefill = std::chrono::steady_clock::now();

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler * smpl = llama_sampler_chain_init(sparams);
    if (!grammar.empty()) {
        llama_sampler * g = llama_sampler_init_grammar(h->vocab, grammar.c_str(), "root");
        if (g) {
            llama_sampler_chain_add(smpl, g);
        } else {
            LOGE("Failed to init GBNF grammar; falling back to unconstrained greedy");
        }
    }
    llama_sampler_chain_add(smpl, llama_sampler_init_greedy());

    std::string out;
    out.reserve(256);
    int32_t limit = maxTokens > 0 ? maxTokens : 96;
    char piece[256];
    int32_t gen_tokens = 0;

    for (int32_t step = 0; step < limit; ++step) {
        if (is_cancelled()) {
            break;
        }
        llama_token tok = llama_sampler_sample(smpl, h->ctx, -1);
        if (llama_vocab_is_eog(h->vocab, tok)) {
            break;
        }
        int32_t n = llama_token_to_piece(h->vocab, tok, piece, sizeof(piece), 0, true);
        if (n > 0) {
            out.append(piece, static_cast<size_t>(n));
        }
        gen_tokens++;
        h->cached_tokens.push_back(tok);
        llama_batch next = llama_batch_get_one(&tok, 1);
        if (llama_decode(h->ctx, next) != 0) {
            LOGE("llama_decode failed during generation step %d", step);
            break;
        }
    }

    const auto t_end = std::chrono::steady_clock::now();
    const auto prefill_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_prefill - t_start).count();
    const auto decode_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_end - t_prefill).count();
    LOGI("Step timing: cached=%d new=%d prefill=%lldms gen=%d decode=%lldms",
         lcp, n_tokens - lcp, static_cast<long long>(prefill_ms),
         gen_tokens, static_cast<long long>(decode_ms));

    llama_sampler_free(smpl);
    return env->NewStringUTF(out.c_str());
}

JNIEXPORT void JNICALL
Java_dev_voicelauncher_agent_LlamaEngine_nativeFree(
        JNIEnv * /* env */,
        jobject /* thiz */,
        jlong handlePtr) {
    auto * h = reinterpret_cast<LlamaHandle *>(handlePtr);
    if (!h) return;
    {
        std::lock_guard<std::mutex> lock(h->mu);
        if (h->ctx) {
            llama_free(h->ctx);
            h->ctx = nullptr;
        }
        if (h->model) {
            llama_model_free(h->model);
            h->model = nullptr;
        }
    }
    delete h;
}

}  // extern "C"
