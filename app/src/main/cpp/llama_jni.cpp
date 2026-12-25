// JNI bridge between com.shadow.agent.llm.LlamaBridge and llama.cpp.
//
// One NativeContext owns one loaded GGUF model and its inference context.
// Generation and freeing are serialized by the context mutex; cancellation
// is a separate atomic flag so the kill switch never waits for that mutex.

#include <android/log.h>
#include <jni.h>
#include <llama.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "ShadowLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct NativeContext {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    std::atomic<bool> cancelFlag{false};
    std::mutex mutex;
    int32_t nCtx = 0;
    int32_t nBatch = 0;
};

std::once_flag g_backendOnce;

void initBackendOnce() {
    std::call_once(g_backendOnce, []() {
        llama_backend_init();
        LOGI("llama.cpp backend initialized");
    });
}

// Converts a Java string to UTF-8 without the modified-UTF-8 distortion
// JNI applies to characters outside the basic multilingual plane.
std::string jstringToUtf8(JNIEnv * env, jstring value) {
    if (value == nullptr) {
        return {};
    }
    const jsize length = env->GetStringLength(value);
    const jchar * chars = env->GetStringChars(value, nullptr);
    if (chars == nullptr) {
        return {};
    }
    std::string out;
    out.reserve(static_cast<size_t>(length) * 2);
    for (jsize i = 0; i < length; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < length &&
            chars[i + 1] >= 0xDC00 && chars[i + 1] <= 0xDFFF) {
            cp = 0x10000 + ((cp - 0xD800) << 10) + (chars[i + 1] - 0xDC00);
            ++i;
        }
        if (cp < 0x80) {
            out.push_back(static_cast<char>(cp));
        } else if (cp < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }
    env->ReleaseStringChars(value, chars);
    return out;
}

// Converts UTF-8 model output to a Java string. Invalid bytes become the
// replacement character instead of failing the whole generation.
jstring utf8ToJstring(JNIEnv * env, const std::string & value) {
    std::vector<jchar> out;
    out.reserve(value.size());
    size_t i = 0;
    while (i < value.size()) {
        const auto lead = static_cast<unsigned char>(value[i]);
        uint32_t cp = 0;
        size_t extra = 0;
        if (lead < 0x80) {
            cp = lead;
        } else if ((lead & 0xE0) == 0xC0) {
            cp = lead & 0x1F;
            extra = 1;
        } else if ((lead & 0xF0) == 0xE0) {
            cp = lead & 0x0F;
            extra = 2;
        } else if ((lead & 0xF8) == 0xF0) {
            cp = lead & 0x07;
            extra = 3;
        } else {
            cp = 0xFFFD;
        }
        bool valid = extra == 0 || cp != 0xFFFD;
        if (valid && extra > 0) {
            if (i + extra >= value.size()) {
                valid = false;
            } else {
                for (size_t k = 1; k <= extra; ++k) {
                    const auto cont = static_cast<unsigned char>(value[i + k]);
                    if ((cont & 0xC0) != 0x80) {
                        valid = false;
                        break;
                    }
                    cp = (cp << 6) | (cont & 0x3F);
                }
            }
        }
        if (!valid) {
            cp = 0xFFFD;
            extra = 0;
        }
        i += extra + 1;
        if (cp < 0x10000) {
            out.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            out.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        }
    }
    return env->NewString(out.data(), static_cast<jsize>(out.size()));
}

// Length of the longest prefix of `value` that ends on a UTF-8 boundary,
// so a token piece that splits a character is streamed only once whole.
size_t utf8CompletePrefix(const std::string & value) {
    size_t i = 0;
    size_t complete = 0;
    while (i < value.size()) {
        const auto lead = static_cast<unsigned char>(value[i]);
        size_t extra = 0;
        if ((lead & 0xE0) == 0xC0) {
            extra = 1;
        } else if ((lead & 0xF0) == 0xE0) {
            extra = 2;
        } else if ((lead & 0xF8) == 0xF0) {
            extra = 3;
        } else if (lead >= 0x80) {
            return value.size();
        }
        if (i + extra >= value.size()) {
            break;
        }
        i += extra + 1;
        complete = i;
    }
    return complete;
}

std::string tokenPiece(const llama_vocab * vocab, llama_token token) {
    char buffer[256];
    int32_t length = llama_token_to_piece(
        vocab, token, buffer, static_cast<int32_t>(sizeof(buffer)), 0, false);
    if (length >= 0) {
        return std::string(buffer, static_cast<size_t>(length));
    }
    std::vector<char> large(static_cast<size_t>(-length));
    length = llama_token_to_piece(
        vocab, token, large.data(), static_cast<int32_t>(large.size()), 0, false);
    if (length < 0) {
        return {};
    }
    return std::string(large.data(), static_cast<size_t>(length));
}

