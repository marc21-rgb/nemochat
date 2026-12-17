package com.nemochat.app.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Repositorio de Hugging Face del modelo por defecto. */
/** Modelo MoE recomendado para móviles de 12 GB: ~8.300 M de parámetros, solo ~1.500 M activos por palabra (oficial de Liquid AI). */
const val FAST_MODEL_URL = "https://huggingface.co/LiquidAI/LFM2.5-8B-A1B-GGUF/resolve/main/LFM2.5-8B-A1B-Q4_K_M.gguf"
const val DEFAULT_MODEL_URL = "https://huggingface.co/luvette/Nemotron-3.5-Bolt-E4B-unlocked-GGUF/resolve/main/Nemotron-3.5-Bolt-E4B-unlocked-Q4_K_M.gguf"

data class SystemPreset(val id: String, val name: String, val text: String)

val SYSTEM_PRESETS = listOf(
    SystemPreset("general", "Asistente",
        "Eres un asistente útil, claro y directo. Responde siempre en el idioma del usuario."),
    SystemPreset("concise", "Conciso",
        "Responde de forma breve y precisa, sin rodeos. Usa listas solo cuando ayuden."),
    SystemPreset("coder", "Programador",
        "Eres un ingeniero de software senior. Explica el razonamiento brevemente y da código correcto y comentado."),
    SystemPreset("writer", "Escritor",
        "Eres un escritor creativo con un estilo vívido y cuidado. Propón ideas originales y mejora los textos del usuario."),
    SystemPreset("tutor", "Tutor",
        "Eres un tutor paciente. Explica paso a paso, con ejemplos sencillos, y comprueba que el usuario ha entendido."),
    SystemPreset("translator", "Traductor",
        "Eres un traductor profesional. Traduce con fidelidad y naturalidad; si el idioma de destino no se indica, tradúcelo al español."),
)

data class AppSettings(
    val temperature: Float = 0.7f,
    val topP: Float = 0.9f,
    val topK: Int = 40,
    /** Máx. tokens de respuesta; 0 = sin límite (solo se detiene al terminar o al llenarse el contexto). */
    val maxTokens: Int = 0,
    /** Penalización por repetir palabras (1,0 = desactivada). */
    val repeatPenalty: Float = 1.0f,
    /** Tokens máximos que puede «pensar» un modelo que razona antes de responder; -1 = sin límite, 0 = no razona. */
    val thinkBudget: Int = 300,
    /** Minutos sin uso tras los que el modelo sale de la RAM (0 = nunca). */
    val idleMinutes: Int = 30,
    val contextSize: Int = 8192,
    /** Hilos de CPU para la inferencia; 0 = automático. */
    val threads: Int = 0,
    /** Se incrementa para forzar un nuevo autoajuste de hilos. */
    val tuneEpoch: Int = 0,
    val presetId: String = "general",
    val systemPrompt: String = SYSTEM_PRESETS[0].text,
    val modelUrl: String = FAST_MODEL_URL,
    val activeModelPath: String? = null,
    /** 0 = sistema, 1 = claro, 2 = oscuro */
    val themeMode: Int = 0,
    /** Experimental: añade al system prompt una descripción de la app y de la configuración actual. */
    val appAware: Boolean = true,
)

