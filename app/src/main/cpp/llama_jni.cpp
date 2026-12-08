// Puente JNI entre Kotlin y llama.cpp.
//
// Principios de diseño:
//  * NINGUNA excepción C++ cruza la frontera JNI (todo va en try/catch).
//  * Los errores se devuelven como códigos / texto en español (nativeLastError).
//  * La generación es detenible en cualquier momento (flag atómico + callback).
//  * Los tokens se entregan como bytes crudos: Kotlin reensambla el UTF-8
//    (un carácter puede venir partido entre tokens y NewStringUTF lo rompería).
#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

#define TAG "NemoJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

// Códigos de retorno de nativeGenerate (deben coincidir con LlmEngine.kt)
constexpr jint RC_EOS = 0;         // el modelo terminó
constexpr jint RC_STOPPED = 1;     // detenido por el usuario
constexpr jint RC_MAX_TOKENS = 2;  // límite de tokens alcanzado
constexpr jint RC_CTX_FULL = 3;    // contexto agotado durante la generación
constexpr jint RC_ERROR = -1;      // error (ver nativeLastError)
constexpr jint RC_TOO_LONG = -2;   // el último mensaje no cabe en el contexto

std::mutex g_err_mutex;
std::string g_last_error;

void set_error(const std::string &msg) {
    std::lock_guard<std::mutex> lock(g_err_mutex);
    g_last_error = msg;
    LOGE("%s", msg.c_str());
}

struct Engine {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    const llama_vocab *vocab = nullptr;
    int n_ctx = 0;
    int n_batch = 512;
    std::atomic<bool> stop{false};
    // Tokens que hay ahora mismo en la caché KV (prompt + respuesta ya decodificados).
    // Permite reutilizar el prefijo común entre turnos y no reprocesar toda la conversación.
    std::vector<llama_token> cached;
};

using Msgs = std::vector<std::pair<std::string, std::string>>;

std::string jstr(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string r = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return r;
}

std::string trim_ws(const std::string &s) {
    size_t a = 0, b = s.size();
    while (a < b && isspace((unsigned char)s[a])) ++a;
    while (b > a && isspace((unsigned char)s[b - 1])) --b;
    return s.substr(a, b - a);
}

// Familia Gemma 4 (Nemotron 3.5 Bolt incluido): turnos <|turn>rol\n…<turn|>\n, razonamiento desactivado.
// llama_chat_apply_template no entiende esta plantilla Jinja, así que se reproduce a mano
// (equivale a renderizarla con enable_thinking=false y sin herramientas).
std::string format_gemma4(const std::vector<llama_chat_message> &cm) {
    std::string out = "<bos>";
    size_t i = 0;
    if (!cm.empty() && std::string(cm[0].role) == "system") {
        out += "<|turn>system\n" + trim_ws(cm[0].content) + "<turn|>\n";
        i = 1;
    }
    for (; i < cm.size(); ++i) {
        std::string role = cm[i].role;
        if (role == "assistant") role = "model";
        out += "<|turn>" + role + "\n" + trim_ws(cm[i].content) + "<turn|>\n";
    }
    out += "<|turn>model\n";
    return out;
}

// Formato de chat: plantilla del propio modelo; si no es reconocida, ChatML.
std::string build_prompt(Engine *e, const Msgs &msgs, size_t first, bool keep_system) {
    std::vector<llama_chat_message> cm;
    if (keep_system && !msgs.empty() && msgs[0].first == "system")
        cm.push_back({"system", msgs[0].second.c_str()});
    for (size_t i = first; i < msgs.size(); ++i) {
        if (msgs[i].first == "system") continue;
        cm.push_back({msgs[i].first.c_str(), msgs[i].second.c_str()});
    }

    const char *tmpl = llama_model_chat_template(e->model, nullptr);
    if (tmpl && strstr(tmpl, "<|turn>") && strstr(tmpl, "<turn|>")) return format_gemma4(cm);
    if (tmpl) {
        std::vector<char> buf(std::max<size_t>(4096, msgs.size() * 512));
        int32_t n = llama_chat_apply_template(tmpl, cm.data(), cm.size(), true, buf.data(), (int32_t)buf.size());
        if (n > (int32_t)buf.size()) {
            buf.resize(n);
            n = llama_chat_apply_template(tmpl, cm.data(), cm.size(), true, buf.data(), (int32_t)buf.size());
        }
        if (n > 0) return std::string(buf.data(), n);
    }
    // Fallback ChatML
    std::string out;
    for (auto &m : cm) {
        out += "<|im_start|>";
        out += m.role;
        out += "\n";
        out += m.content;
        out += "<|im_end|>\n";
    }
    out += "<|im_start|>assistant\n";
    return out;
}

bool tokenize(Engine *e, const std::string &text, std::vector<llama_token> &out) {
    // parse_special=true: los marcadores de la plantilla (<|im_start|>…) deben ser tokens especiales.
    int n = -llama_tokenize(e->vocab, text.c_str(), (int32_t)text.size(), nullptr, 0, false, true);
    if (n <= 0) { out.clear(); return n == 0; }
    out.resize(n);
    int r = llama_tokenize(e->vocab, text.c_str(), (int32_t)text.size(), out.data(), n, false, true);
    if (r < 0) return false;
    out.resize(r);
    return true;
}

