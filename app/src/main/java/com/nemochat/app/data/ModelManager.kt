package com.nemochat.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min

/** Error con mensaje YA listo para mostrar al usuario (en español). */
class ModelException(message: String) : Exception(message)

sealed interface DownloadState {
    data object Idle : DownloadState
    data object Resolving : DownloadState
    data class Downloading(val done: Long, val total: Long, val bytesPerSec: Long, val retry: Int) : DownloadState
    data class Importing(val done: Long, val total: Long) : DownloadState
    data class Failed(val message: String) : DownloadState
}

private data class Resolved(val url: String, val fileName: String, val size: Long)

fun formatBytes(b: Long): String = when {
    b >= 1L shl 30 -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
    b >= 1L shl 20 -> "%.0f MB".format(b / (1024.0 * 1024))
    b >= 1L shl 10 -> "%.0f KB".format(b / 1024.0)
    else -> "$b B"
}

/**
 * Descarga, valida e importa modelos GGUF.
 *  - Resuelve enlaces de Hugging Face (repo, /blob/, /resolve/) al archivo .gguf adecuado.
 *  - Descarga reanudable (Range) con reintentos automáticos y backoff exponencial.
 *  - Comprueba espacio libre, tamaño final y cabecera "GGUF" antes de dar el modelo por bueno.
 */
