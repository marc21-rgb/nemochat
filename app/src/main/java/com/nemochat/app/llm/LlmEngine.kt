package com.nemochat.app.llm

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.*
import com.nemochat.app.data.formatBytes
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

class EngineException(message: String) : Exception(message)

sealed interface EngineState {
    data object Unloaded : EngineState
    data object Loading : EngineState
    data class Ready(val modelName: String) : EngineState
    /** Modelo descargado de la RAM por inactividad; se vuelve a cargar solo al escribir. */
    data class Sleeping(val modelName: String) : EngineState
    /** [canAutoRetry]: el proceso del motor murió (p. ej. por memoria); se puede recargar solo. */
    data class Error(val message: String, val canAutoRetry: Boolean = false) : EngineState
}

data class GenParams(val temperature: Float, val topP: Float, val topK: Int, val maxTokens: Int, val repeatPenalty: Float = 1.0f, val thinkBudget: Int = -1)

/** Estadísticas de la última respuesta. */
data class GenStats(val tokens: Int, val tokensPerSec: Float, val firstTokenMs: Long)

/**
 * Cliente del motor. Habla con [LlmService] (proceso :llm) por Messenger.
 * Debe usarse desde el hilo principal (viewModelScope lo cumple).
 * Si el proceso del motor muere, el estado pasa a Error con un mensaje claro y la
 * interfaz sigue funcionando.
 */
class LlmEngine(context: Context, private val idleMs: () -> Long = { 30 * 60_000L }) {
    private val ctx = context.applicationContext
    private val _state = MutableStateFlow<EngineState>(EngineState.Unloaded)
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private val _systemInfo = MutableStateFlow("")
    /** Instrucciones de CPU que usa el motor (para comprobar que se aprovecha el procesador). */
    val systemInfo: StateFlow<String> = _systemInfo.asStateFlow()

    private val _prefill = MutableStateFlow<Pair<Int, Int>?>(null)
    /** (hecho, total) de tokens mientras el modelo lee un prompt largo; null si no está leyendo. */
    val prefill: StateFlow<Pair<Int, Int>?> = _prefill.asStateFlow()

    /** Despierta el modelo en segundo plano (p. ej. en cuanto el usuario empieza a escribir) para que no haya espera al enviar. */
    fun prewarm() {
        if (_state.value !is EngineState.Sleeping) return
        scope.launch { try { wake() } catch (_: Exception) {} }
    }

    /** Cómo terminó la última generación: 0 fin, 1 detenida, 2 límite de tokens, 3 contexto lleno. */
    @Volatile var lastRc: Int = 0
        private set
    private val _stats = MutableStateFlow<GenStats?>(null)
    /** Estadísticas de la última generación terminada con éxito. */
    val lastStats: StateFlow<GenStats?> = _stats.asStateFlow()

    @Volatile private var service: Messenger? = null
    private var bindWaiter: CompletableDeferred<Messenger>? = null
    private var loadWaiter: CompletableDeferred<Bundle>? = null
    private var active: ProducerScope<String>? = null
    private var gid = 0
    private var loadId = 0
    private val mutex = Mutex()

