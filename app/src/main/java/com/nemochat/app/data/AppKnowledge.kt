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
Interfaz: el botón ☰ (arriba a la izquierda) abre las conversaciones (buscar, renombrar, borrar). La cabecera muestra el título, el estado y el selector de modelo ⚡ Rápido / 🧠 Detallado, que también se cambia deslizando el título a un lado; a la derecha están compartir, chat nuevo y Configuración. Abajo está la caja de escribir: ↑ envía y ■ detiene. Una barra fina avisa cuando la memoria de la conversación se llena. Bajo cada respuesta hay copiar, velocidad en tok/s, Regenerar y, si se cortó, Continuar. El bloque «Razonamiento» se despliega para ver cómo pensó el modelo.
Configuración: Modelo (descargar por enlace de Hugging Face o archivo local), Rendimiento (hilos, tiempo para liberar la RAM), Generación (temperatura, top-p, top-k, sin límite de longitud, razonamiento, penalización de repetición, contexto máximo), System prompt, Apariencia (claro u oscuro) y Datos (borrar chats, caché o modelo).
""".trimIndent()
}
