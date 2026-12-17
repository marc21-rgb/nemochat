package com.nemochat.app.ui

import android.app.Application
import java.io.File
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nemochat.app.App
import com.nemochat.app.data.*
import com.nemochat.app.llm.EngineException
import com.nemochat.app.llm.EngineState
import com.nemochat.app.llm.GenParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

/** Estado unificado del modelo para la interfaz. */
sealed interface UiStatus {
    data object NotInstalled : UiStatus
    data object Resolving : UiStatus
    data class Downloading(val s: DownloadState.Downloading) : UiStatus
    data class Importing(val s: DownloadState.Importing) : UiStatus
    data object Loading : UiStatus
    data class Ready(val name: String, val asleep: Boolean = false) : UiStatus
    data class Error(val message: String, val fromDownload: Boolean) : UiStatus
}

class ChatViewModel(app: Application) : AndroidViewModel(app) {
    private val a = app as App
    val settings = a.settings.flow
    val engine = a.engine
    val prefill = engine.prefill
    fun prewarm() = engine.prewarm()
    val models = a.models

    private val store = a.history

    private val _activeId = MutableStateFlow(store.ensureActive())
    val activeId: StateFlow<Long> = _activeId.asStateFlow()

    private val _conversations = MutableStateFlow(store.list())
    val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()

