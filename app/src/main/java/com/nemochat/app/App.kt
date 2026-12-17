package com.nemochat.app

import android.app.Application
import android.util.Log
import java.io.File
import java.util.Date
import com.nemochat.app.data.HistoryStore
import com.nemochat.app.data.ModelManager
import com.nemochat.app.data.SettingsStore
import com.nemochat.app.llm.LlmEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Contenedor de dependencias a nivel de proceso. La descarga y el modelo cargado
 * sobreviven a la rotación/recreación de la Activity.
 */
class App : Application() {
    /** Scope que nunca se cancela por un fallo hijo (SupervisorJob). */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var settings: SettingsStore
    lateinit var history: HistoryStore
    lateinit var models: ModelManager
    lateinit var engine: LlmEngine

    override fun onCreate() {
        super.onCreate()
        // El proceso del motor (:llm) no necesita nada de esto.
        if (Application.getProcessName().endsWith(":llm")) return
        installCrashLogger()
        settings = SettingsStore(this)
        history = HistoryStore(this)
        models = ModelManager(this, settings, appScope)
        engine = LlmEngine(this) { settings.value.idleMinutes * 60_000L }
    }

    private val crashFile get() = File(filesDir, "crash.log")

    /** Guarda el último error no controlado para mostrarlo al reabrir la app (y poder diagnosticarlo). */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { crashFile.writeText("${Date()}\nHilo: ${t.name}\n${Log.getStackTraceString(e)}") } catch (_: Throwable) {}
            previous?.uncaughtException(t, e)
        }
    }

    fun lastCrash(): String? = try { crashFile.takeIf { it.exists() }?.readText() } catch (_: Exception) { null }
    fun clearCrash() { crashFile.delete() }
}
