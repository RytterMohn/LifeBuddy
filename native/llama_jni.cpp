// llama.cpp + libmtmd JNI bindings for on-device text and multimodal (MiniCPM-V) inference.
//
// Bound Kotlin object: core/.../llm/LlamaCppEngine.kt -> NativeLlama
//   llamaInit -> llamaLoadModel -> [llamaLoadVision] -> llamaGenerate / llamaGenerateVision -> llamaRelease

#include <jni.h>
#include <ggml-backend.h>
#include <llama.h>
#include <mtmd.h>
#include <mtmd-helper.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <string>
#include <thread>
#include <vector>

#if defined(__ANDROID__)
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "llama-jni", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "llama-jni", __VA_ARGS__)
#else
#define LOGI(...) do { fprintf(stderr, "[llama-jni] " __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#define LOGE(...) do { fprintf(stderr, "[llama-jni] " __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif

static JavaVM* g_jvm = nullptr;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    g_jvm = vm;
    return JNI_VERSION_1_6;
}

struct LlamaState {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    mtmd_context* mtmd_ctx = nullptr;
    llama_batch batch{};
    llama_sampler* sampler = nullptr;
    const llama_vocab* vocab = nullptr;
    uint32_t n_threads = 4;
    bool use_gpu = true;
    bool model_on_gpu = false;
    bool vision_on_gpu = false;
    std::string gpu_name;
    std::vector<llama_token> kv_tokens;
    std::atomic<bool> cancelled{false};
};

static bool has_gpu_backend(std::string* out_name = nullptr) {
    ggml_backend_dev_t dev = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_GPU);
    if (!dev) {
        dev = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_IGPU);
    }
    if (dev) {
        if (out_name) {
            const char* desc = ggml_backend_dev_description(dev);
            const char* name = ggml_backend_dev_name(dev);
            *out_name = (desc && desc[0]) ? std::string(desc) : (name ? std::string(name) : "GPU");
        }
        return true;
    }
    return false;
}

static constexpr int32_t BATCH_SIZE = 512;

static std::string jstring_to_string(JNIEnv* env, jstring jstr) {
    if (!jstr) return "";
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    std::string s = chars ? chars : "";
    if (chars) env->ReleaseStringUTFChars(jstr, chars);
    return s;
}

static bool is_valid_utf8(const char* string) {
    if (!string) return true;
    const auto* bytes = (const unsigned char*)string;
    int num;
    while (*bytes != 0x00) {
        if ((*bytes & 0x80) == 0x00) num = 1;
        else if ((*bytes & 0xE0) == 0xC0) num = 2;
        else if ((*bytes & 0xF0) == 0xE0) num = 3;
        else if ((*bytes & 0xF8) == 0xF0) num = 4;
        else return false;
        bytes += 1;
        for (int i = 1; i < num; ++i) {
            if ((*bytes & 0xC0) != 0x80) return false;
            bytes += 1;
        }
    }
    return true;
}

static void batch_clear(llama_batch& batch) { batch.n_tokens = 0; }

static void batch_add(llama_batch& batch, llama_token token, llama_pos pos, bool logits) {
    const int32_t i = batch.n_tokens++;
    batch.token[i] = token;
    batch.pos[i] = pos;
    batch.n_seq_id[i] = 1;
    batch.seq_id[i][0] = 0;
    batch.logits[i] = logits ? 1 : 0;
}

static void invoke_callback(JNIEnv* env, jobject callback, jmethodID onToken, const std::string& piece) {
    if (!callback || !onToken) return;
    jstring jpiece = env->NewStringUTF(piece.c_str());
    if (jpiece) {
        env->CallVoidMethod(callback, onToken, jpiece);
        env->DeleteLocalRef(jpiece);
    }
}

