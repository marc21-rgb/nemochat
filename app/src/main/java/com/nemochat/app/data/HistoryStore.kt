package com.nemochat.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class ChatMessage(
    val id: Long,
    val role: String,            // "user" | "assistant"
    val text: String,
    val isError: Boolean = false,
    val time: Long = System.currentTimeMillis(),
    /** Estadísticas de generación (solo respuestas del modelo). */
    val tokens: Int = 0,
    val tps: Float = 0f,
    /** Razonamiento del modelo (cadena de pensamiento) separado de la respuesta; vacío si no razona. */
    val thought: String = "",
    /** 0 = completa · 2 = cortada por el límite de tokens · 3 = cortada por el contexto lleno. */
    val cut: Int = 0,
    /** Salida completa del modelo (con su bloque <think>) para repetirla igual en el historial y reaprovechar la caché. */
    val raw: String = "",
)

data class Conversation(val id: Long, val title: String, val updated: Long)

/**
 * Conversaciones en el almacenamiento privado:
 *  - conversations.json  → índice (id, título, fecha)
 *  - chat_<id>.json      → mensajes de cada conversación
 * Escrituras atómicas (tmp + rename); archivos corruptos se ignoran sin crashear.
 */
class HistoryStore(context: Context) {
    private val dir = context.filesDir
    private val indexFile = File(dir, "conversations.json")
    private val legacyFile = File(dir, "chat_history.json")   // versión 1 (un solo chat)
    private val prefs = context.getSharedPreferences("history", Context.MODE_PRIVATE)

    private fun chatFile(id: Long) = File(dir, "chat_$id.json")

    var activeId: Long
        get() = prefs.getLong("active", -1L)
        set(v) { prefs.edit().putLong("active", v).apply() }

    // ------------------------------------------------------------------ conversaciones

    @Synchronized
    fun list(): List<Conversation> = readIndex().sortedByDescending { it.updated }

    /** Devuelve la conversación activa válida; crea una (o migra la antigua) si hace falta. */
    @Synchronized
    fun ensureActive(): Long {
        migrateLegacy()
        val all = readIndex()
        val a = activeId
        if (all.any { it.id == a }) return a
        val id = all.maxByOrNull { it.updated }?.id ?: create().id
        activeId = id
        return id
    }

    @Synchronized
    fun create(): Conversation {
        val all = readIndex()
        var id = System.currentTimeMillis()
        while (chatFile(id).exists() || all.any { it.id == id }) id++
        val c = Conversation(id, DEFAULT_TITLE, id)
        writeIndex(all + c)
        activeId = id
        return c
    }

    /** Título personalizado (se conserva aunque cambie el primer mensaje). Vacío = volver al automático. */
    @Synchronized
    fun rename(id: Long, title: String) {
        val t = title.trim().take(60)
        if (t.isEmpty()) prefs.edit().remove("title_$id").apply() else prefs.edit().putString("title_$id", t).apply()
        save(id, load(id))
    }

    @Synchronized
    fun delete(id: Long) {
        prefs.edit().remove("title_$id").apply()
        chatFile(id).delete()
        writeIndex(readIndex().filterNot { it.id == id })
    }

    @Synchronized
    fun deleteAll() {
        readIndex().forEach { chatFile(it.id).delete() }
        writeIndex(emptyList())
        legacyFile.delete()
    }

    // ------------------------------------------------------------------ mensajes

    @Synchronized
    fun load(id: Long): List<ChatMessage> = try {
        val f = chatFile(id)
        if (f.exists()) parseMessages(f.readText()) else emptyList()
    } catch (e: Exception) { emptyList() }

    /** Guarda los mensajes y actualiza título y fecha en el índice. */
    @Synchronized
    fun save(id: Long, list: List<ChatMessage>) {
        try {
            val arr = JSONArray()
            list.forEach {
                arr.put(JSONObject().put("id", it.id).put("role", it.role).put("text", it.text)
                    .put("err", it.isError).put("t", it.time).put("tok", it.tokens).put("tps", it.tps.toDouble()).put("th", it.thought).put("cut", it.cut).put("raw", it.raw))
            }
            atomicWrite(chatFile(id), arr.toString())

            val title = prefs.getString("title_$id", null) ?: list.firstOrNull { it.role == "user" }?.text
                ?.lines()?.firstOrNull { it.isNotBlank() }?.trim()?.take(40) ?: DEFAULT_TITLE
            val now = System.currentTimeMillis()
            writeIndex(readIndex().map { if (it.id == id) it.copy(title = title, updated = if (list.isEmpty()) it.updated else now) else it })
        } catch (_: Exception) { /* guardar es best-effort */ }
    }

    // ------------------------------------------------------------------ interno

    private fun migrateLegacy() {
        if (!legacyFile.exists()) return
        try {
            val msgs = parseMessages(legacyFile.readText())
            if (msgs.isNotEmpty()) { val c = create(); save(c.id, msgs) }
        } catch (_: Exception) {}
        legacyFile.delete()
    }

    private fun parseMessages(json: String): List<ChatMessage> {
        val arr = JSONArray(json)
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            ChatMessage(o.getLong("id"), o.getString("role"), o.getString("text"), o.optBoolean("err"), o.optLong("t"),
                o.optInt("tok"), o.optDouble("tps", 0.0).toFloat(), o.optString("th", ""), o.optInt("cut", 0), o.optString("raw", ""))
        }
    }

    private fun readIndex(): List<Conversation> = try {
        if (!indexFile.exists()) emptyList() else {
            val arr = JSONArray(indexFile.readText())
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                Conversation(o.getLong("id"), o.getString("title"), o.getLong("updated"))
            }
        }
    } catch (e: Exception) { emptyList() }

    private fun writeIndex(l: List<Conversation>) {
        val arr = JSONArray()
        l.forEach { arr.put(JSONObject().put("id", it.id).put("title", it.title).put("updated", it.updated)) }
        atomicWrite(indexFile, arr.toString())
    }

    private fun atomicWrite(f: File, text: String) {
        val tmp = File(f.path + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    companion object { const val DEFAULT_TITLE = "Nuevo chat" }
}
