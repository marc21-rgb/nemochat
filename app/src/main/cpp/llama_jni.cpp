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
#include <unistd.h>
#include <fcntl.h>
#include <thread>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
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
    // Grupo de hilos propio (prioridad alta, espera activa y, si se puede, fijado a los núcleos rápidos).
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
// Si el prompt nuevo es largo (más de un bloque) avisa del progreso a Kotlin con un mensaje especial:
// bytes 0x00 0x01 'P' seguidos de "hecho/total".
bool decode_chunked(Engine *e, const std::vector<llama_token> &toks, size_t from, JNIEnv *env, jobject sink, jmethodID on_token) {
    const size_t total = toks.size();
    const bool report = sink && on_token && total - from > (size_t)e->n_batch;
    for (size_t i = from; i < toks.size(); i += e->n_batch) {
        if (e->stop.load()) return true;
        int n = (int)std::min<size_t>(e->n_batch, toks.size() - i);
        llama_batch b = llama_batch_get_one(const_cast<llama_token *>(toks.data()) + i, n);
        if (llama_decode(e->ctx, b) != 0) return false;
        e->cached.insert(e->cached.end(), toks.begin() + i, toks.begin() + i + n);
        if (report) {
            std::string m;
            m.push_back('\0'); m.push_back('\1'); m.push_back('P');
            m += std::to_string(i + (size_t)n) + "/" + std::to_string(total);
            jbyteArray ja = env->NewByteArray((jsize)m.size());
            env->SetByteArrayRegion(ja, 0, (jsize)m.size(), reinterpret_cast<const jbyte *>(m.data()));
            jboolean cont = env->CallBooleanMethod(sink, on_token, ja);
            env->DeleteLocalRef(ja);
            if (env->ExceptionCheck()) { env->ExceptionClear(); e->stop.store(true); }
            else if (!cont) e->stop.store(true);
        }
    }
    return true;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_nemochat_app_llm_NativeLlama_nativeLoad(JNIEnv *env, jobject, jstring jpath, jint n_ctx, jint n_threads,
                                                 jstring jlib_dir) {
    try {
        // Carga las variantes de CPU (.so) y elige la mejor para este procesador; después inicia llama.
        static std::once_flag once;
        std::string lib_dir = jstr(env, jlib_dir);
        std::call_once(once, [&] {
            if (!lib_dir.empty()) ggml_backend_load_all_from_path(lib_dir.c_str());
            llama_backend_init();
        });
        ggml_backend_dev_t cpu_dev = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);
        if (!cpu_dev) {
            set_error("No se encontró el motor de CPU para este dispositivo (se necesita un procesador ARM de 64 bits).");
            return 0;
        }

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
                                                    jfloat top_p, jint top_k, jfloat repeat_pen, jint think_budget, jobject sink) {
    auto *e = reinterpret_cast<Engine *>(handle);
    if (!e) { set_error("El modelo no está cargado."); return RC_ERROR; }
    llama_sampler *smpl = nullptr;
    try {
        e->stop.store(false);
        if (max_tokens <= 0) max_tokens = 1 << 30;   // sin límite: termina el modelo o se llena el contexto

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
        bool prompt_in_think = false;   // la plantilla ya abrió <think> en el prompt
        while (true) {
            std::string prompt = build_prompt(e, msgs, first, has_sys);
            if (!tokenize(e, prompt, toks)) { set_error("Fallo al tokenizar el texto."); return RC_ERROR; }
            if (llama_vocab_get_add_bos(e->vocab) && (toks.empty() || toks[0] != llama_vocab_bos(e->vocab)) &&
                prompt.find("<|im_start|>") == 0) {
                toks.insert(toks.begin(), llama_vocab_bos(e->vocab));
            }
            {
                size_t k = prompt.find_last_not_of(" \n\r\t");
                prompt_in_think = k != std::string::npos && k >= 6 && prompt.compare(k - 6, 7, "<think>") == 0;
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
        // Penalización por repetir (solo sobre los últimos 64 tokens generados; barata).
        if (repeat_pen > 1.0001f) {
            llama_sampler_chain_add(smpl, llama_sampler_init_penalties(llama_vocab_n_tokens(e->vocab), 64, repeat_pen, 0.0f, 0.0f));
        }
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

        jclass sink_cls = env->GetObjectClass(sink);
        jmethodID on_token = env->GetMethodID(sink_cls, "onToken", "([B)Z");
        if (!on_token) { llama_sampler_free(smpl); set_error("Callback inválido."); return RC_ERROR; }

        if (!decode_chunked(e, toks, common, env, sink, on_token)) {
            e->cached.clear();
            llama_memory_clear(mem, true);
            set_error("Error al procesar el mensaje (posible falta de memoria). Prueba con un contexto menor.");
            llama_sampler_free(smpl);
            return RC_ERROR;
        }

        // 5) Bucle de generación
        jint rc = RC_MAX_TOKENS;
        int n_pos = (int)toks.size();
        char piece[256];
        // Presupuesto de razonamiento: si el modelo piensa (<think>…) más de think_budget tokens, se le
        // cierra el bloque (</think>) a la fuerza y pasa a responder. think_budget < 0 = sin límite.
        int think_state = prompt_in_think ? 1 : 0;   // 0 aún no, 1 pensando, 2 terminado
        int think_start = 0;
        std::string win;
        for (int i = 0; i < max_tokens; ++i) {
            if (e->stop.load()) { rc = RC_STOPPED; break; }
            if (n_pos + 1 >= e->n_ctx) { rc = RC_CTX_FULL; break; }

            if (think_budget >= 0 && think_state == 1 && (i - think_start) >= think_budget) {
                think_state = 2;
                static const std::string inj_text = "\n</think>\n\n";
                std::vector<llama_token> inj;
                if (tokenize(e, inj_text, inj) && !inj.empty() && n_pos + (int)inj.size() + 2 < e->n_ctx) {
                    llama_batch ib = llama_batch_get_one(inj.data(), (int)inj.size());
                    if (llama_decode(e->ctx, ib) != 0) {
                        e->cached.clear();
                        llama_memory_clear(mem, true);
                        set_error("Error durante la generación (posible falta de memoria).");
                        rc = RC_ERROR;
                        break;
                    }
                    e->cached.insert(e->cached.end(), inj.begin(), inj.end());
                    n_pos += (int)inj.size();
                    jbyteArray ja = env->NewByteArray((jsize)inj_text.size());
                    env->SetByteArrayRegion(ja, 0, (jsize)inj_text.size(), reinterpret_cast<const jbyte *>(inj_text.data()));
                    jboolean cont = env->CallBooleanMethod(sink, on_token, ja);
                    env->DeleteLocalRef(ja);
                    if (env->ExceptionCheck()) { env->ExceptionClear(); rc = RC_STOPPED; break; }
                    if (!cont) { rc = RC_STOPPED; break; }
                }
            }

            llama_token tok = llama_sampler_sample(smpl, e->ctx, -1);
            if (llama_vocab_is_eog(e->vocab, tok)) { rc = RC_EOS; break; }

            int n = llama_token_to_piece(e->vocab, tok, piece, sizeof(piece), 0, true);
            // Fin de turno de la familia Gemma 4 (por si el vocabulario no lo marca como EOG)
            if (n >= 7 && (memcmp(piece, "<turn|>", 7) == 0 || memcmp(piece, "<|turn>", 7) == 0)) { rc = RC_EOS; break; }
            if (n > 0 && think_state < 2) {
                win.append(piece, (size_t)n);
                if (win.size() > 48) win.erase(0, win.size() - 48);
                if (think_state == 0 && win.find("<think>") != std::string::npos) { think_state = 1; think_start = i; }
                else if (think_state == 1 && win.find("</think>") != std::string::npos) think_state = 2;
            }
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

// Guarda en disco la memoria (caché KV) de la conversación actual junto con sus tokens.
JNIEXPORT jboolean JNICALL
Java_com_nemochat_app_llm_NativeLlama_nativeSaveState(JNIEnv *env, jobject, jlong handle, jstring jpath) {
    auto *e = reinterpret_cast<Engine *>(handle);
    if (!e || !e->ctx || e->cached.size() < 16) return JNI_FALSE;
    try {
        std::string path = jstr(env, jpath);
        std::string tmp = path + ".tmp";
        size_t n = llama_state_seq_save_file(e->ctx, tmp.c_str(), 0, e->cached.data(), e->cached.size());
        if (n == 0) { std::remove(tmp.c_str()); return JNI_FALSE; }
        std::remove(path.c_str());
        return std::rename(tmp.c_str(), path.c_str()) == 0 ? JNI_TRUE : JNI_FALSE;
    } catch (...) {}
    return JNI_FALSE;
}

// Recupera del disco la memoria de una conversación. Si falla, deja la caché vacía (nunca a medias).
JNIEXPORT jboolean JNICALL
Java_com_nemochat_app_llm_NativeLlama_nativeLoadState(JNIEnv *env, jobject, jlong handle, jstring jpath) {
    auto *e = reinterpret_cast<Engine *>(handle);
    if (!e || !e->ctx) return JNI_FALSE;
    try {
        llama_memory_clear(llama_get_memory(e->ctx), true);
        e->cached.clear();
        std::string path = jstr(env, jpath);
        std::vector<llama_token> toks((size_t)e->n_ctx);
        size_t n = 0;
        size_t r = llama_state_seq_load_file(e->ctx, path.c_str(), 0, toks.data(), toks.size(), &n);
        if (r == 0 || n == 0 || n > toks.size()) {
            llama_memory_clear(llama_get_memory(e->ctx), true);
            return JNI_FALSE;
        }
        toks.resize(n);
        e->cached = std::move(toks);
        LOGI("Memoria de conversación recuperada del disco: %zu tokens", n);
        return JNI_TRUE;
    } catch (...) {
        try { llama_memory_clear(llama_get_memory(e->ctx), true); e->cached.clear(); } catch (...) {}
    }
    return JNI_FALSE;
}

// Fija el nº de hilos de cálculo.
JNIEXPORT void JNICALL
Java_com_nemochat_app_llm_NativeLlama_nativeApplyThreads(JNIEnv *, jobject, jlong handle, jint n, jint n_batch) {
    auto *e = reinterpret_cast<Engine *>(handle);
    if (!e || n < 1) return;
    // n = hilos para generar (limitado por la memoria); n_batch = hilos para leer el prompt (limitado por el cálculo).
    try { llama_set_n_threads(e->ctx, n, n_batch < n ? n : n_batch); } catch (...) {}
}

// Mide cuántos tokens por segundo da cada nº de hilos candidato (decodifica unos pocos tokens de prueba).
// Cada prueba se corta a los ~6 s para no tardar si algo va muy lento. Devuelve tok/s por candidato.
JNIEXPORT jfloatArray JNICALL
Java_com_nemochat_app_llm_NativeLlama_nativeTune(JNIEnv *env, jobject, jlong handle, jintArray jcand) {
    auto *e = reinterpret_cast<Engine *>(handle);
    jsize n = jcand ? env->GetArrayLength(jcand) : 0;
    std::vector<jint> cand(n);
    std::vector<jfloat> out(n, 0.f);
    if (n > 0) env->GetIntArrayRegion(jcand, 0, n, cand.data());
    try {
        if (e && e->ctx) {
            llama_token tok = llama_vocab_bos(e->vocab);
            if (tok < 0) tok = 0;
            for (jsize i = 0; i < n; i++) {
                llama_set_n_threads(e->ctx, cand[i], cand[i]);
                llama_memory_clear(llama_get_memory(e->ctx), true);
                const int warm = 2, steps = 12;
                auto t0 = std::chrono::steady_clock::now();
                int done = 0; bool ok = true;
                for (int k = 0; k < warm + steps && ok; k++) {
                    if (k == warm) t0 = std::chrono::steady_clock::now();
                    llama_batch b = llama_batch_get_one(&tok, 1);
                    if (llama_decode(e->ctx, b) != 0) { ok = false; break; }
                    if (k >= warm) {
                        done++;
                        double el = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
                        if (el > 6.0) break;
                    }
                }
                double el = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
                out[i] = (ok && done > 0 && el > 0) ? (jfloat)(done / el) : 0.f;
            }
            llama_memory_clear(llama_get_memory(e->ctx), true);
            e->cached.clear();
        }
    } catch (...) {}
    jfloatArray arr = env->NewFloatArray(n);
    if (arr && n > 0) env->SetFloatArrayRegion(arr, 0, n, out.data());
    return arr;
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

// Redirige stderr (donde llama.cpp/ggml escriben sus avisos y los GGML_ASSERT antes de abortar)
// a un archivo, para poder mostrar el motivo real si el proceso muere por un fallo nativo.
JNIEXPORT void JNICALL
Java_com_nemochat_app_llm_NativeLlama_nativeSetLogFile(JNIEnv *env, jobject, jstring jpath) {
    try {
        static std::once_flag once;
        std::string path = jstr(env, jpath);
        std::call_once(once, [&] {
            int fds[2];
            if (pipe(fds) != 0) return;
            dup2(fds[1], 2);
            int rd = fds[0];
            std::thread([rd, path] {
                FILE *f = fopen(path.c_str(), "w");
                char buf[1024];
                ssize_t n;
                while ((n = read(rd, buf, sizeof(buf))) > 0) {
                    if (f) { fwrite(buf, 1, (size_t)n, f); fflush(f); if (ftell(f) > 200000) { fclose(f); f = fopen(path.c_str(), "w"); } }
                    __android_log_write(ANDROID_LOG_WARN, "NemoStderr", std::string(buf, (size_t)n).c_str());
                }
            }).detach();
        });
    } catch (...) {}
}

// Descripción de las instrucciones de CPU que está usando el motor (NEON, DOTPROD, MATMUL_INT8…).
JNIEXPORT jstring JNICALL
Java_com_nemochat_app_llm_NativeLlama_nativeSystemInfo(JNIEnv *env, jobject) {
    std::string s;
    try { const char *c = llama_print_system_info(); s = c ? c : ""; } catch (...) {}
    return env->NewStringUTF(s.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_nemochat_app_llm_NativeLlama_nativeLastError(JNIEnv *env, jobject) {
    std::lock_guard<std::mutex> lock(g_err_mutex);
    return env->NewStringUTF(g_last_error.c_str());  // mensajes en español: UTF-8 válido
}

}  // extern "C"