bool fillBatch(llama_batch_ext * batch, const llama_token * tokens,
               int32_t count, llama_pos pos0) {
    llama_batch_ext_clear(batch);
    for (int32_t i = 0; i < count; ++i) {
        const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[i]);
        if (idx < 0) {
            return false;
        }
        const llama_pos pos = pos0 + i;
        if (!llama_batch_ext_set_pos(batch, idx, &pos)) {
            return false;
        }
    }
    return count == 0 ||
           llama_batch_ext_set_output_logits(batch, count - 1, true);
}

NativeContext * fromHandle(jlong handle) {
    return reinterpret_cast<NativeContext *>(static_cast<intptr_t>(handle));
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_shadow_agent_llm_LlamaBridge_nativeInitBackend(JNIEnv * /*env*/, jobject /*thiz*/) {
    initBackendOnce();
}

JNIEXPORT jlong JNICALL
Java_com_shadow_agent_llm_LlamaBridge_nativeLoadModel(
        JNIEnv * env, jobject /*thiz*/, jstring modelPath,
        jint nCtx, jint nThreads, jint nBatch) {
    initBackendOnce();
    const std::string path = jstringToUtf8(env, modelPath);
    if (path.empty() || nCtx <= 0 || nThreads <= 0 || nBatch <= 0) {
        LOGE("nativeLoadModel rejected invalid arguments");
        return 0;
    }

    llama_model_params modelParams = llama_model_default_params();
    modelParams.n_gpu_layers = 0;
    modelParams.load_mode = LLAMA_LOAD_MODE_MMAP;
    modelParams.vocab_only = false;

    llama_model * model = llama_model_load_from_file(path.c_str(), modelParams);
    if (model == nullptr) {
        LOGE("Failed to load GGUF model from %s", path.c_str());
        return 0;
    }

    llama_context_params ctxParams = llama_context_default_params();
    ctxParams.n_ctx = static_cast<uint32_t>(nCtx);
    ctxParams.n_batch = static_cast<uint32_t>(nBatch);
    ctxParams.n_ubatch = static_cast<uint32_t>(nBatch);
    ctxParams.n_seq_max = 1;
    ctxParams.n_threads = nThreads;
    ctxParams.n_threads_batch = nThreads;
    ctxParams.embeddings = false;
    ctxParams.offload_kqv = false;

    llama_context * ctx = llama_init_from_model(model, ctxParams);
    if (ctx == nullptr) {
        LOGE("Failed to create llama context (nCtx=%d, nBatch=%d)", nCtx, nBatch);
        llama_model_free(model);
        return 0;
    }

    auto * native = new NativeContext();
    native->model = model;
    native->ctx = ctx;
    native->nCtx = nCtx;
    native->nBatch = nBatch;
    LOGI("Model loaded: %s (nCtx=%d, nThreads=%d, nBatch=%d)",
         path.c_str(), nCtx, nThreads, nBatch);
    return static_cast<jlong>(reinterpret_cast<intptr_t>(native));
}

JNIEXPORT jstring JNICALL
Java_com_shadow_agent_llm_LlamaBridge_nativeGenerate(
        JNIEnv * env, jobject /*thiz*/, jlong handle, jstring prompt,
        jstring grammar, jint maxTokens, jfloat temperature, jfloat topP,
        jobject tokenCallback) {
    NativeContext * native = fromHandle(handle);
    if (native == nullptr || native->model == nullptr || native->ctx == nullptr) {
        LOGE("nativeGenerate called without a loaded model");
        return utf8ToJstring(env, "");
    }

    std::lock_guard<std::mutex> lock(native->mutex);
    native->cancelFlag.store(false, std::memory_order_release);

    const std::string promptText = jstringToUtf8(env, prompt);
    const std::string grammarText = jstringToUtf8(env, grammar);
    const llama_vocab * vocab = llama_model_get_vocab(native->model);

    std::vector<llama_token> promptTokens(promptText.size() + 16);
    int32_t nPrompt = llama_tokenize(
        vocab, promptText.c_str(), static_cast<int32_t>(promptText.size()),
        promptTokens.data(), static_cast<int32_t>(promptTokens.size()),
        true, false);
    if (nPrompt < 0) {
        promptTokens.resize(static_cast<size_t>(-nPrompt));
        nPrompt = llama_tokenize(
            vocab, promptText.c_str(), static_cast<int32_t>(promptText.size()),
            promptTokens.data(), static_cast<int32_t>(promptTokens.size()),
            true, false);
    }
    if (nPrompt <= 0 || nPrompt >= native->nCtx) {
        LOGE("Prompt tokenization failed or exceeds context: %d tokens, nCtx=%d",
             nPrompt, native->nCtx);
        return utf8ToJstring(env, "");
    }
    promptTokens.resize(static_cast<size_t>(nPrompt));
    const int32_t budget = std::min<int32_t>(
        maxTokens, native->nCtx - nPrompt);
    if (budget <= 0) {
        LOGE("No context left for generation");
        return utf8ToJstring(env, "");
    }

    llama_sampler * sampler = llama_sampler_chain_init(
        llama_sampler_chain_default_params());
    if (!grammarText.empty()) {
        llama_sampler * grammarSampler = llama_sampler_init_grammar(
            vocab, grammarText.c_str(), "root");
        if (grammarSampler == nullptr) {
            LOGE("GBNF grammar failed to parse");
            llama_sampler_free(sampler);
            return utf8ToJstring(env, "");
        }
        llama_sampler_chain_add(sampler, grammarSampler);
    }
    if (temperature <= 0.0f) {
        llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
    } else {
        if (topP > 0.0f && topP < 1.0f) {
            llama_sampler_chain_add(sampler, llama_sampler_init_top_p(topP, 1));
        }
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(
            sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    jmethodID onTokenMethod = nullptr;
    if (tokenCallback != nullptr) {
        jclass callbackClass = env->GetObjectClass(tokenCallback);
        onTokenMethod = env->GetMethodID(
            callbackClass, "onToken", "(Ljava/lang/String;)V");
        env->DeleteLocalRef(callbackClass);
        if (onTokenMethod == nullptr) {
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
            LOGE("TokenCallback.onToken(String) not found; streaming disabled");
        }
    }

    llama_memory_clear(llama_get_memory(native->ctx), true);

    llama_batch_ext * batch = llama_batch_ext_init(native->ctx);
    std::string generated;
    std::string streamPending;
    bool failed = false;

    // Prompt processing in nBatch-sized chunks.
    llama_pos pos = 0;
    for (int32_t offset = 0; offset < nPrompt && !failed; offset += native->nBatch) {
        if (native->cancelFlag.load(std::memory_order_acquire)) {
            break;
        }
        const int32_t chunk = std::min<int32_t>(native->nBatch, nPrompt - offset);
        if (!fillBatch(batch, promptTokens.data() + offset, chunk, pos) ||
            llama_process(native->ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            LOGE("Prompt decode failed at offset %d", offset);
            failed = true;
            break;
        }
        pos += chunk;
    }

    for (int32_t generatedCount = 0;
         !failed && generatedCount < budget &&
         !native->cancelFlag.load(std::memory_order_acquire);
         ++generatedCount) {
        const llama_token token = llama_sampler_sample(sampler, native->ctx, -1);
        if (llama_vocab_is_eog(vocab, token)) {
            break;
        }
        const std::string piece = tokenPiece(vocab, token);
        generated += piece;

        if (tokenCallback != nullptr && onTokenMethod != nullptr) {
            streamPending += piece;
            const size_t complete = utf8CompletePrefix(streamPending);
            if (complete > 0) {
                jstring pieceString =
                    utf8ToJstring(env, streamPending.substr(0, complete));
                env->CallVoidMethod(tokenCallback, onTokenMethod, pieceString);
                env->DeleteLocalRef(pieceString);
                streamPending.erase(0, complete);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    LOGE("TokenCallback threw; stopping generation");
                    break;
                }
            }
        }

        if (generatedCount + 1 >= budget) {
            break;
        }
        if (!fillBatch(batch, &token, 1, pos) ||
            llama_process(native->ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            LOGE("Generation decode failed at token %d", generatedCount);
            failed = true;
            break;
        }
        ++pos;
    }

    llama_batch_ext_free(batch);
    llama_sampler_free(sampler);

    if (failed && generated.empty()) {
        return utf8ToJstring(env, "");
    }
    return utf8ToJstring(env, generated);
}

JNIEXPORT void JNICALL
Java_com_shadow_agent_llm_LlamaBridge_nativeCancel(
        JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    NativeContext * native = fromHandle(handle);
    if (native != nullptr) {
        native->cancelFlag.store(true, std::memory_order_release);
    }
}

JNIEXPORT void JNICALL
Java_com_shadow_agent_llm_LlamaBridge_nativeFreeModel(
        JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    NativeContext * native = fromHandle(handle);
    if (native == nullptr) {
        return;
    }
    native->cancelFlag.store(true, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lock(native->mutex);
        if (native->ctx != nullptr) {
            llama_free(native->ctx);
            native->ctx = nullptr;
        }
        if (native->model != nullptr) {
            llama_model_free(native->model);
            native->model = nullptr;
        }
    }
    delete native;
    LOGI("Model unloaded");
}

}  // extern "C"
