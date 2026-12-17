package com.nemochat.app.llm

import java.io.File
import android.app.Service
import android.content.Intent
import android.os.*
import java.util.concurrent.Executors

/**
 * Motor de inferencia en un PROCESO APARTE (android:process=":llm").
 *
 * Por qué: llama.cpp es código nativo. Si falla (SIGSEGV) o Android mata el proceso por falta de
 * memoria al cargar ~4 GB, solo muere este proceso; la interfaz sigue viva, muestra un aviso y
 * recarga el modelo. Con todo en un único proceso la app se cerraría entera.
 *
 * Todo el trabajo nativo ocurre en UN hilo (worker); el hilo del Handler solo recibe mensajes y
 * atiende STOP de inmediato (nativeStop es seguro desde cualquier hilo).
 */
class LlmService : Service() {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(null, r, "llm-worker", 16L * 1024 * 1024) }
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { msg -> onMessage(msg); true })

    @Volatile private var handle = 0L

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        worker.execute { free() }
        worker.shutdown()
        super.onDestroy()
    }

    private fun onMessage(msg: Message) {
        val reply = msg.replyTo
        val data = Bundle(msg.data)
        when (msg.what) {
            LlmProto.MSG_LOAD -> worker.execute { doLoad(data, reply) }
            LlmProto.MSG_GENERATE -> worker.execute { doGenerate(data, reply) }
            LlmProto.MSG_STOP -> handle.takeIf { it != 0L }?.let { NativeLlama.nativeStop(it) }
            LlmProto.MSG_UNLOAD -> worker.execute { free() }
            LlmProto.MSG_SAVE_STATE -> worker.execute {
                val h = handle
                if (h != 0L) try { NativeLlama.nativeSaveState(h, data.getString("path").orEmpty()) } catch (_: Throwable) {}
            }
            LlmProto.MSG_LOAD_STATE -> worker.execute {
                val h = handle
                if (h != 0L) try { NativeLlama.nativeLoadState(h, data.getString("path").orEmpty()) } catch (_: Throwable) {}
            }
        }
    }

    private fun send(to: Messenger?, what: Int, fill: Bundle.() -> Unit): Boolean = try {
        to?.send(Message.obtain(null, what).also { it.data = Bundle().apply(fill) })
        to != null
    } catch (e: Exception) { false } // el cliente murió o se desconectó

    private fun free() {
        val h = handle
        handle = 0L
        if (h != 0L) try { NativeLlama.nativeFree(h) } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------------ carga

    private fun doLoad(d: Bundle, reply: Messenger?) {
        val rid = d.getInt("rid")
        fun fail(text: String) { send(reply, LlmProto.R_LOADED) { putInt("rid", rid); putBoolean("ok", false); putString("error", text) } }
        try {
            free()
            if (!NativeLlama.ensureLoaded()) {
                return fail("No se pudo cargar el motor de IA nativo (${NativeLlama.loadError ?: "desconocido"}). ¿Tu dispositivo es ARM de 64 bits?")
            }
            try { NativeLlama.nativeSetLogFile(File(filesDir, "native_err.txt").path) } catch (_: Throwable) {}
            val h = NativeLlama.nativeLoad(
                d.getString("path").orEmpty(), d.getInt("nCtx"), d.getInt("threads"),
                d.getString("libDir").orEmpty(),
            )
            if (h == 0L) return fail(NativeLlama.nativeLastError().ifBlank { "No se pudo cargar el modelo." })
            handle = h
            // Autoajuste: la primera vez se mide qué nº de hilos va más rápido en ESTE móvil y se recuerda.
            val threads = d.getInt("threads")
            val auto = d.getBoolean("auto")
            var tuneNote = ""
            var use = threads
            if (auto) {
                val key = "t2_${d.getInt("epoch")}_${d.getString("path").orEmpty().substringAfterLast('/')}"
                val sp = getSharedPreferences("tune", MODE_PRIVATE)
                val saved = sp.getInt(key, 0)
                if (saved > 0) { use = saved; tuneNote = "hilos $saved (autoajustado)" }
                else {
                    val cores = Runtime.getRuntime().availableProcessors()
                    val cand = listOf(threads, threads - 1, threads - 2, threads + 2, cores).filter { it in 2..cores }.distinct().take(5).toIntArray()
                    val r = try { NativeLlama.nativeTune(h, cand) } catch (_: Throwable) { FloatArray(0) }
                    val bi = r.indices.maxByOrNull { r[it] } ?: -1
                    if (bi >= 0 && r[bi] > 0f) {
                        use = cand[bi]
                        sp.edit().putInt(key, use).apply()
                        tuneNote = "hilos $use (medido: " + cand.indices.joinToString(", ") { "${cand[it]}→%.1f".format(r[it]) } + " tok/s)"
                    }
                }
            }
            // Leer el prompt es cálculo puro (no memoria): ahí conviene usar todos los núcleos rápidos aunque al generar basten menos.
            val batchThreads = if (auto) maxOf(use, perfCores()).coerceAtMost(Runtime.getRuntime().availableProcessors()) else use
            try { NativeLlama.nativeApplyThreads(h, use, batchThreads) } catch (_: Throwable) {}
            val sys = (if (tuneNote.isNotEmpty()) "$tuneNote | " else "") + (try { NativeLlama.nativeSystemInfo() } catch (_: Throwable) { "" })
            send(reply, LlmProto.R_LOADED) { putInt("rid", rid); putBoolean("ok", true); putString("sys", sys) }
        } catch (e: Throwable) {
            fail("Error inesperado al cargar el modelo: ${e.javaClass.simpleName}")
        }
    }

    /** Nº de núcleos «rápidos» (los de mayor frecuencia); 0 si el sistema no lo deja leer. */
    private fun perfCores(): Int = try {
        val n = Runtime.getRuntime().availableProcessors()
        val f = IntArray(n) { i ->
            try { File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toInt() } catch (_: Exception) { 0 }
        }
        val mx = f.max()
        if (mx <= 0) 0 else f.count { it >= mx * 0.85 }
    } catch (_: Exception) { 0 }

    // ------------------------------------------------------------------ generación

    private fun doGenerate(d: Bundle, reply: Messenger?) {
        val gid = d.getInt("gid")
        val h = handle
        fun done(rc: Int, error: String? = null, tokens: Int = 0, genMs: Long = 0, ttft: Long = 0) =
            send(reply, LlmProto.R_DONE) {
                putInt("gid", gid); putInt("rc", rc); putString("error", error)
                putInt("tokens", tokens); putLong("genMs", genMs); putLong("ttftMs", ttft)
            }
        if (h == 0L) { done(-1, "El modelo no está cargado."); return }

        val roles = d.getStringArray("roles") ?: emptyArray()
        val contents = d.getStringArray("contents") ?: emptyArray()
        val dec = Utf8StreamDecoder()
        val start = SystemClock.elapsedRealtime()
        var first = 0L; var last = 0L; var n = 0
        var clientAlive = true

        val rc = try {
            NativeLlama.nativeGenerate(h, roles, contents, d.getInt("maxTokens"), d.getFloat("temp"),
                d.getFloat("topP"), d.getInt("topK"), d.getFloat("repeat", 1.0f), d.getInt("think", -1)) { bytes ->
                if (bytes.size > 3 && bytes[0] == 0.toByte() && bytes[1] == 1.toByte() && bytes[2] == 'P'.code.toByte()) {
                    // Aviso de progreso al leer un prompt largo (no es texto del modelo)
                    val parts = String(bytes, 3, bytes.size - 3).split('/')
                    val dn = parts.getOrNull(0)?.toIntOrNull() ?: 0; val tt = parts.getOrNull(1)?.toIntOrNull() ?: 0
                    if (!send(reply, LlmProto.R_PROGRESS) { putInt("gid", gid); putInt("done", dn); putInt("total", tt) }) clientAlive = false
                    return@nativeGenerate clientAlive
                }
                val now = SystemClock.elapsedRealtime()
                if (n == 0) first = now
                last = now; n++
                val s = dec.push(bytes)
                if (s.isNotEmpty() && !send(reply, LlmProto.R_TOKEN) { putInt("gid", gid); putString("t", s) }) clientAlive = false
                clientAlive
            }
        } catch (e: Throwable) { -1 }

        done(rc, if (rc == -1) NativeLlama.nativeLastError().ifBlank { "Error durante la generación." } else null,
            n, if (n > 1) last - first else 0L, if (n > 0) first - start else 0L)
    }
}