/** Ajustes persistentes (SharedPreferences) expuestos como StateFlow. */
class SettingsStore(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _flow = MutableStateFlow(read())
    val flow: StateFlow<AppSettings> = _flow.asStateFlow()
    val value: AppSettings get() = _flow.value

    init {
        // Si ya había un modelo activo antes de existir los ajustes por modelo, sus valores actuales son suyos.
        if (sp.getString("profileOwner", null) == null) {
            sp.getString("activeModelPath", null)?.let { sp.edit().putString("profileOwner", java.io.File(it).name).apply() }
        }
    }

    private fun read(): AppSettings {
        val d = AppSettings()
        // 4096 era el valor por defecto antiguo y se quedaba corto con textos largos: se sube una sola vez a 8192.
        if (!sp.getBoolean("ctx8kDone", false)) {
            val e = sp.edit().putBoolean("ctx8kDone", true)
            if (sp.getInt("contextSize", 8192) == 4096) e.putInt("contextSize", 8192)
            e.apply()
        }
        // Una sola vez: la respuesta pasa a no tener límite de tokens (también en los ajustes guardados por modelo).
        if (!sp.getBoolean("noTokenLimitDone", false)) {
            val e = sp.edit().putBoolean("noTokenLimitDone", true).putInt("maxTokens", 0)
            sp.all.keys.filter { it.startsWith("p_") && it.endsWith("_maxTokens") }.forEach { e.putInt(it, 0) }
            e.apply()
        }
        return try {
            AppSettings(
                temperature = sp.getFloat("temperature", d.temperature),
                topP = sp.getFloat("topP", d.topP),
                topK = sp.getInt("topK", d.topK),
                maxTokens = sp.getInt("maxTokens", d.maxTokens),
                repeatPenalty = sp.getFloat("repeatPenalty", d.repeatPenalty),
                thinkBudget = sp.getInt("thinkBudget", d.thinkBudget),
                idleMinutes = sp.getInt("idleMinutes", d.idleMinutes),
                contextSize = sp.getInt("contextSize", d.contextSize),
                threads = sp.getInt("threads", d.threads),
                tuneEpoch = sp.getInt("tuneEpoch", d.tuneEpoch),
                presetId = sp.getString("presetId", d.presetId) ?: d.presetId,
                systemPrompt = sp.getString("systemPrompt", d.systemPrompt) ?: d.systemPrompt,
                modelUrl = sp.getString("modelUrl", d.modelUrl) ?: d.modelUrl,
                activeModelPath = sp.getString("activeModelPath", null),
                themeMode = sp.getInt("themeMode", d.themeMode),
                appAware = sp.getBoolean("appAware", d.appAware),
            )
        } catch (e: Exception) { d } // preferencias corruptas -> valores por defecto
    }

    @Synchronized
    fun update(transform: (AppSettings) -> AppSettings) {
        val n = transform(_flow.value)
        _flow.value = n
        sp.edit()
            .putFloat("temperature", n.temperature).putFloat("topP", n.topP)
            .putInt("topK", n.topK).putInt("maxTokens", n.maxTokens)
            .putFloat("repeatPenalty", n.repeatPenalty).putInt("thinkBudget", n.thinkBudget).putInt("idleMinutes", n.idleMinutes)
            .putInt("contextSize", n.contextSize).putInt("threads", n.threads).putInt("tuneEpoch", n.tuneEpoch).putString("presetId", n.presetId)
            .putString("systemPrompt", n.systemPrompt).putString("modelUrl", n.modelUrl)
            .putString("activeModelPath", n.activeModelPath).putInt("themeMode", n.themeMode).putBoolean("appAware", n.appAware)
            .apply()
    }

    // ------------------------------------------------------------------ ajustes por modelo
    // Cada modelo recuerda sus propios ajustes de generación (temperatura, top-p, top-k, penalización, máx. tokens).
    // Los valores "vivos" siguen siendo los de AppSettings; al cambiar de modelo se guardan y se cargan los del nuevo.

    /** Valores recomendados según la familia del modelo (por su nombre de archivo). */
    fun defaultsFor(modelName: String): AppSettings {
        val d = AppSettings()
        return if (modelName.contains("LFM", ignoreCase = true))
            // Recomendación del fabricante (Liquid AI): temp 0,2 · top-k 80 · penalización 1,05; razona antes de responder.
            d.copy(temperature = 0.2f, topP = 1.0f, topK = 80, repeatPenalty = 1.05f, maxTokens = 0)
        else d
    }

    @Synchronized
    fun switchProfile(newName: String) {
        val old = sp.getString("profileOwner", null)
        if (old == newName) return
        val cur = _flow.value
        val e = sp.edit()
        if (old != null) {
            e.putFloat("p_${old}_temperature", cur.temperature).putFloat("p_${old}_topP", cur.topP)
                .putInt("p_${old}_topK", cur.topK).putInt("p_${old}_maxTokens", cur.maxTokens)
                .putFloat("p_${old}_repeat", cur.repeatPenalty)
        }
        e.putString("profileOwner", newName).apply()
        if (old == null) return                       // primera vez: los valores actuales pasan a ser de este modelo
        val d = defaultsFor(newName)
        update {
            it.copy(
                temperature = sp.getFloat("p_${newName}_temperature", d.temperature),
                topP = sp.getFloat("p_${newName}_topP", d.topP),
                topK = sp.getInt("p_${newName}_topK", d.topK),
                maxTokens = sp.getInt("p_${newName}_maxTokens", d.maxTokens),
                repeatPenalty = sp.getFloat("p_${newName}_repeat", d.repeatPenalty),
            )
        }
    }

    /** Restablece los ajustes de generación del modelo activo a los recomendados. */
    @Synchronized
    fun resetProfile(modelName: String) {
        val d = defaultsFor(modelName)
        update { it.copy(temperature = d.temperature, topP = d.topP, topK = d.topK, maxTokens = d.maxTokens, repeatPenalty = d.repeatPenalty) }
    }
}
