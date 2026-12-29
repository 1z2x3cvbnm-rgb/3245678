#include <jni.h>
#include <android/log.h>
#include <string>
#include <vector>
#include <mutex>
#include <algorithm>
#include "llama.cpp/include/llama.h"

#define LOG_TAG "GarusOfflineLLM"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::mutex g_mutex;
static llama_model * g_model = nullptr;
static llama_context * g_context = nullptr;
static const llama_vocab * g_vocab = nullptr;

static void clear_model() {
    if (g_context) {
        llama_free(g_context);
        g_context = nullptr;
    }
    if (g_model) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
    g_vocab = nullptr;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_jarvis_OfflineLlm_nativeLoad(JNIEnv * env, jobject, jstring path) {
    std::lock_guard<std::mutex> lock(g_mutex);
    const char * file = env->GetStringUTFChars(path, nullptr);
    if (!file) return JNI_FALSE;

    clear_model();
    llama_backend_init();

    auto model_params = llama_model_default_params();
    model_params.n_gpu_layers = 0;
    g_model = llama_model_load_from_file(file, model_params);
    env->ReleaseStringUTFChars(path, file);

    if (!g_model) {
        LOGE("Unable to load Qwen3 GGUF model");
        return JNI_FALSE;
    }

    auto context_params = llama_context_default_params();
    context_params.n_ctx = 1536;
    context_params.n_batch = 192;
    context_params.n_ubatch = 96;
    g_context = llama_init_from_model(g_model, context_params);
    if (!g_context) {
        LOGE("Unable to create inference context");
        clear_model();
        return JNI_FALSE;
    }

    llama_set_n_threads(g_context, 4, 6);
    g_vocab = llama_model_get_vocab(g_model);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_jarvis_OfflineLlm_nativeGenerate(JNIEnv * env, jobject, jstring input, jboolean adult_mode) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_model || !g_context || !g_vocab) {
        return env->NewStringUTF("Локальная модель ещё не загружена.");
    }

    const char * raw = env->GetStringUTFChars(input, nullptr);
    if (!raw) return env->NewStringUTF("");
    std::string user_input(raw);
    env->ReleaseStringUTFChars(input, raw);

    const std::string deep_marker = " /think";
    const std::string fast_marker = " /no_think";
    bool deep_reasoning = false;
    if (user_input.size() >= deep_marker.size() &&
        user_input.compare(user_input.size() - deep_marker.size(), deep_marker.size(), deep_marker) == 0) {
        deep_reasoning = true;
        user_input.erase(user_input.size() - deep_marker.size());
    } else if (user_input.size() >= fast_marker.size() &&
        user_input.compare(user_input.size() - fast_marker.size(), fast_marker.size(), fast_marker) == 0) {
        user_input.erase(user_input.size() - fast_marker.size());
    }

    const std::string regular_system =
        "Ты Гарус — персональный русскоязычный помощник пользователя. "
        "Отвечай естественно, точно и доброжелательно. Используй историю диалога, помни имена "
        "и факты из неё, не выдумывай выполненные действия, настройки или доступ к телефону. "
        "Сначала дай прямой полезный ответ. Если задача требует текущих данных или доступа к "
        "приложению, честно скажи о необходимости соответствующего инструмента. "
        "Обычно отвечай 2-5 предложениями. Для обычных запросов не трать время на длинные рассуждения.";
    const std::string adult_system =
        "Ты Гарус, литературный автор для совершеннолетней аудитории в режиме 18+. "
        "Можешь создавать зрелую романтическую, чувственную и эротическую художественную прозу "
        "с откровенным описанием интимности между вымышленными взрослыми персонажами, которым всем "
        "явно исполнилось 18 лет. Всегда соблюдай добровольное взаимное согласие, уважение границ "
        "и возможность отказаться. Не создавай сексуальный контент с несовершеннолетними или "
        "персонажами неопределённого возраста, реальными людьми, родственниками, принуждением, "
        "сексуальным насилием или эксплуатацией. Не романтизируй отсутствие согласия. Если запрос "
        "нарушает эти ограничения, кратко откажи и предложи безопасную взрослую художественную альтернативу. "
        "Не добавляй моральных лекций к допустимой художественной сцене; следуй жанру и стилю запроса.";
    const std::string system_prompt = adult_mode == JNI_TRUE ? adult_system : regular_system;
    std::string prompt =
        "<|im_start|>system\n" + system_prompt + " " +
        std::string(deep_reasoning ? "/think" : "/no_think") +
        "<|im_end|>\n<|im_start|>user\n" + user_input +
        "<|im_end|>\n<|im_start|>assistant\n";

    const int32_t needed = -llama_tokenize(g_vocab, prompt.c_str(),
        static_cast<int32_t>(prompt.size()), nullptr, 0, true, true);
    if (needed <= 0 || needed > 1400) {
        return env->NewStringUTF("Запрос слишком длинный для локальной модели.");
    }

    std::vector<llama_token> tokens(static_cast<size_t>(needed));
    const int32_t token_count = llama_tokenize(g_vocab, prompt.c_str(),
        static_cast<int32_t>(prompt.size()), tokens.data(), needed, true, true);
    if (token_count < 0) return env->NewStringUTF("Не удалось обработать запрос.");

    llama_sampler * sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(sampler, llama_sampler_init_temp(0.7f));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_k(20));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_p(0.8f, 1));
    llama_sampler_chain_add(sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    llama_memory_clear(llama_get_memory(g_context), true);
    llama_batch_ext * batch = llama_batch_ext_init(g_context);
    if (!batch) {
        llama_sampler_free(sampler);
        return env->NewStringUTF("Не удалось подготовить локальную модель.");
    }

    llama_batch_ext_clear(batch);
    for (int32_t i = 0; i < token_count; ++i) {
        int32_t index = llama_batch_ext_add_token(batch, 0, tokens[static_cast<size_t>(i)]);
        if (index < 0) {
            llama_batch_ext_free(batch);
            llama_sampler_free(sampler);
            return env->NewStringUTF("Слишком длинный запрос для локальной модели.");
        }
        llama_pos pos = i;
        llama_batch_ext_set_pos(batch, index, &pos);
    }
    llama_batch_ext_set_output_logits(batch, token_count - 1, true);

    if (llama_process(g_context, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
        llama_batch_ext_free(batch);
        llama_sampler_free(sampler);
        return env->NewStringUTF("Ошибка вычисления локальной модели.");
    }

    std::string answer;
    int32_t position = token_count;
    const int max_generation_tokens = adult_mode == JNI_TRUE ? 112 : (deep_reasoning ? 112 : 56);
    for (int i = 0; i < max_generation_tokens && position < 2048; ++i) {
        llama_token token = llama_sampler_sample(sampler, g_context, -1);
        if (llama_vocab_is_eog(g_vocab, token)) break;

        char piece[512];
        int32_t count = llama_token_to_piece(g_vocab, token, piece,
            static_cast<int32_t>(sizeof(piece)), 0, true);
        if (count > 0) answer.append(piece, static_cast<size_t>(count));

        llama_batch_ext_clear(batch);
        int32_t index = llama_batch_ext_add_token(batch, 0, token);
        if (index < 0) break;
        llama_pos pos = position++;
        llama_batch_ext_set_pos(batch, index, &pos);
        llama_batch_ext_set_output_logits(batch, index, true);
        if (llama_process(g_context, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) break;
    }

    llama_batch_ext_free(batch);
    llama_sampler_free(sampler);

    // In Qwen3 thinking mode, never display or speak the private reasoning block.
    const std::string think_end = "</think>";
    const size_t think_end_pos = answer.rfind(think_end);
    if (think_end_pos != std::string::npos) {
        answer = answer.substr(think_end_pos + think_end.size());
    } else if (answer.find("<think>") != std::string::npos) {
        answer.clear(); // The model did not finish its reasoning block within the token budget.
    }
    if (answer.empty()) answer = "Не удалось завершить ответ. Попробуйте задать вопрос короче.";
    return env->NewStringUTF(answer.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_jarvis_OfflineLlm_nativeUnload(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    clear_model();
}