    private val replies = Messenger(Handler(Looper.getMainLooper()) { msg -> onReply(msg); true })

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val m = Messenger(binder); service = m; bindWaiter?.complete(m)
        }
        override fun onServiceDisconnected(name: ComponentName) = died()
        override fun onBindingDied(name: ComponentName) = died()
        override fun onNullBinding(name: ComponentName) {
            bindWaiter?.completeExceptionally(EngineException("No se pudo iniciar el motor de IA."))
            bindWaiter = null
        }
    }

    // ------------------------------------------------------------------ API pública

    // --- Memoria de conversación en disco (caché KV) ---
    // Sin esto, tras el reposo, al cambiar de chat o al reiniciar, el móvil tiene que volver a leer TODA la
    // conversación antes de contestar. Guardada en disco, se recupera en poco tiempo.
    @Volatile private var cacheOwner: Long? = null
    @Volatile private var cacheDirty = false
    private val kvDir get() = File(ctx.cacheDir, "kv")

    private fun stateFile(conv: Long): File? {
        val a = lastArgs ?: return null
        val key = (a.file.name + "|" + a.nCtx).hashCode().toUInt().toString(16)
        return File(kvDir, "kv_${conv}_$key.bin")
    }

    private fun sendState(what: Int, f: File) {
        service?.let {
            try { it.send(Message.obtain(null, what).also { m -> m.data = Bundle().apply { putString("path", f.absolutePath) } }) }
            catch (_: Exception) {}
        }
    }

    /** Guarda en disco la memoria de la conversación actual (si ha cambiado y hay espacio). */
    fun saveState() {
        val o = cacheOwner ?: return
        if (!cacheDirty || _state.value !is EngineState.Ready) return
        val f = stateFile(o) ?: return
        try {
            f.parentFile?.mkdirs()
            if ((f.parentFile?.usableSpace ?: 0L) < 1_500_000_000L) return      // no llenar el almacenamiento
            kvDir.listFiles()?.filter { it != f }?.sortedByDescending { it.lastModified() }?.drop(3)?.forEach { it.delete() }
            sendState(LlmProto.MSG_SAVE_STATE, f)
            cacheDirty = false
        } catch (_: Exception) {}
    }

    fun deleteState(conv: Long) {
        try { kvDir.listFiles { x -> x.name.startsWith("kv_${conv}_") }?.forEach { it.delete() } } catch (_: Exception) {}
        if (cacheOwner == conv) { cacheOwner = null; cacheDirty = false }
    }

    fun deleteAllStates() {
        try { kvDir.deleteRecursively() } catch (_: Exception) {}
        cacheOwner = null; cacheDirty = false
    }

    /** Espacio que ocupan las memorias de conversación guardadas. */
    fun stateBytes(): Long = try { kvDir.listFiles()?.sumOf { it.length() } ?: 0L } catch (_: Exception) { 0L }

    private data class LoadArgs(val file: File, val nCtx: Int, val threads: Int, val epoch: Int)
    @Volatile private var lastArgs: LoadArgs? = null
    @Volatile private var lastActivity = System.currentTimeMillis()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        // Ahorro de RAM: sin uso durante un rato, el modelo se descarga (la conversación no se toca).
        scope.launch {
            while (true) {
                delay(20_000)
                val st = _state.value
                val idle = idleMs()
                if (idle > 0 && st is EngineState.Ready && active == null && !mutex.isLocked &&
                    System.currentTimeMillis() - lastActivity > idle) sleep(st.modelName)
            }
        }
    }

    private suspend fun sleep(name: String) = mutex.withLock {
        if (_state.value !is EngineState.Ready || active != null) return@withLock
        saveState()
        cacheOwner = null
        service?.let { try { it.send(Message.obtain(null, LlmProto.MSG_UNLOAD)) } catch (_: Exception) {} }
        _state.value = EngineState.Sleeping(name)
    }

    /** Si el modelo está dormido, lo carga de nuevo (lanza EngineException si no se puede). */
    private suspend fun wake() {
        lastActivity = System.currentTimeMillis()
        if (_state.value !is EngineState.Sleeping) return
        val a = lastArgs ?: throw EngineException("No se pudo reactivar el modelo. Pulsa «Reintentar».")
        load(a.file, a.nCtx, a.threads, a.epoch)
        val st = _state.value
        if (st is EngineState.Error) throw EngineException(st.message)
    }

    suspend fun load(file: File, nCtx: Int, threads: Int, tuneEpoch: Int = 0) = mutex.withLock {
        lastActivity = System.currentTimeMillis()
        cacheOwner = null; cacheDirty = false
        lastArgs = LoadArgs(file, nCtx, threads, tuneEpoch)
        _state.value = EngineState.Loading
        try {
            // Recarga (p. ej. al cambiar los hilos): primero se libera el modelo anterior. Si no, su memoria
            // cuenta como ocupada y la comprobación de RAM daría una falsa alarma.
            service?.let {
                try { it.send(Message.obtain(null, LlmProto.MSG_UNLOAD)) } catch (_: Exception) {}
                delay(1000)
            }
            checkMemory(file, nCtx)?.let { throw EngineException(it) }
            val m = ensureBound()
            val rid = ++loadId
            val waiter = CompletableDeferred<Bundle>().also { loadWaiter = it }
            // Rendimiento: en modo automático se usan solo los núcleos rápidos del procesador y se fijan a ellos.
            val fast = performanceCores()
            val auto = threads <= 0
            val useThreads = if (!auto) threads else if (fast.size >= 2) fast.size.coerceAtMost(8) else autoThreads()
            m.send(Message.obtain(null, LlmProto.MSG_LOAD).also {
                it.replyTo = replies
                it.data = Bundle().apply {
                    putString("path", file.absolutePath); putInt("nCtx", nCtx)
                    putInt("threads", useThreads); putInt("rid", rid)
                    putString("libDir", ctx.applicationInfo.nativeLibraryDir)
                    putBoolean("auto", auto); putInt("epoch", tuneEpoch)
                }
            })
            val r = waiter.await()
            if (r.getBoolean("ok")) {
                _systemInfo.value = r.getString("sys").orEmpty()
                _state.value = EngineState.Ready(file.name)
            }
            else throw EngineException(r.getString("error") ?: "No se pudo cargar el modelo.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: EngineException) {
            _state.value = EngineState.Error(e.message ?: "Error al cargar el modelo.")
        } catch (e: Exception) {
            _state.value = EngineState.Error("Error inesperado al cargar el modelo: ${e.javaClass.simpleName}")
        }
    }

    fun unload() {
        lastArgs = null
        service?.let { try { it.send(Message.obtain(null, LlmProto.MSG_UNLOAD)) } catch (_: Exception) {} }
        _state.value = EngineState.Unloaded
    }

    /** Pide parar la generación en curso. */
    fun stop() {
        service?.let { try { it.send(Message.obtain(null, LlmProto.MSG_STOP)) } catch (_: Exception) {} }
    }

    /**
     * Genera una respuesta. Emite fragmentos de texto ya decodificados.
     * Cancelar el Flow detiene la generación.
     * @param turns pares (rol, texto) con rol "user" o "assistant", en orden cronológico.
     */
    fun generate(convId: Long, system: String, turns: List<Pair<String, String>>, p: GenParams): Flow<String> = flow {
        wake()
        if (cacheOwner != convId) {          // otra conversación: guarda la anterior y recupera la de esta
            saveState()
            restoreState(convId)
            cacheOwner = convId; cacheDirty = false
        }
        try {
            emitAll(generateNow(system, turns, p))
        } finally {
            cacheDirty = true
            lastActivity = System.currentTimeMillis()
        }
    }

    private fun restoreState(conv: Long) {
        val f = stateFile(conv) ?: return
        if (f.exists()) sendState(LlmProto.MSG_LOAD_STATE, f)
    }

    private fun generateNow(system: String, turns: List<Pair<String, String>>, p: GenParams): Flow<String> = callbackFlow {
        val m = service
        if (m == null || _state.value !is EngineState.Ready) throw EngineException("El modelo no está cargado todavía.")
        val all = buildList { if (system.isNotBlank()) add("system" to system); addAll(turns) }
        val id = ++gid
        active = this
        try {
            m.send(Message.obtain(null, LlmProto.MSG_GENERATE).also {
                it.replyTo = replies
                it.data = Bundle().apply {
                    putInt("gid", id)
                    putStringArray("roles", all.map { t -> t.first }.toTypedArray())
                    putStringArray("contents", all.map { t -> t.second }.toTypedArray())
                    putInt("maxTokens", p.maxTokens); putFloat("temp", p.temperature)
                    putFloat("topP", p.topP); putInt("topK", p.topK); putFloat("repeat", p.repeatPenalty); putInt("think", p.thinkBudget)
                }
            })
        } catch (e: Exception) {
            active = null
            throw EngineException(DIED_MESSAGE)
        }
        awaitClose { if (active === this) { active = null; stop() } }
    }.buffer(Channel.UNLIMITED)

    // ------------------------------------------------------------------ interno

    private suspend fun ensureBound(): Messenger {
        service?.let { return it }
        val waiter = bindWaiter ?: CompletableDeferred<Messenger>().also {
            bindWaiter = it
            val ok = try { ctx.bindService(Intent(ctx, LlmService::class.java), conn, Context.BIND_AUTO_CREATE) } catch (e: Exception) { false }
            if (!ok) { bindWaiter = null; throw EngineException("No se pudo iniciar el motor de IA.") }
        }
        try {
            return withTimeout(15_000) { waiter.await() }
        } catch (e: TimeoutCancellationException) {
            bindWaiter = null
            throw EngineException("El motor de IA no responde. Reinicia la aplicación.")
        } finally {
            if (waiter.isCompleted) bindWaiter = null
        }
    }

    private fun onReply(msg: Message) {
        val d = msg.data ?: return
        when (msg.what) {
            LlmProto.R_LOADED -> if (d.getInt("rid") == loadId) loadWaiter?.complete(d)
            LlmProto.R_PROGRESS -> if (d.getInt("gid") == gid) _prefill.value = d.getInt("done") to d.getInt("total")
            LlmProto.R_TOKEN -> if (d.getInt("gid") == gid) {
                if (_prefill.value != null) _prefill.value = null
                active?.trySend(d.getString("t").orEmpty())
            }
            LlmProto.R_DONE -> if (d.getInt("gid") == gid) {
                _prefill.value = null
                val a = active ?: return
                active = null
                val tokens = d.getInt("tokens"); val ms = d.getLong("genMs")
                if (tokens > 1 && ms > 0) _stats.value = GenStats(tokens, (tokens - 1) * 1000f / ms, d.getLong("ttftMs"))
                lastRc = d.getInt("rc")
                when (d.getInt("rc")) {
                    -2 -> a.close(EngineException("Tu mensaje es demasiado largo para el contexto actual. Acórtalo o aumenta el «Contexto máximo» en Configuración."))
                    -1 -> a.close(EngineException(d.getString("error").takeUnless { it.isNullOrBlank() } ?: "Error durante la generación."))
                    else -> a.close() // 0 fin, 1 detenido, 2 máx. tokens, 3 contexto lleno: se entrega lo generado
                }
            }
        }
    }

    /** El proceso del motor murió (fallo nativo o Android lo mató por memoria). */
    private fun died() {
        val st = _state.value
        service = null
        cacheOwner = null
        try { ctx.unbindService(conn) } catch (_: Exception) {}
        val bw = bindWaiter; bindWaiter = null
        val lw = loadWaiter; loadWaiter = null
        val act = active; active = null
        scope.launch {
            delay(700)   // Android tarda un instante en registrar por qué murió el proceso
            val msg = DIED_MESSAGE + deathDetail()
            val e = EngineException(msg)
            bw?.completeExceptionally(e); lw?.completeExceptionally(e); act?.close(e)
            if (st is EngineState.Ready || st is EngineState.Loading) {
                _state.value = EngineState.Error(msg, canAutoRetry = st is EngineState.Ready)
            }
        }
    }

    /**
     * Motivo técnico de la muerte del motor: lo que Android dice (memoria, fallo nativo…) y las últimas
     * líneas que escribió llama.cpp antes de caer. Así se puede saber la causa sin ordenador.
     */
    private fun deathDetail(): String {
        val sb = StringBuilder()
        try {
            val am = ctx.getSystemService(ActivityManager::class.java)
            val info = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 8)
                .firstOrNull { it.processName.endsWith(":llm") }
            if (info != null) {
                val why = when (info.reason) {
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "Android lo cerró por falta de memoria"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "fallo nativo del motor"
                    ApplicationExitInfo.REASON_CRASH -> "fallo de la app"
                    ApplicationExitInfo.REASON_SIGNALED -> "señal ${info.status}"
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "uso excesivo de recursos"
                    else -> "código ${info.reason}"
                }
                sb.append("\n\nMotivo técnico: ").append(why)
                if (!info.description.isNullOrBlank()) sb.append(" (").append(info.description).append(")")
                if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                    try {
                        val raw = info.traceInputStream?.use { it.readBytes() }
                        if (raw != null) {
                            val lines = Regex("[ -~]{6,}").findAll(String(raw, Charsets.ISO_8859_1)).map { it.value }
                                .filter { l -> l.contains("ggml", true) || l.contains("llama", true) || l.contains("abort", true) || l.contains("SIG") }
                                .distinct().take(8).toList()
                            if (lines.isNotEmpty()) sb.append("\nTraza: ").append(lines.joinToString(" | ").take(500))
                        }
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Throwable) {}
        try {
            val f = File(ctx.filesDir, "native_err.txt")
            if (f.exists()) {
                val tail = f.readText().lines().filter { it.isNotBlank() }.takeLast(4).joinToString(" | ").take(400)
                if (tail.isNotBlank()) sb.append("\nÚltimo aviso del motor: ").append(tail)
            }
        } catch (_: Exception) {}
        return sb.toString()
    }

    /**
     * Núcleos «rápidos» (los de mayor frecuencia: el principal y los medios). Los núcleos pequeños de
     * un móvil son varias veces más lentos y, al repartir el trabajo a partes iguales, frenan a todos.
     * Devuelve vacío si el sistema no deja leer las frecuencias o todos los núcleos son iguales.
     */
    private fun performanceCores(): IntArray = try {
        val n = Runtime.getRuntime().availableProcessors()
        val freq = IntArray(n) { i ->
            try { File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toInt() } catch (_: Exception) { 0 }
        }
        val max = freq.max()
        val fast = freq.indices.filter { max > 0 && freq[it] >= max * 0.85 }
        if (fast.size in 2 until n) fast.toIntArray() else IntArray(0)
    } catch (_: Exception) { IntArray(0) }

    private fun autoThreads() = (Runtime.getRuntime().availableProcessors() * 0.6).toInt().coerceIn(2, 6)

    /** Estima si hay RAM suficiente. Devuelve un mensaje de error o null si todo bien. */
    private fun checkMemory(file: File, nCtx: Int): String? {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        // Con mmap los pesos son paginables, por eso 0.8 y no 1.0; la KV-cache ≈ 128 KB/token.
        val need = (file.length() * 0.8).toLong() + nCtx * 128L * 1024
        if (mi.availMem >= need) return null
        return "No hay RAM suficiente para cargar el modelo: se necesitan unos ${formatBytes(need)} " +
                "y hay ${formatBytes(mi.availMem)} libres (de ${formatBytes(mi.totalMem)}).\n\n" +
                "Recomendaciones:\n" +
                "• Cierra otras aplicaciones y vuelve a intentarlo.\n" +
                "• Reduce el «Contexto máximo» en Configuración (p. ej. 2048).\n" +
                "• Usa una cuantización más pequeña (Q4_K_S o Q3_K_M) del mismo modelo.\n" +
                "• Reinicia el teléfono para liberar memoria."
    }

    private companion object {
        const val DIED_MESSAGE = "El motor de IA se cerró inesperadamente, casi siempre por falta de memoria. " +
                "Tu conversación está a salvo. Cierra otras aplicaciones, reduce el «Contexto máximo» " +
                "o usa una cuantización más pequeña, y pulsa «Reintentar»."
    }
}
