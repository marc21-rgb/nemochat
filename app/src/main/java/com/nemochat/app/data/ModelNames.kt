package com.nemochat.app.data

/** Nombre "de modo" amigable para un archivo de modelo: (título, descripción corta). */
fun prettyModel(fileName: String): Pair<String, String> {
    val base = fileName.removeSuffix(".gguf")
    return when {
        base.contains("LFM", ignoreCase = true) -> "⚡ Rápido" to "LFM2.5 8B-A1B · MoE, muy ligero por palabra"
        base.contains("Nemotron", ignoreCase = true) -> "🧠 Detallado" to "Nemotron 3.5 Bolt E4B · más lento"
        else -> "Modelo" to base
    }
}
