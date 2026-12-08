package com.nemochat.app.llm

/** Receptor de tokens: devuelve false para pedir que se detenga la generación. */
fun interface TokenSink {
    fun onToken(bytes: ByteArray): Boolean
}

/**
 * Declaración JNI de la librería nativa (ver cpp/llama_jni.cpp).
 * Todas las llamadas deben hacerse desde UN solo hilo (lo garantiza [LlmEngine]),
 * salvo [nativeStop], que es seguro desde cualquier hilo.
 */
object NativeLlama {
    @Volatile private var loaded = false
    @Volatile var loadError: String? = null
        private set

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("nemo_jni")
            loaded = true
            true
        } catch (e: UnsatisfiedLinkError) {
            loadError = e.message
            false
        }
    }

    /** @param libDir carpeta con las variantes de CPU; @param cpus núcleos rápidos; @param pin fijar los hilos a ellos. */
    external fun nativeLoad(path: String, nCtx: Int, nThreads: Int, libDir: String, cpus: IntArray, pin: Boolean, gpu: Boolean, turbo: Boolean): Long
    external fun nativeSystemInfo(): String
    external fun nativeApplyThreads(handle: Long, n: Int)
    external fun nativeTune(handle: Long, candidates: IntArray): FloatArray
    external fun nativeGenerate(
        handle: Long, roles: Array<String>, contents: Array<String>,
        maxTokens: Int, temp: Float, topP: Float, topK: Int, sink: TokenSink,
    ): Int
    external fun nativeStop(handle: Long)
    external fun nativeFree(handle: Long)
    external fun nativeLastError(): String
}
