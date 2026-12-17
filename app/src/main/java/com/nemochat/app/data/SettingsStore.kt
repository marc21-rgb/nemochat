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
    val maxTokens: Int = 512,
    val contextSize: Int = 4096,
    /** Hilos de CPU para la inferencia; 0 = automático. */
    val threads: Int = 0,
    /** Se incrementa para forzar un nuevo autoajuste de hilos. */
    val tuneEpoch: Int = 0,
    val presetId: String = "general",
    val systemPrompt: String = SYSTEM_PRESETS[0].text,
    val modelUrl: String = DEFAULT_MODEL_URL,
    val activeModelPath: String? = null,
    /** 0 = sistema, 1 = claro, 2 = oscuro */
    val themeMode: Int = 0,
)

/** Ajustes persistentes (SharedPreferences) expuestos como StateFlow. */
class SettingsStore(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _flow = MutableStateFlow(read())
    val flow: StateFlow<AppSettings> = _flow.asStateFlow()
    val value: AppSettings get() = _flow.value

    private fun read(): AppSettings {
        val d = AppSettings()
        return try {
            AppSettings(
                temperature = sp.getFloat("temperature", d.temperature),
                topP = sp.getFloat("topP", d.topP),
                topK = sp.getInt("topK", d.topK),
                maxTokens = sp.getInt("maxTokens", d.maxTokens),
                contextSize = sp.getInt("contextSize", d.contextSize),
                threads = sp.getInt("threads", d.threads),
                tuneEpoch = sp.getInt("tuneEpoch", d.tuneEpoch),
                presetId = sp.getString("presetId", d.presetId) ?: d.presetId,
                systemPrompt = sp.getString("systemPrompt", d.systemPrompt) ?: d.systemPrompt,
                modelUrl = sp.getString("modelUrl", d.modelUrl) ?: d.modelUrl,
                activeModelPath = sp.getString("activeModelPath", null),
                themeMode = sp.getInt("themeMode", d.themeMode),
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
            .putInt("contextSize", n.contextSize).putInt("threads", n.threads).putInt("tuneEpoch", n.tuneEpoch).putString("presetId", n.presetId)
            .putString("systemPrompt", n.systemPrompt).putString("modelUrl", n.modelUrl)
            .putString("activeModelPath", n.activeModelPath).putInt("themeMode", n.themeMode)
            .apply()
    }
}