// Procesa toks[from..] y lo va anotando en e->cached (así la caché siempre es coherente,
// incluso si el usuario detiene la generación a mitad del prompt).
bool decode_chunked(Engine *e, const std::vector<llama_token> &toks, size_t from) {
    for (size_t i = from; i < toks.size(); i += e->n_batch) {
        if (e->stop.load()) return true;
        int n = (int)std::min<size_t>(e->n_batch, toks.size() - i);
        llama_batch b = llama_batch_get_one(const_cast<llama_token *>(toks.data()) + i, n);
        if (llama_decode(e->ctx, b) != 0) return false;
        e->cached.insert(e->cached.end(), toks.begin() + i, toks.begin() + i + n);
    }
    return true;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_nemochat_app_llm_NativeLlama_nativeLoad(JNIEnv *env, jobject, jstring jpath, jint n_ctx, jint n_threads) {
    try {
        static std::once_flag once;
        std::call_once(once, [] { llama_backend_init(); });

        std::string path = jstr(env, jpath);
        llama_model_params mp = llama_model_default_params();
        // La carga por mmap (pesos paginados desde disco, menos RAM residente) es el modo por defecto.
        mp.n_gpu_layers = 0;

        llama_model *model = llama_model_load_from_file(path.c_str(), mp);
        if (!model) {
            set_error("No se pudo cargar el modelo. El archivo puede estar dañado, incompleto o usar una "
                      "arquitectura que esta versión de llama.cpp aún no soporta.");
            return 0;
        }

        llama_context_params cp = llama_context_default_params();
        cp.n_ctx = (uint32_t)n_ctx;
        cp.n_batch = 512;
        cp.n_ubatch = 512;
        cp.n_threads = n_threads;
        cp.n_threads_batch = n_threads;

        llama_context *ctx = llama_init_from_model(model, cp);
        if (!ctx) {
            llama_model_free(model);
            set_error("No hay memoria suficiente para crear el contexto de " + std::to_string(n_ctx) +
                      " tokens. Reduce el contexto máximo en Configuración.");
            return 0;
        }

        auto *e = new Engine();
        e->model = model;
        e->ctx = ctx;
        e->vocab = llama_model_get_vocab(model);
        e->n_ctx = (int)llama_n_ctx(ctx);
        LOGI("Modelo cargado. n_ctx=%d threads=%d", e->n_ctx, n_threads);
        return reinterpret_cast<jlong>(e);
    } catch (const std::exception &ex) {
        set_error(std::string("Error al cargar el modelo: ") + ex.what());
    } catch (...) {
        set_error("Error desconocido al cargar el modelo.");
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_nemochat_app_llm_NativeLlama_nativeGenerate(JNIEnv *env, jobject, jlong handle, jobjectArray jroles,
                                                    jobjectArray jcontents, jint max_tokens, jfloat temp,
                                                    jfloat top_p, jint top_k, jobject sink) {
    auto *e = reinterpret_cast<Engine *>(handle);
    if (!e) { set_error("El modelo no está cargado."); return RC_ERROR; }
    llama_sampler *smpl = nullptr;
    try {
        e->stop.store(false);

        // 1) Mensajes
        Msgs msgs;
        jsize count = env->GetArrayLength(jroles);
        for (jsize i = 0; i < count; ++i) {
            auto r = (jstring)env->GetObjectArrayElement(jroles, i);
            auto c = (jstring)env->GetObjectArrayElement(jcontents, i);
            msgs.emplace_back(jstr(env, r), jstr(env, c));
            env->DeleteLocalRef(r);
            env->DeleteLocalRef(c);
        }
        if (msgs.empty()) { set_error("No hay mensajes que procesar."); return RC_ERROR; }

        // 2) Recorta el historial más antiguo hasta que quepa en el contexto
        const int reserve = std::min<int>(max_tokens, e->n_ctx / 2) + 8;
        const int budget = e->n_ctx - reserve;
        bool has_sys = msgs[0].first == "system";
        size_t first = has_sys ? 1 : 0;
        std::vector<llama_token> toks;
        while (true) {
            std::string prompt = build_prompt(e, msgs, first, has_sys);
            if (!tokenize(e, prompt, toks)) { set_error("Fallo al tokenizar el texto."); return RC_ERROR; }
            if (llama_vocab_get_add_bos(e->vocab) && (toks.empty() || toks[0] != llama_vocab_bos(e->vocab)) &&
                prompt.find("<|im_start|>") == 0) {
                toks.insert(toks.begin(), llama_vocab_bos(e->vocab));
            }
            if ((int)toks.size() <= budget) break;
            if (first + 1 >= msgs.size()) {          // solo queda el último mensaje
                if (has_sys) { has_sys = false; continue; }  // prueba sin system prompt
                return RC_TOO_LONG;
            }
            ++first;                                  // descarta el mensaje más antiguo
        }

        // 3) Sampler
        llama_sampler_chain_params sp = llama_sampler_chain_default_params();
        smpl = llama_sampler_chain_init(sp);
        if (temp <= 0.0f) {
            llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
        } else {
            if (top_k > 0) llama_sampler_chain_add(smpl, llama_sampler_init_top_k(top_k));
            if (top_p < 1.0f) llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p, 1));
            llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp));
            llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
        }

        if (toks.empty()) { llama_sampler_free(smpl); set_error("El mensaje está vacío."); return RC_ERROR; }

        // 4) Reutiliza el prefijo que ya está en la caché KV y procesa solo lo nuevo.
        //    Si el modelo no permite recortar la caché, se reinicia entera (comportamiento seguro).
        llama_memory_t mem = llama_get_memory(e->ctx);
        size_t common = 0;
        const size_t lim = std::min(e->cached.size(), toks.size());
        while (common < lim && e->cached[common] == toks[common]) ++common;
        if (common >= toks.size()) common = toks.size() - 1;   // al menos 1 token para obtener logits
        if (common > 0 && !llama_memory_seq_rm(mem, 0, (llama_pos)common, -1)) common = 0;
        if (common == 0) llama_memory_clear(mem, true);
        e->cached.resize(common);
        LOGI("Prompt: %zu tokens, %zu reutilizados de la caché", toks.size(), common);

        if (!decode_chunked(e, toks, common)) {
            e->cached.clear();
            llama_memory_clear(mem, true);
            set_error("Error al procesar el mensaje (posible falta de memoria). Prueba con un contexto menor.");
            llama_sampler_free(smpl);
            return RC_ERROR;
        }

        // 5) Bucle de generación
        jclass sink_cls = env->GetObjectClass(sink);
        jmethodID on_token = env->GetMethodID(sink_cls, "onToken", "([B)Z");
        if (!on_token) { llama_sampler_free(smpl); set_error("Callback inválido."); return RC_ERROR; }

        jint rc = RC_MAX_TOKENS;
        int n_pos = (int)toks.size();
        char piece[256];
        for (int i = 0; i < max_tokens; ++i) {
            if (e->stop.load()) { rc = RC_STOPPED; break; }
            if (n_pos + 1 >= e->n_ctx) { rc = RC_CTX_FULL; break; }

            llama_token tok = llama_sampler_sample(smpl, e->ctx, -1);
            if (llama_vocab_is_eog(e->vocab, tok)) { rc = RC_EOS; break; }

            int n = llama_token_to_piece(e->vocab, tok, piece, sizeof(piece), 0, true);
            // Fin de turno de la familia Gemma 4 (por si el vocabulario no lo marca como EOG)
            if (n >= 7 && (memcmp(piece, "<turn|>", 7) == 0 || memcmp(piece, "<|turn>", 7) == 0)) { rc = RC_EOS; break; }
            if (n > 0) {
                jbyteArray arr = env->NewByteArray(n);
                env->SetByteArrayRegion(arr, 0, n, reinterpret_cast<const jbyte *>(piece));
                jboolean cont = env->CallBooleanMethod(sink, on_token, arr);
                env->DeleteLocalRef(arr);
                if (env->ExceptionCheck()) { env->ExceptionClear(); rc = RC_STOPPED; break; }
                if (!cont) { rc = RC_STOPPED; break; }
            }

            llama_batch b = llama_batch_get_one(&tok, 1);
            if (llama_decode(e->ctx, b) != 0) {
                e->cached.clear();
                llama_memory_clear(mem, true);
                set_error("Error durante la generación (posible falta de memoria).");
                rc = RC_ERROR;
                break;
            }
            e->cached.push_back(tok);   // solo los tokens ya decodificados forman parte de la caché
            ++n_pos;
        }
        llama_sampler_free(smpl);
        return rc;
    } catch (const std::exception &ex) {
        set_error(std::string("Error de inferencia: ") + ex.what());
    } catch (...) {
        set_error("Error de inferencia desconocido.");
    }
    if (smpl) llama_sampler_free(smpl);
    return RC_ERROR;
}

JNIEXPORT void JNICALL
Java_com_nemochat_app_llm_NativeLlama_nativeStop(JNIEnv *, jobject, jlong handle) {
    if (auto *e = reinterpret_cast<Engine *>(handle)) e->stop.store(true);
}

JNIEXPORT void JNICALL
Java_com_nemochat_app_llm_NativeLlama_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto *e = reinterpret_cast<Engine *>(handle);
    if (!e) return;
    try {
        if (e->ctx) llama_free(e->ctx);
        if (e->model) llama_model_free(e->model);
    } catch (...) {}
    delete e;
}

JNIEXPORT jstring JNICALL
Java_com_nemochat_app_llm_NativeLlama_nativeLastError(JNIEnv *env, jobject) {
    std::lock_guard<std::mutex> lock(g_err_mutex);
    return env->NewStringUTF(g_last_error.c_str());  // mensajes en español: UTF-8 válido
}

}  // extern "C"
