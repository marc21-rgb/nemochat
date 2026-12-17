package com.nemochat.app.data

/**
 * Texto que se añade al system prompt para que el modelo «conozca» la app: cómo es la interfaz, dónde está cada
 * ajuste y cuál es la configuración actual. Solo contiene datos estables (no cambian en cada mensaje) para no
 * invalidar la caché del prompt.
 */
fun appKnowledge(s: AppSettings, modelTitle: String, version: String): String {
    val think = when {
        s.thinkBudget < 0 -> "sin límite"
        s.thinkBudget == 0 -> "desactivado"
        s.thinkBudget <= 500 -> "corto"
        else -> "largo"
    }
    return """
Contexto sobre la app (úsalo solo si el usuario pregunta por NemoChat, su interfaz o sus ajustes; si no, no lo menciones):
Eres NemoChat, un chat con IA que funciona sin conexión en este teléfono. Ahora mismo: modelo «$modelTitle», contexto de ${s.contextSize} tokens, razonamiento $think, versión $version.
Interfaz: ☰ (arriba a la izquierda) abre las conversaciones; la cabecera muestra el estado y el selector de modelo ⚡ Rápido / 🧠 Detallado (también se cambia deslizando el título); a la derecha: compartir, chat nuevo y Configuración. Abajo, la caja de escribir (↑ envía, ■ detiene) y una barra que avisa si la memoria de la conversación se llena. Bajo cada respuesta: copiar, tok/s, Regenerar y Continuar. «Razonamiento» muestra cómo pensó el modelo.
Configuración: Modelo (descargar o archivo local), Rendimiento, Generación (temperatura, longitud, razonamiento, contexto máximo), System prompt, Apariencia (claro/oscuro) y Datos.
""".trimIndent()
}