    private val _messages = MutableStateFlow(store.load(_activeId.value))
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    /** Estimación (0..1) de cuánto del contexto ocupa la conversación (≈ 3,2 caracteres por token). */
    val contextUse: StateFlow<Float> = combine(_messages, settings) { msgs, s ->
        val chars = s.systemPrompt.length + (if (s.appAware) 1000 else 0) + msgs.filter { !it.isError }.sumOf { maxOf(it.text.length, it.raw.length) + 12 }
        (chars / 3.2f) / s.contextSize.coerceAtLeast(1)
    }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, 0f)

    private val _generating = MutableStateFlow(false)
    val generating: StateFlow<Boolean> = _generating.asStateFlow()

    private var genJob: Job? = null
    private var autoRetries = 2
    private var nextId = (_messages.value.maxOfOrNull { it.id } ?: 0L) + 1

    val status: StateFlow<UiStatus> = combine(models.download, models.installed, engine.state) { d, f, e ->
        when {
            d is DownloadState.Resolving -> UiStatus.Resolving
            d is DownloadState.Downloading -> UiStatus.Downloading(d)
            d is DownloadState.Importing -> UiStatus.Importing(d)
            f == null -> if (d is DownloadState.Failed) UiStatus.Error(d.message, true) else UiStatus.NotInstalled
            e is EngineState.Loading -> UiStatus.Loading
            e is EngineState.Ready -> UiStatus.Ready(e.modelName)
            e is EngineState.Sleeping -> UiStatus.Ready(e.modelName, asleep = true)
            e is EngineState.Error -> UiStatus.Error(e.message, false)
            else -> UiStatus.Loading // instalado pero aún sin cargar
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, UiStatus.NotInstalled)

    init {
        // (Re)carga el modelo cuando cambia el archivo o el tamaño de contexto.
        viewModelScope.launch {
            combine(
                models.installed,
                settings.map { it.contextSize }.distinctUntilChanged(),
                settings.map { it.threads to it.tuneEpoch }.distinctUntilChanged(),
            ) { f, c, t -> Triple(f, c, t) }
                .collectLatest { (f, c, t) ->
                    stop()
                    if (f != null) engine.load(f, c, t.first, t.second) else engine.unload()
                }
        }
        // Si el proceso del motor muere (p. ej. por memoria), se recarga solo (máx. 2 veces seguidas).
        viewModelScope.launch {
            engine.state.collect { st ->
                if (st is EngineState.Error && st.canAutoRetry && autoRetries > 0) {
                    autoRetries--
                    delay(1500)
                    models.installed.value?.let { engine.load(it, a.settings.value.contextSize, a.settings.value.threads, a.settings.value.tuneEpoch) }
                }
            }
        }
        // Primera ejecución sin modelo: descarga automática, solo con Wi-Fi/red no medida.
        if (models.installed.value == null && models.download.value is DownloadState.Idle && isUnmetered()) {
            models.startDownload(a.settings.value.modelUrl)
        }
    }

    private fun isUnmetered(): Boolean = try {
        val cm = a.getSystemService(ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
    } catch (_: Exception) { false }

    // ------------------------------------------------------------------ chat

    fun send(text: String) {
        val t = text.trim()
        if (t.isEmpty() || _generating.value || status.value !is UiStatus.Ready) return
        _messages.value = _messages.value + ChatMessage(nextId++, "user", t)
        runGeneration()
    }

    /**
     * «Regenerar»: descarta la última respuesta del modelo (si la hay) y vuelve a generarla.
     * Si el último mensaje es del usuario y no tiene respuesta, simplemente responde.
     */
    fun regenerate() {
        if (_generating.value || status.value !is UiStatus.Ready) return
        val l = _messages.value
        val base = if (l.lastOrNull()?.role == "assistant") l.dropLast(1) else l
        if (base.lastOrNull()?.role != "user") return
        _messages.value = base
        runGeneration()
    }

    /** «Continuar»: pide al modelo que siga una respuesta que se cortó por el límite de tokens. */
    fun continueReply() {
        if (_generating.value || status.value !is UiStatus.Ready) return
        _messages.value = _messages.value + ChatMessage(nextId++, "user", "Continúa exactamente donde te quedaste, sin repetir lo anterior.")
        runGeneration()
    }

    /** Genera la respuesta a partir de los mensajes actuales (el último debe ser del usuario). */
    private fun runGeneration() {
        val s = a.settings.value
        val chatId = _activeId.value
        val botId = nextId++
        val sys = if (s.appAware) {
            s.systemPrompt + "\n\n" + com.nemochat.app.data.appKnowledge(
                s, a.models.installed.value?.let { com.nemochat.app.data.prettyModel(it.name).first } ?: "ninguno", appVersion(a))
        } else s.systemPrompt
        // Contexto para el modelo: solo mensajes válidos (sin errores ni respuestas vacías)
        // Si el modelo razonó con <think>, se le repite su salida COMPLETA: así el prompt coincide con lo que ya tiene en
        // memoria (caché) y no tiene que releer toda la conversación en cada mensaje.
        val turns = _messages.value.filter { !it.isError && it.text.isNotBlank() }
            .map { it.role to (if (it.role == "assistant" && it.raw.isNotEmpty()) it.raw else it.text) }
        _messages.value = _messages.value + ChatMessage(botId, "assistant", "")
        _generating.value = true
        persist() // el mensaje del usuario queda guardado aunque la app se cierre

        genJob = viewModelScope.launch {
            val sb = StringBuilder()
            val statsBefore = engine.lastStats.value
            try {
                engine.generate(chatId, sys, turns, GenParams(s.temperature, s.topP, s.topK, s.maxTokens, s.repeatPenalty, s.thinkBudget))
                    .collect { chunk -> sb.append(chunk); val (th, ans) = splitModelText(sb.toString()); replace(botId, ans, false, th) }
                if (cleanModelText(sb.toString()).isBlank()) {
                    val thinking = sb.contains("<think>") || sb.contains("<|channel>")
                    replace(botId, if (thinking) "(El modelo se quedó razonando y no llegó a responder. Sube el «Máx. tokens de respuesta» en Configuración.)"
                        else "(El modelo no generó respuesta. Prueba a reformular el mensaje.)", true)
                }
                else {
                    autoRetries = 2   // generación correcta: el motor está sano
                    val rawOut = sb.toString()
                    if (rawOut.contains("<think>")) _messages.update { l -> l.map { if (it.id == botId) it.copy(raw = rawOut) else it } }
                    val rc = engine.lastRc
                    if (rc == 2 || rc == 3) _messages.update { l -> l.map { if (it.id == botId) it.copy(cut = rc) else it } }
                    engine.lastStats.value?.takeIf { it !== statsBefore }?.let { st ->
                        _messages.update { l -> l.map { if (it.id == botId) it.copy(tokens = st.tokens, tps = st.tokensPerSec) else it } }
                    }
                }
            } catch (e: CancellationException) {
                if (cleanModelText(sb.toString()).isBlank()) removeMsg(botId) // detenido antes del primer token
                throw e
            } catch (e: EngineException) {
                replace(botId, e.message ?: "Error de inferencia.", true)
            } catch (e: Throwable) {
                replace(botId, "Error inesperado durante la generación. Inténtalo de nuevo.", true)
            } finally {
                _generating.value = false
                if (_activeId.value == chatId) persist()
            }
        }
    }

    /** Botón «Detener»: la parte ya generada se conserva. */
    fun stop() {
        engine.stop()
        genJob?.cancel()
    }

    /**
     * Separa la salida cruda del modelo en (razonamiento, respuesta) y quita las marcas internas.
     * Reconoce <think>…</think> (LFM2.5, Qwen…) y <|channel>…<channel|> (Gemma 4). Si el bloque aún está abierto,
     * todo lo que llega es razonamiento (la respuesta aparece cuando se cierra).
     */
    private fun splitModelText(raw: String): Pair<String, String> {
        var s = raw.replace("<turn|>", "").replace("<|turn>", "").replace("<bos>", "").replace("<eos>", "").replace("<pad>", "")
        val thought = StringBuilder()
        var answer = ""
        // <|channel>…<channel|>
        while (true) {
            val a = s.indexOf("<|channel>")
            if (a < 0) break
            val b = s.indexOf("<channel|>", a)
            if (b < 0) { thought.append(s.substring(a + "<|channel>".length)); s = s.substring(0, a); break }
            thought.append(s.substring(a + "<|channel>".length, b)); s = s.removeRange(a, b + "<channel|>".length)
        }
        // <think>…</think>
        val open = s.indexOf("<think>")
        val close = s.indexOf("</think>")
        when {
            open >= 0 && close > open -> {
                thought.append(s.substring(open + 7, close)); answer = s.substring(0, open) + s.substring(close + 8)
            }
            open >= 0 -> { thought.append(s.substring(open + 7)); answer = s.substring(0, open) }
            close >= 0 -> { thought.append(s.substring(0, close)); answer = s.substring(close + 8) }   // la plantilla ya abrió <think>
            else -> answer = s
        }
        return thought.toString().trim() to answer.trimStart()
    }

    private fun cleanModelText(raw: String): String = splitModelText(raw).second

    private fun replace(id: Long, text: String, err: Boolean, thought: String? = null) {
        _messages.update { l -> l.map { if (it.id == id) it.copy(text = text, isError = err, thought = thought ?: it.thought) else it } }
    }
    private fun removeMsg(id: Long) { _messages.update { l -> l.filterNot { it.id == id } } }

    // ------------------------------------------------------------------ acciones

    /** Cambia entre los modelos ya descargados (cada uno con sus propios ajustes). */
    fun selectModel(f: File) {
        if (models.installed.value?.absolutePath == f.absolutePath) return
        viewModelScope.launch { stopAndJoin(); models.setActive(f) }
    }

    fun deleteModel(f: File) { models.deleteModel(f) }

    fun resetModelSettings() { models.installed.value?.let { a.settings.resetProfile(it.name) } }

    fun retry() {
        val st = status.value
        if (st is UiStatus.Error && !st.fromDownload) {
            val f = models.installed.value ?: return
            autoRetries = 2
            viewModelScope.launch { engine.load(f, a.settings.value.contextSize, a.settings.value.threads, a.settings.value.tuneEpoch) }
        } else {
            models.clearError()
            models.startDownload(a.settings.value.modelUrl)
        }
    }

    fun downloadFrom(url: String) {
        a.settings.update { it.copy(modelUrl = url.trim()) }
        models.clearError()
        models.startDownload(url)
    }

    fun importLocal(uri: Uri) { models.clearError(); models.importLocal(uri) }

    // ------------------------------------------------------------------ conversaciones

    private fun persist() {
        store.save(_activeId.value, _messages.value)
        _conversations.value = store.list()
    }

    /** Para y ESPERA a que termine la generación (nunca cambiamos de chat con el motor escribiendo). */
    private suspend fun stopAndJoin() {
        engine.stop()
        genJob?.cancelAndJoin()
    }

    private fun switchTo(id: Long) {
        store.activeId = id
        _activeId.value = id
        _messages.value = store.load(id)
        nextId = (_messages.value.maxOfOrNull { it.id } ?: 0L) + 1
        _conversations.value = store.list()
    }

    fun newChat() {
        if (_messages.value.isEmpty()) return          // ya estás en un chat vacío
        viewModelScope.launch {
            stopAndJoin(); persist()
            switchTo(store.create().id)
        }
    }

    fun openChat(id: Long) {
        if (id == _activeId.value) return
        viewModelScope.launch {
            stopAndJoin()
            if (_messages.value.isEmpty()) store.delete(_activeId.value) else persist()   // no acumular chats vacíos
            switchTo(id)
        }
    }

    fun renameChat(id: Long, title: String) {
        viewModelScope.launch {
            if (id == _activeId.value) persist()
            store.rename(id, title)
            _conversations.value = store.list()
        }
    }

    fun deleteChat(id: Long) {
        viewModelScope.launch {
            val wasActive = id == _activeId.value
            if (wasActive) stopAndJoin()
            store.delete(id)
            engine.deleteState(id)
            if (wasActive) switchTo(store.list().firstOrNull()?.id ?: store.create().id)
            else _conversations.value = store.list()
        }
    }

    /** Borra TODAS las conversaciones y deja un chat nuevo. */
    fun clearHistory() {
        viewModelScope.launch {
            stopAndJoin()
            store.deleteAll()
            engine.deleteAllStates()
            switchTo(store.create().id)
        }
    }

    /** Devuelve los bytes liberados. */
    fun clearCache(): Long = models.clearCache()

    fun updateSettings(f: (AppSettings) -> AppSettings) = a.settings.update(f)
}