static void reset_sampler(LlamaState* state, jfloat temperature, jfloat topP) {
    if (state->sampler) llama_sampler_free(state->sampler);
    state->sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (state->vocab) {
        llama_sampler_chain_add(state->sampler, llama_sampler_init_penalties(llama_vocab_n_tokens(state->vocab), 64, 1.15f, 0.0f, 0.0f));
    }
    if (temperature <= 0.0f) {
        llama_sampler_chain_add(state->sampler, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(state->sampler, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(state->sampler, llama_sampler_init_top_p(topP, 1));
        llama_sampler_chain_add(state->sampler, llama_sampler_init_dist((uint32_t)time(nullptr)));
    }
}

static jstring run_decode_loop(
    JNIEnv* env,
    LlamaState* state,
    llama_pos n_past,
    jint maxTokens,
    jobject callback,
    jmethodID onToken,
    bool track_kv) {
    std::string full_text;
    std::string cached;
    char piece_buf[512];
    const auto t_gen_start = std::chrono::steady_clock::now();
    int32_t generated_tokens = 0;

    for (int32_t n = 0; n < maxTokens; ++n) {
        if (state->cancelled.load()) break;
        const llama_token id = llama_sampler_sample(state->sampler, state->ctx, -1);

        if (llama_vocab_is_eog(state->vocab, id)) {
            LOGI("EOG token %d, stop", id);
            break;
        }
        generated_tokens++;

        llama_sampler_accept(state->sampler, id);

        batch_clear(state->batch);
        batch_add(state->batch, id, n_past++, /*logits*/ true);
        if (llama_decode(state->ctx, state->batch) != 0) {
            LOGE("llama_decode failed on generated token");
            state->kv_tokens.clear();
            break;
        }
        if (track_kv) {
            state->kv_tokens.push_back(id);
        }

        const int32_t len = llama_token_to_piece(
            state->vocab, id, piece_buf, sizeof(piece_buf), /*lstrip*/ 0, /*special*/ false);
        if (len <= 0) continue;

        cached += std::string(piece_buf, len);
        if (is_valid_utf8(cached.c_str())) {
            full_text += cached;
            invoke_callback(env, callback, onToken, cached);
            if (env->ExceptionCheck()) return nullptr;
            cached.clear();
        }
    }
    if (!cached.empty()) {
        full_text += cached;
        invoke_callback(env, callback, onToken, cached);
        if (env->ExceptionCheck()) return nullptr;
    }

    const auto gen_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - t_gen_start).count();
    const double tps = gen_ms > 0 ? (generated_tokens * 1000.0 / (double)gen_ms) : 0.0;
    LOGI("decode done: tokens=%d time=%lldms (%.1f tok/s)", generated_tokens, (long long)gen_ms, tps);

    llama_sampler_reset(state->sampler);
    return env->NewStringUTF(full_text.c_str());
}

static jmethodID resolve_on_token(JNIEnv* env, jobject callback) {
    if (!callback) return nullptr;
    jclass cbClass = env->GetObjectClass(callback);
    jmethodID onToken = cbClass ? env->GetMethodID(cbClass, "onToken", "(Ljava/lang/String;)V") : nullptr;
    if (cbClass) env->DeleteLocalRef(cbClass);
    return onToken;
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_dev_ondevice_gemma_llm_NativeLlama_llamaInit(JNIEnv* /*env*/, jobject /*thiz*/) {
#if defined(__ANDROID__)
    // Mobile Adreno/Mali GPU drivers enforce a ~2-5s per-submit watchdog timeout.
    // Splitting large ViT/LLM Vulkan compute graphs into small submits avoids VK_ERROR_DEVICE_LOST.
    setenv("GGML_VK_MAX_NODES_PER_SUBMIT", "16", 0);
#endif
    llama_backend_init();
    auto* state = new LlamaState();
    return reinterpret_cast<jlong>(state);
}

JNIEXPORT void JNICALL
Java_dev_ondevice_gemma_llm_NativeLlama_llamaSetUseGpu(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jboolean enabled) {
    auto* state = reinterpret_cast<LlamaState*>(handle);
    if (state) state->use_gpu = (enabled == JNI_TRUE);
}

JNIEXPORT jstring JNICALL
Java_dev_ondevice_gemma_llm_NativeLlama_llamaBackendInfo(
    JNIEnv* env, jobject /*thiz*/, jlong handle) {
    auto* state = reinterpret_cast<LlamaState*>(handle);
    if (!state) return env->NewStringUTF("CPU");
    if (state->model_on_gpu || state->vision_on_gpu) {
        std::string info = "Vulkan GPU";
        if (!state->gpu_name.empty()) info += " (" + state->gpu_name + ")";
        return env->NewStringUTF(info.c_str());
    }
    return env->NewStringUTF("CPU (ARMv8.2 FP16)");
}

JNIEXPORT jboolean JNICALL
Java_dev_ondevice_gemma_llm_NativeLlama_llamaLoadModel(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jstring modelPath, jint nCtx) {
    auto* state = reinterpret_cast<LlamaState*>(handle);
    if (!state) return JNI_FALSE;

    const std::string path = jstring_to_string(env, modelPath);
    const bool gpu_available = state->use_gpu && has_gpu_backend(&state->gpu_name);
    LOGI("loading model: %s (want_gpu=%d gpu_available=%d gpu=%s)",
         path.c_str(), state->use_gpu ? 1 : 0, gpu_available ? 1 : 0, state->gpu_name.c_str());

    auto try_load = [&](bool try_gpu) -> bool {
        if (state->ctx) { llama_free(state->ctx); state->ctx = nullptr; }
        if (state->model) { llama_model_free(state->model); state->model = nullptr; }

        llama_model_params mparams = llama_model_default_params();
        mparams.n_gpu_layers = try_gpu ? 99 : 0;
        state->model = llama_model_load_from_file(path.c_str(), mparams);
        if (!state->model) {
            LOGE("load model failed (gpu=%d): %s", try_gpu ? 1 : 0, path.c_str());
            return false;
        }
        state->vocab = llama_model_get_vocab(state->model);
        if (!state->vocab) { LOGE("no vocab"); return false; }

        const int32_t n_ctx_train = llama_model_n_ctx_train(state->model);
        const int32_t n_ctx = std::min((int32_t)nCtx, n_ctx_train);

        llama_context_params cparams = llama_context_default_params();
        cparams.n_ctx = n_ctx;
        cparams.n_batch = BATCH_SIZE;
        cparams.n_ubatch = BATCH_SIZE;
        cparams.offload_kqv = try_gpu;
        cparams.op_offload = try_gpu;
        const unsigned int n_cores = std::max(1u, std::thread::hardware_concurrency());
        state->n_threads = std::min(n_cores, 6u);
        cparams.n_threads = (int32_t)state->n_threads;
        cparams.n_threads_batch = (int32_t)state->n_threads;
        state->ctx = llama_init_from_model(state->model, cparams);
        if (!state->ctx) {
            LOGE("init context failed (gpu=%d)", try_gpu ? 1 : 0);
            return false;
        }
        state->model_on_gpu = try_gpu;
        LOGI("model ready: ctx=%d train_ctx=%d threads=%u gpu=%d",
             n_ctx, n_ctx_train, state->n_threads, try_gpu ? 1 : 0);
        return true;
    };

    // Offload multimodal vision encoder (SigLIP FP16 ViT) to Vulkan GPU when available,
    // while keeping the compact 1B Q4_K LLM on ARMv8.2 FP16+DotProd CPU (15-21 tok/s) to
    // avoid Adreno Vulkan driver createComputePipeline bugs on quantized Q4_K shaders.
    const bool ok = try_load(false);
    if (!ok) return JNI_FALSE;

    state->batch = llama_batch_init(BATCH_SIZE, 0, 1);
    reset_sampler(state, 0.7f, 0.95f);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_dev_ondevice_gemma_llm_NativeLlama_llamaLoadVision(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jstring mmprojPath) {
    auto* state = reinterpret_cast<LlamaState*>(handle);
    if (!state || !state->model) {
        LOGE("llamaLoadVision called before model loaded");
        return JNI_FALSE;
    }

    if (state->mtmd_ctx) {
        mtmd_free(state->mtmd_ctx);
        state->mtmd_ctx = nullptr;
    }

    const std::string path = jstring_to_string(env, mmprojPath);
    if (path.empty()) return JNI_FALSE;
    const bool gpu_available = state->use_gpu && has_gpu_backend(&state->gpu_name);
    LOGI("loading vision mmproj: %s (gpu_available=%d)", path.c_str(), gpu_available ? 1 : 0);

    auto try_vision = [&](bool try_gpu) -> bool {
        mtmd_context_params vparams = mtmd_context_params_default();
        vparams.use_gpu = try_gpu;
        vparams.print_timings = false;
        vparams.n_threads = (int)state->n_threads;
        vparams.media_marker = mtmd_default_marker();
        vparams.warmup = false;
        state->mtmd_ctx = mtmd_init_from_file(path.c_str(), state->model, vparams);
        if (!state->mtmd_ctx) {
            LOGE("mtmd_init_from_file failed (gpu=%d): %s", try_gpu ? 1 : 0, path.c_str());
            return false;
        }
        state->vision_on_gpu = try_gpu;
        return true;
    };

    bool ok = false;
    if (gpu_available) {
        ok = try_vision(true);
        if (!ok) LOGI("GPU vision init failed, falling back to CPU");
    }
    if (!ok) {
        ok = try_vision(false);
    }
    if (!ok || !state->mtmd_ctx) return JNI_FALSE;

    if (!mtmd_support_vision(state->mtmd_ctx)) {
        LOGE("mmproj does not support vision: %s", path.c_str());
        mtmd_free(state->mtmd_ctx);
        state->mtmd_ctx = nullptr;
        state->vision_on_gpu = false;
        return JNI_FALSE;
    }
    LOGI("vision projector ready: marker=%s gpu=%d", mtmd_get_marker(state->mtmd_ctx), state->vision_on_gpu ? 1 : 0);
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_dev_ondevice_gemma_llm_NativeLlama_llamaGenerate(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jprompt,
    jfloat temperature, jfloat topP, jint maxTokens, jobject callback) {
    auto* state = reinterpret_cast<LlamaState*>(handle);
    if (!state || !state->ctx) return env->NewStringUTF("");

    state->cancelled.store(false);
    const std::string prompt = jstring_to_string(env, jprompt);
    reset_sampler(state, temperature, topP);

    std::vector<llama_token> tokens(llama_vocab_n_tokens(state->vocab));
    const int32_t n_tokens = llama_tokenize(
        state->vocab, prompt.c_str(), (int32_t)prompt.size(),
        tokens.data(), (int32_t)tokens.size(), /*add_special*/ true, /*parse_special*/ true);
    if (n_tokens <= 0) { LOGE("tokenize failed"); return env->NewStringUTF(""); }
    tokens.resize(n_tokens);

    jmethodID onToken = resolve_on_token(env, callback);
    if (!onToken) { LOGE("onToken method not found"); return env->NewStringUTF(""); }

    const int32_t n_ctx = llama_n_ctx(state->ctx);
    if (maxTokens < 1 || n_tokens + maxTokens > n_ctx) {
        jclass error = env->FindClass("java/lang/IllegalArgumentException");
        env->ThrowNew(error, "Prompt plus output budget exceeds model context; start a shorter conversation");
        return nullptr;
    }

    int32_t n_keep = 0;
    const int32_t max_keep = std::min((int32_t)state->kv_tokens.size(), n_tokens - 1);
    while (n_keep < max_keep && state->kv_tokens[n_keep] == tokens[n_keep]) {
        ++n_keep;
    }
    if (n_keep > 0) {
        if (!llama_memory_seq_rm(llama_get_memory(state->ctx), 0, n_keep, -1)) {
            n_keep = 0;
            llama_memory_clear(llama_get_memory(state->ctx), false);
            state->kv_tokens.clear();
        } else {
            state->kv_tokens.resize(n_keep);
        }
    } else {
        llama_memory_clear(llama_get_memory(state->ctx), false);
        state->kv_tokens.clear();
    }

    llama_pos n_past = n_keep;
    const auto t_prefill_start = std::chrono::steady_clock::now();
    for (int32_t i = n_keep; i < n_tokens; i += BATCH_SIZE) {
        if (state->cancelled.load()) return env->NewStringUTF("");
        const int32_t chunk = std::min(BATCH_SIZE, n_tokens - i);
        batch_clear(state->batch);
        for (int32_t j = 0; j < chunk; ++j) {
            const bool want_logits = (i + j == n_tokens - 1);
            batch_add(state->batch, tokens[i + j], n_past++, want_logits);
        }
        if (llama_decode(state->ctx, state->batch) != 0) {
            LOGE("llama_decode failed on prompt chunk");
            llama_memory_clear(llama_get_memory(state->ctx), false);
            state->kv_tokens.clear();
            return env->NewStringUTF("");
        }
        for (int32_t j = 0; j < chunk; ++j) {
            state->kv_tokens.push_back(tokens[i + j]);
        }
    }
    const auto prefill_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - t_prefill_start).count();
    LOGI("prompt tokens: %d (kv_reused=%d, eval=%d, prefill=%lldms)",
         n_tokens, n_keep, n_tokens - n_keep, (long long)prefill_ms);

    return run_decode_loop(env, state, n_past, maxTokens, callback, onToken, /*track_kv*/ true);
}

JNIEXPORT jstring JNICALL
Java_dev_ondevice_gemma_llm_NativeLlama_llamaGenerateVision(
    JNIEnv* env, jobject thiz, jlong handle, jstring jprompt, jobjectArray jimagePaths,
    jfloat temperature, jfloat topP, jint maxTokens, jobject callback) {
    auto* state = reinterpret_cast<LlamaState*>(handle);
    if (!state || !state->ctx) return env->NewStringUTF("");

    const jsize n_images = jimagePaths ? env->GetArrayLength(jimagePaths) : 0;
    if (n_images == 0 || !state->mtmd_ctx) {
        return Java_dev_ondevice_gemma_llm_NativeLlama_llamaGenerate(
            env, thiz, handle, jprompt, temperature, topP, maxTokens, callback);
    }

    state->cancelled.store(false);
    const std::string prompt = jstring_to_string(env, jprompt);
    reset_sampler(state, temperature, topP);

    jmethodID onToken = resolve_on_token(env, callback);
    if (!onToken) { LOGE("onToken method not found"); return env->NewStringUTF(""); }

    mtmd::bitmaps bitmaps;
    bitmaps.entries.reserve((size_t)n_images);
    mtmd_helper_init_opt opt = mtmd_helper_init_opt_default();
    for (jsize i = 0; i < n_images; ++i) {
        auto jpath = (jstring)env->GetObjectArrayElement(jimagePaths, i);
        const std::string imgPath = jstring_to_string(env, jpath);
        if (jpath) env->DeleteLocalRef(jpath);
        mtmd_helper_bitmap_wrapper wrapped = mtmd_helper_bitmap_init_from_file(
            state->mtmd_ctx, imgPath.c_str(), /*placeholder*/ false, opt);
        if (!wrapped.bitmap) {
            LOGE("failed to load image bitmap: %s", imgPath.c_str());
            jclass error = env->FindClass("java/lang/IllegalStateException");
            env->ThrowNew(error, "Failed to decode screenshot image for local vision model");
            return nullptr;
        }
        bitmaps.entries.emplace_back(wrapped.bitmap);
    }

    auto bitmap_ptrs = bitmaps.c_ptr();
    mtmd_input_text inp_text{};
    inp_text.text = prompt.c_str();
    inp_text.text_len = prompt.size();
    inp_text.add_special = true;
    inp_text.parse_special = true;

    mtmd::input_chunks chunks(mtmd_input_chunks_init());
    const int32_t tok_res = mtmd_tokenize(
        state->mtmd_ctx, chunks.ptr.get(), &inp_text, bitmap_ptrs.data(), bitmap_ptrs.size());
    if (tok_res != 0) {
        LOGE("mtmd_tokenize failed: code=%d", tok_res);
        jclass error = env->FindClass("java/lang/IllegalStateException");
        env->ThrowNew(error, "Multimodal tokenization failed; check prompt media markers and image count");
        return nullptr;
    }

    const size_t prompt_tokens = mtmd_helper_get_n_tokens(chunks.ptr.get());
    const int32_t n_ctx = llama_n_ctx(state->ctx);
    LOGI("vision prompt tokens: %zu (n_ctx=%d)", prompt_tokens, n_ctx);
    if (maxTokens < 1 || (int32_t)prompt_tokens + maxTokens > n_ctx) {
        jclass error = env->FindClass("java/lang/IllegalArgumentException");
        env->ThrowNew(error, "Vision prompt plus output budget exceeds model context window");
        return nullptr;
    }

    llama_memory_clear(llama_get_memory(state->ctx), false);
    state->kv_tokens.clear();
    llama_pos n_past = 0;
    const auto t_eval_start = std::chrono::steady_clock::now();
    int32_t eval_res = -1;
    try {
        eval_res = mtmd_helper_eval_chunks(
            state->mtmd_ctx,
            state->ctx,
            chunks.ptr.get(),
            n_past,
            /*seq_id*/ 0,
            BATCH_SIZE,
            /*logits_last*/ true,
            &n_past);
    } catch (const std::exception& ex) {
        LOGE("mtmd_helper_eval_chunks threw exception (gpu=%d): %s", state->vision_on_gpu ? 1 : 0, ex.what());
        eval_res = -1;
    }
    const auto eval_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - t_eval_start).count();
    LOGI("vision eval_chunks done: n_past=%d time=%lldms gpu=%d res=%d",
         (int)n_past, (long long)eval_ms, state->vision_on_gpu ? 1 : 0, eval_res);
    if (eval_res != 0) {
        LOGE("mtmd_helper_eval_chunks failed: code=%d", eval_res);
        return env->NewStringUTF("");
    }

    return run_decode_loop(env, state, n_past, maxTokens, callback, onToken, /*track_kv*/ false);
}

JNIEXPORT void JNICALL
Java_dev_ondevice_gemma_llm_NativeLlama_llamaCancel(JNIEnv*, jobject, jlong handle) {
    auto* state = reinterpret_cast<LlamaState*>(handle);
    if (state) state->cancelled.store(true);
}

JNIEXPORT void JNICALL
Java_dev_ondevice_gemma_llm_NativeLlama_llamaRelease(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* state = reinterpret_cast<LlamaState*>(handle);
    if (!state) return;
    if (state->mtmd_ctx) mtmd_free(state->mtmd_ctx);
    if (state->sampler) llama_sampler_free(state->sampler);
    llama_batch_free(state->batch);
    if (state->ctx) llama_free(state->ctx);
    if (state->model) llama_model_free(state->model);
    llama_backend_free();
    delete state;
}

} // extern "C"