class ModelManager(
    private val context: Context,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _download = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val download: StateFlow<DownloadState> = _download.asStateFlow()

    private val _installed = MutableStateFlow(findInstalled())
    /** Modelo listo para cargar (o null). */
    val installed: StateFlow<File?> = _installed.asStateFlow()

    private var job: Job? = null

    val modelsDir: File
        get() = (context.getExternalFilesDir("models") ?: File(context.filesDir, "models")).also { it.mkdirs() }

    private fun listModels(): List<File> =
        (modelsDir.listFiles { f -> f.isFile && f.name.endsWith(".gguf", true) && f.length() > 0 }?.toList() ?: emptyList())
            .sortedBy { it.name }

    private val _models = MutableStateFlow(listModels())
    /** Todos los modelos descargados (se pueden alternar sin volver a descargar). */
    val models: StateFlow<List<File>> = _models.asStateFlow()

    /** Cambia el modelo activo entre los ya descargados. Cada modelo conserva sus propios ajustes. */
    fun setActive(f: File) {
        if (!f.isFile) { _models.value = listModels(); return }
        settings.switchProfile(f.name)
        settings.update { it.copy(activeModelPath = f.absolutePath) }
        _installed.value = f
    }

    /** Borra un modelo concreto. Si era el activo, pasa a otro si queda alguno. */
    fun deleteModel(f: File) {
        val wasActive = _installed.value?.absolutePath == f.absolutePath
        f.delete()
        _models.value = listModels()
        if (wasActive) {
            val next = _models.value.firstOrNull()
            if (next != null) setActive(next)
            else { settings.update { it.copy(activeModelPath = null) }; _installed.value = null }
        }
    }

    private fun findInstalled(): File? =
        settings.value.activeModelPath?.let(::File)?.takeIf { it.isFile && it.length() > 0 }

    // ------------------------------------------------------------------ API pública

    fun startDownload(input: String) {
        if (job?.isActive == true) return
        _download.value = DownloadState.Resolving           // síncrono: el servicio lo verá ya activo
        startService()
        job = scope.launch { guarded { runDownload(input.trim()) } }
    }

    fun importLocal(uri: Uri) {
        if (job?.isActive == true) return
        _download.value = DownloadState.Importing(0, 0)
        startService()
        job = scope.launch { guarded { runImport(uri) } }
    }

    /** Cancela; el archivo parcial se conserva para poder reanudar. */
    fun cancel() { job?.cancel() }

    fun clearError() { if (_download.value is DownloadState.Failed) _download.value = DownloadState.Idle }

    fun deleteInstalled() {
        _installed.value?.let { deleteModel(it) }
    }

    /** Borra descargas parciales y caché. Devuelve los bytes liberados. */
    fun clearCache(): Long {
        var freed = 0L
        if (job?.isActive != true) {
            modelsDir.listFiles { f -> f.name.endsWith(".part") }?.forEach { freed += it.length(); it.delete() }
        }
        context.cacheDir.walkBottomUp().forEach { if (it.isFile) { freed += it.length(); it.delete() } }
        return freed
    }

    // ------------------------------------------------------------------ flujo principal

    private suspend fun guarded(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            _download.value = DownloadState.Idle
            throw e
        } catch (e: ModelException) {
            _download.value = DownloadState.Failed(e.message ?: "Error desconocido.")
        } catch (e: Throwable) {
            _download.value = DownloadState.Failed("Error inesperado: ${e.javaClass.simpleName}. Inténtalo de nuevo.")
        }
    }

    private suspend fun runDownload(input: String) {
        val r = withContext(Dispatchers.IO) { resolve(input) }
        val dest = File(modelsDir, r.fileName)
        if (!(dest.isFile && (r.size <= 0 || dest.length() == r.size) && hasGgufMagic(dest))) {
            downloadWithRetries(r, dest)
        }
        finish(dest)
    }

    private fun finish(dest: File) {
        // Se conservan los modelos anteriores para poder alternar entre ellos sin volver a descargar.
        settings.switchProfile(dest.name)
        settings.update { it.copy(activeModelPath = dest.absolutePath) }
        _installed.value = dest
        _models.value = listModels()
        _download.value = DownloadState.Idle
    }

    // ------------------------------------------------------------------ resolución HF

    private fun resolve(input: String): Resolved {
        if (input.isBlank()) throw ModelException("Introduce un enlace de Hugging Face o el nombre del repositorio (usuario/modelo).")
        var s = input.removePrefix("https://").removePrefix("http://").removePrefix("www.")
        val isHf = s.startsWith("huggingface.co/") || s.startsWith("hf.co/")
        if (isHf) s = s.substringAfter('/')
        else if (input.startsWith("http", true)) {
            // Enlace directo a otro servidor
            val name = input.substringBefore('?').substringAfterLast('/')
            if (!name.endsWith(".gguf", true)) throw ModelException("El enlace debe apuntar a un archivo .gguf o a un repositorio de Hugging Face.")
            return Resolved(input, name, -1)
        }
        val seg = s.substringBefore('?').split('/').filter { it.isNotBlank() }
        if (seg.size < 2) throw ModelException("Enlace no válido. Usa el formato https://huggingface.co/usuario/modelo")
        val repo = "${seg[0]}/${seg[1]}"

        // Archivo concreto: /blob/<rev>/<archivo> o /resolve/<rev>/<archivo>
        if (seg.size >= 5 && (seg[2] == "blob" || seg[2] == "resolve") && seg.last().endsWith(".gguf", true)) {
            val path = seg.drop(4).joinToString("/")
            return Resolved("https://huggingface.co/$repo/resolve/${seg[3]}/$path", seg.last(), -1)
        }

        // Repositorio completo: lista de archivos con tamaños
        val req = Request.Builder().url("https://huggingface.co/api/models/$repo?blobs=true")
            .header("User-Agent", "NemoChat/1.0").build()
        val body = try {
            http.newCall(req).execute().use { resp ->
                when (resp.code) {
                    200 -> resp.body?.string().orEmpty()
                    404 -> throw ModelException("No se encontró el repositorio «$repo». Revisa el enlace.")
                    401, 403 -> throw ModelException("El repositorio «$repo» requiere iniciar sesión o aceptar una licencia en Hugging Face.")
                    429 -> throw ModelException("Hugging Face está limitando las peticiones. Espera un minuto e inténtalo de nuevo.")
                    else -> throw ModelException("Hugging Face respondió con el error ${resp.code}. Inténtalo más tarde.")
                }
            }
        } catch (e: IOException) {
            throw ModelException("Sin conexión con Hugging Face. Comprueba tu internet e inténtalo de nuevo.")
        }

        val siblings = try { JSONObject(body).getJSONArray("siblings") }
        catch (e: Exception) { throw ModelException("Respuesta inesperada de Hugging Face.") }

        data class F(val name: String, val size: Long)
        val files = (0 until siblings.length()).map { siblings.getJSONObject(it) }
            .map { F(it.getString("rfilename"), it.optLong("size", -1)) }
            .filter {
                val n = it.name.lowercase()
                n.endsWith(".gguf") && "mmproj" !in n && "imatrix" !in n && !Regex("-\\d{5}-of-\\d{5}").containsMatchIn(n)
            }
        if (files.isEmpty()) throw ModelException("No se encontró un archivo .gguf único en ese repositorio (los modelos divididos en partes no se descargan automáticamente). Pulsa «Pegar enlace directo a un .gguf» y pega el enlace de un archivo concreto.")

        // Preferencia: cuantizaciones equilibradas; si no, la más cercana a ~4 GB.
        val pref = listOf("q4_k_m", "q4_k_s", "q4_k_xl", "q4_0", "iq4_xs", "iq4_nl", "q5_k_m", "q5_k_s", "q3_k_l", "q6_k", "q8_0")
        val best = files.minByOrNull { f ->
            val idx = pref.indexOfFirst { it in f.name.lowercase() }
            val sizeDist = if (f.size > 0) abs(f.size - 4_000_000_000L) / 1e9 else 5.0
            (if (idx >= 0) idx.toDouble() else 100.0) + sizeDist * 0.01
        }!!
        return Resolved("https://huggingface.co/$repo/resolve/main/${best.name}", best.name.substringAfterLast('/'), best.size)
    }

    // ------------------------------------------------------------------ descarga

    private suspend fun downloadWithRetries(r: Resolved, dest: File) = withContext(Dispatchers.IO) {
        val part = File(dest.path + ".part")
        var attempt = 0
        while (true) {
            ensureActive()
            try {
                attemptDownload(r, dest, part, attempt)
                return@withContext
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelException) {
                throw e                                  // errores fatales: no se reintenta
            } catch (e: IOException) {
                if (isNoSpace(e)) throw noSpaceError(0)
                attempt++
                if (attempt > MAX_RETRIES) {
                    throw ModelException("La descarga falló tras $MAX_RETRIES reintentos. Comprueba tu conexión y pulsa «Reintentar»: se reanudará desde donde se quedó.")
                }
                val cur = (_download.value as? DownloadState.Downloading)
                _download.value = DownloadState.Downloading(cur?.done ?: part.length(), cur?.total ?: r.size, 0, attempt)
                delay(min(30_000L, 1000L shl min(attempt, 5)))   // 2s, 4s, 8s, 16s, 30s…
            }
        }
    }

    private suspend fun attemptDownload(r: Resolved, dest: File, part: File, retry: Int) {
        var offset = if (part.exists()) part.length() else 0L
        val rb = Request.Builder().url(r.url).header("User-Agent", "NemoChat/1.0")
        if (offset > 0) rb.header("Range", "bytes=$offset-")

        http.newCall(rb.build()).execute().use { resp ->
            when (resp.code) {
                200, 206 -> {}
                416 -> { // Rango fuera de límites: el .part ya estaba completo o es inválido
                    if (r.size > 0 && part.length() == r.size) { verifyAndMove(part, dest, r.size); return }
                    part.delete(); throw IOException("Rango inválido, se reinicia la descarga")
                }
                401, 403 -> throw ModelException("Este archivo requiere iniciar sesión o aceptar una licencia en Hugging Face.")
                404 -> throw ModelException("El archivo no existe en el servidor (error 404). Revisa el enlace.")
                else -> throw IOException("HTTP ${resp.code}") // 5xx / 429: reintentable
            }
            if (resp.code == 200 && offset > 0) { part.delete(); offset = 0 } // el servidor ignoró Range

            val body = resp.body ?: throw IOException("Respuesta vacía")
            val len = body.contentLength()
            val total = when {
                resp.code == 206 -> resp.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: (if (len > 0) offset + len else r.size)
                len > 0 -> len
                else -> r.size
            }

            // Espacio en disco (con margen de 300 MB)
            if (total > 0) {
                val need = total - offset
                val free = modelsDir.usableSpace
                if (free < need + SPACE_MARGIN) throw noSpaceError(need + SPACE_MARGIN - free, free)
            }

            var done = offset
            var lastT = System.nanoTime(); var lastB = done; var speed = 0L
            _download.value = DownloadState.Downloading(done, total, 0, retry)

            RandomAccessFile(part, "rw").use { raf ->
                raf.seek(offset)
                val buf = ByteArray(256 * 1024)
                body.byteStream().use { input ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        try { raf.write(buf, 0, n) } catch (e: IOException) {
                            if (isNoSpace(e)) throw noSpaceError(0) else throw e
                        }
                        done += n
                        val now = System.nanoTime()
                        if (now - lastT >= 500_000_000L) {
                            val inst = ((done - lastB) * 1e9 / (now - lastT)).toLong()
                            speed = if (speed == 0L) inst else (speed * 0.7 + inst * 0.3).toLong() // media suavizada
                            lastT = now; lastB = done
                            _download.value = DownloadState.Downloading(done, total, speed, retry)
                        }
                    }
                }
            }
            if (total > 0 && part.length() < total) throw IOException("Conexión cortada a mitad de descarga")
            verifyAndMove(part, dest, total)
        }
    }

    /** Valida tamaño + cabecera GGUF y mueve el .part a su nombre final. */
    private fun verifyAndMove(part: File, dest: File, expected: Long) {
        if (expected > 0 && part.length() != expected) {
            part.delete()
            throw ModelException("El archivo descargado está incompleto o dañado. Pulsa «Reintentar» para descargarlo de nuevo.")
        }
        if (!hasGgufMagic(part)) {
            part.delete()
            throw ModelException("El archivo descargado no es un modelo GGUF válido. Revisa que el enlace apunte a un archivo .gguf.")
        }
        dest.delete()
        if (!part.renameTo(dest)) throw ModelException("No se pudo guardar el modelo en el almacenamiento.")
    }

    private fun hasGgufMagic(f: File): Boolean = try {
        f.inputStream().use { val b = ByteArray(4); it.read(b) == 4 && String(b, Charsets.US_ASCII) == "GGUF" }
    } catch (e: Exception) { false }

    // ------------------------------------------------------------------ importar archivo local

    private suspend fun runImport(uri: Uri) = withContext(Dispatchers.IO) {
        val cr = context.contentResolver
        var name = "modelo-local.gguf"; var size = -1L
        try {
            cr.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) ?: name }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = c.getLong(it) }
                }
            }
        } catch (_: Exception) {}
        if (!name.endsWith(".gguf", true)) throw ModelException("El archivo seleccionado no es un .gguf.")
        if (size > 0 && modelsDir.usableSpace < size + SPACE_MARGIN)
            throw noSpaceError(size + SPACE_MARGIN - modelsDir.usableSpace, modelsDir.usableSpace)

        val dest = File(modelsDir, name.replace('/', '_'))
        val part = File(dest.path + ".part")
        try {
            val input = cr.openInputStream(uri) ?: throw ModelException("No se pudo abrir el archivo seleccionado.")
            input.use { ins ->
                part.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024); var done = 0L; var last = 0L
                    while (true) {
                        ensureActive()
                        val n = ins.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (done - last > 8L shl 20) { last = done; _download.value = DownloadState.Importing(done, size) }
                    }
                }
            }
        } catch (e: IOException) {
            part.delete()
            if (isNoSpace(e)) throw noSpaceError(0)
            throw ModelException("Error al copiar el archivo: ${e.message ?: "lectura fallida"}")
        } catch (e: CancellationException) { part.delete(); throw e }
        verifyAndMove(part, dest, size)
        finish(dest)
    }

    // ------------------------------------------------------------------ utilidades

    private fun isNoSpace(e: IOException) =
        e.message?.contains("ENOSPC", true) == true || e.message?.contains("No space left", true) == true

    private fun noSpaceError(missing: Long, free: Long = -1): ModelException = ModelException(
        buildString {
            append("No hay espacio suficiente en el almacenamiento")
            if (missing > 0) append(": faltan unos ${formatBytes(missing)}")
            if (free >= 0) append(" (libres: ${formatBytes(free)})")
            append(". Libera espacio borrando fotos, vídeos o apps que no uses, y vuelve a intentarlo.")
        })

    private fun startService() {
        try { ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java)) }
        catch (_: Exception) { /* sin servicio, la descarga sigue mientras la app esté abierta */ }
    }

    companion object {
        private const val MAX_RETRIES = 10
        private const val SPACE_MARGIN = 300L * 1024 * 1024
    }
}
