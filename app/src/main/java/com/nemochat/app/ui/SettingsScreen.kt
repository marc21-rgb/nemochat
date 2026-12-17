package com.nemochat.app.ui

import android.app.ActivityManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nemochat.app.data.DownloadState
import com.nemochat.app.data.SYSTEM_PRESETS
import com.nemochat.app.data.formatBytes

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(vm: ChatViewModel, onBack: () -> Unit) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val download by vm.models.download.collectAsStateWithLifecycle()
    val installed by vm.models.installed.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    val sysInfo by vm.engine.systemInfo.collectAsStateWithLifecycle()

    var url by rememberSaveable { mutableStateOf(s.modelUrl) }
    var modelToDelete by remember { mutableStateOf<java.io.File?>(null) }
    var confirm by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importLocal(uri)
    }

    modelToDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { modelToDelete = null },
            title = { Text("¿Borrar este modelo?") },
            text = { Text("«${f.name}» se eliminará del teléfono (${formatBytes(f.length())}). Tus conversaciones no se tocan.") },
            confirmButton = { TextButton(onClick = { vm.deleteModel(f); modelToDelete = null }) { Text("Borrar") } },
            dismissButton = { TextButton(onClick = { modelToDelete = null }) { Text("Cancelar") } },
        )
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Configuración") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Volver") } })
    }) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(16.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // ------------------------------------------------ Modelo
            Section("Modelo") {
                val modelList by vm.models.models.collectAsStateWithLifecycle()
                if (modelList.isEmpty()) Text("No hay ningún modelo instalado", style = MaterialTheme.typography.bodyMedium)
                modelList.forEach { f ->
                    val (title, desc) = com.nemochat.app.data.prettyModel(f.name)
                    val isActive = f.absolutePath == installed?.absolutePath
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        RadioButton(selected = isActive, onClick = { vm.selectModel(f) })
                        Column(Modifier.weight(1f)) {
                            Text(title + if (isActive) " · activo" else "", style = MaterialTheme.typography.titleSmall)
                            Text("$desc · ${formatBytes(f.length())}", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { modelToDelete = f }) { Icon(Icons.Default.DeleteOutline, "Borrar modelo") }
                    }
                }
                val mi = remember { ActivityManager.MemoryInfo() }
                val am = LocalContext.current.getSystemService(ActivityManager::class.java)
                am.getMemoryInfo(mi)
                Text("Versión de la app: " + appVersion(androidx.compose.ui.platform.LocalContext.current),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Memoria del dispositivo: ${formatBytes(mi.totalMem)} totales · ${formatBytes(mi.availMem)} libres",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                when (val d = download) {
                    is DownloadState.Downloading -> DownloadProgress(d.done, d.total, d.bytesPerSec, d.retry, vm)
                    is DownloadState.Resolving -> { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()); Text("Buscando archivo…") }
                    is DownloadState.Importing -> { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()); Text("Importando… ${formatBytes(d.done)}") }
                    is DownloadState.Failed -> Text(d.message, color = MaterialTheme.colorScheme.error)
                    else -> {}
                }
                val busyDl = download is DownloadState.Downloading || download is DownloadState.Resolving || download is DownloadState.Importing
                Text("Modelos recomendados", style = MaterialTheme.typography.titleSmall)
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("LFM2.5 8B-A1B · rápido (MoE)", style = MaterialTheme.typography.titleSmall)
                        Text("De sus 8.300 M de parámetros solo usa ~1.500 M por palabra, así que lee mucha menos memoria y debería " +
                            "responder bastante más rápido que un modelo denso de tamaño parecido. Ocupa 5,2 GB. Con menos parámetros " +
                            "activos, el estilo y los detalles pueden diferir del modelo actual.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Button(onClick = { url = com.nemochat.app.data.FAST_MODEL_URL; vm.downloadFrom(url) }, enabled = !busyDl) {
                            Icon(Icons.Default.Bolt, null); Spacer(Modifier.width(6.dp)); Text("Descargar y usar este")
                        }
                        Text("Al terminar la descarga sustituye al modelo actual (para volver al anterior hay que descargarlo otra vez).",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                OutlinedTextField(
                    value = url, onValueChange = { url = it }, label = { Text("Enlace de Hugging Face") },
                    supportingText = { Text("Repositorio (usuario/modelo) o enlace directo a un .gguf") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                )
                val busy = download is DownloadState.Downloading || download is DownloadState.Resolving || download is DownloadState.Importing
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.downloadFrom(url) }, enabled = !busy) {
                        Icon(Icons.Default.Download, null); Spacer(Modifier.width(6.dp)); Text("Descargar")
                    }
                    OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy) {
                        Icon(Icons.Default.FolderOpen, null); Spacer(Modifier.width(6.dp)); Text("Archivo local")
                    }
                }
                TextButton(onClick = { url = com.nemochat.app.data.FAST_MODEL_URL }) { Text("Restaurar modelo por defecto") }
                if (status is UiStatus.Error && !(status as UiStatus.Error).fromDownload) {
                    Text((status as UiStatus.Error).message, color = MaterialTheme.colorScheme.error)
                }
            }

            // ------------------------------------------------ Generación
            // ------------------------------------------------ Rendimiento
            Section("Rendimiento") {
                if (sysInfo.isNotBlank()) {
                    Text("Motor: " + sysInfo.replace(Regex("\\s+"), " ").trim(),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Text("Se mostrará cuando el modelo esté cargado.", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("La velocidad de un modelo grande la limita la memoria del móvil, no la CPU. La app elige sola el nº de hilos " +
                    "más rápido de tu móvil (se mide al cargar el modelo por primera vez).",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = { vm.updateSettings { it.copy(threads = 0, tuneEpoch = it.tuneEpoch + 1) } }) {
                    Icon(Icons.Default.Speed, null); Spacer(Modifier.width(8.dp)); Text("Volver a medir la velocidad")
                }
                Text("Liberar el modelo de la RAM tras estar sin usar", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(3 to "3 min", 10 to "10 min", 30 to "30 min", 60 to "1 h", 0 to "Nunca").forEach { (m, lbl) ->
                        FilterChip(selected = s.idleMinutes == m, onClick = { vm.updateSettings { it.copy(idleMinutes = m) } }, label = { Text(lbl) })
                    }
                }
                Text("Tu conversación no se pierde: al escribir de nuevo el modelo se carga otra vez (unos segundos).",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                var kv by remember { mutableStateOf(vm.engine.stateBytes()) }
                Text("Memoria de conversaciones guardada en disco: ${formatBytes(kv)}. Sirve para retomar un chat largo sin " +
                    "volver a leerlo entero (más rápida la primera respuesta tras el reposo o al cambiar de chat).",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (kv > 0) TextButton(onClick = { vm.engine.deleteAllStates(); kv = vm.engine.stateBytes() }) { Text("Liberar ese espacio") }
            }

            Section("Generación") {
                SliderRow("Temperatura", "%.2f".format(s.temperature), s.temperature, 0f..2f, 39,
                    "Más alta = más creativo; 0 = determinista") { v -> vm.updateSettings { it.copy(temperature = (v * 20).toInt() / 20f) } }
                SliderRow("Top-p", "%.2f".format(s.topP), s.topP, 0.05f..1f, 18,
                    "Muestrea solo entre los tokens más probables que sumen p") { v -> vm.updateSettings { it.copy(topP = (v * 20).toInt() / 20f) } }
                SliderRow("Top-k", if (s.topK == 0) "desactivado" else "${s.topK}", s.topK.toFloat(), 0f..100f, 19,
                    "Nº máximo de candidatos por token (0 = sin límite)") { v -> vm.updateSettings { it.copy(topK = (v / 5).toInt() * 5) } }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Sin límite de longitud", style = MaterialTheme.typography.titleSmall)
                        Text("La respuesta sigue hasta que el modelo termine o se llene la memoria de la conversación. Siempre puedes pulsar Detener.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = s.maxTokens == 0, onCheckedChange = { on -> vm.updateSettings { it.copy(maxTokens = if (on) 0 else 1536) } })
                }
                if (s.maxTokens > 0) SliderRow("Máx. tokens de respuesta", "${s.maxTokens}", s.maxTokens.toFloat(), 64f..4096f, 62,
                    "Los modelos que razonan antes de responder (como LFM2.5) necesitan un valor alto, 1024 o más.") { v -> vm.updateSettings { it.copy(maxTokens = ((v / 64).toInt() * 64).coerceAtLeast(64)) } }
                Text("Razonamiento (modelos que piensan antes de responder)", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Sin límite" to -1, "Largo" to 1000, "Corto" to 300, "Nada" to 0).forEach { (label, v) ->
                        FilterChip(selected = s.thinkBudget == v, onClick = { vm.updateSettings { it.copy(thinkBudget = v) } }, label = { Text(label) })
                    }
                }
                Text("Limita cuánto «piensa» el modelo rápido antes de contestar. «Nada» es lo más rápido (bueno para traducir); " +
                    "«Corto» (unos 300 tokens) es un término medio; «Sin límite» da más calidad en problemas difíciles pero tarda. No afecta al modelo lento.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SliderRow("Penalización de repetición", if (s.repeatPenalty <= 1.0001f) "desactivada" else "%.2f".format(s.repeatPenalty),
                    s.repeatPenalty, 1.0f..1.3f, 29,
                    "Evita que el modelo repita palabras. 1,05 es lo habitual.") { v -> vm.updateSettings { it.copy(repeatPenalty = (v * 100).toInt() / 100f) } }
                Text("Estos ajustes (temperatura, top-p, top-k, penalización y máx. tokens) se guardan por separado para cada modelo.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { vm.resetModelSettings() }) { Text("Restablecer a los valores recomendados de este modelo") }

                SliderRow("Hilos de CPU", if (s.threads == 0) "automático" else "${s.threads}", s.threads.toFloat(), 0f..8f, 7,
                    "Automático usa solo los núcleos rápidos de tu procesador (lo mejor en casi todos los móviles). Si pruebas un número, mira los tok/s. Cambiarlo recarga el modelo.") { v ->
                    vm.updateSettings { it.copy(threads = v.toInt()) }
                }

                Text("Contexto máximo", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(2048, 4096, 8192, 16384).forEach { c ->
                        FilterChip(selected = s.contextSize == c, onClick = { vm.updateSettings { it.copy(contextSize = c) } },
                            label = { Text("$c") })
                    }
                }
                Text("Más contexto = más memoria de conversación pero más RAM. Cambiarlo recarga el modelo. " +
                        "Con 8 GB de RAM se recomienda 4096; con 12 GB, hasta 8192.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            // ------------------------------------------------ System prompt
            Section("System prompt") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SYSTEM_PRESETS.forEach { p ->
                        FilterChip(selected = s.presetId == p.id,
                            onClick = { vm.updateSettings { it.copy(presetId = p.id, systemPrompt = p.text) } },
                            label = { Text(p.name) })
                    }
                    FilterChip(selected = s.presetId == "custom", onClick = { vm.updateSettings { it.copy(presetId = "custom") } },
                        label = { Text("Personalizado") })
                }
                OutlinedTextField(
                    value = s.systemPrompt,
                    onValueChange = { t -> vm.updateSettings { it.copy(systemPrompt = t, presetId = "custom") } },
                    label = { Text("Instrucciones para el modelo") },
                    modifier = Modifier.fillMaxWidth(), minLines = 4, maxLines = 10,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Que el modelo conozca la app (experimental)", style = MaterialTheme.typography.titleSmall)
                        Text("Le explica al modelo cómo es NemoChat y tu configuración actual, para que pueda ayudarte a usarla. " +
                            "Añade unas 200 palabras al principio de cada chat nuevo, así que el primer mensaje tarda algo más.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = s.appAware, onCheckedChange = { on -> vm.updateSettings { it.copy(appAware = on) } })
                }
            }

            // ------------------------------------------------ Apariencia
            Section("Apariencia") {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf("Sistema", "Claro", "Oscuro").forEachIndexed { i, label ->
                        SegmentedButton(selected = s.themeMode == i, onClick = { vm.updateSettings { it.copy(themeMode = i) } },
                            shape = SegmentedButtonDefaults.itemShape(i, 3)) { Text(label) }
                    }
                }
            }

            // ------------------------------------------------ Datos
            Section("Datos") {
                OutlinedButton(onClick = { confirm = "historial" }, Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.DeleteSweep, null); Spacer(Modifier.width(8.dp)); Text("Borrar todas las conversaciones")
                }
                OutlinedButton(onClick = { confirm = "cache" }, Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.CleaningServices, null); Spacer(Modifier.width(8.dp)); Text("Borrar caché y descargas parciales")
                }
                OutlinedButton(onClick = { confirm = "modelo" }, Modifier.fillMaxWidth(), enabled = installed != null,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Icon(Icons.Default.Delete, null); Spacer(Modifier.width(8.dp)); Text("Eliminar modelo del dispositivo")
                }
            }
        }
    }

    confirm?.let { what ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(when (what) { "historial" -> "¿Borrar historial?"; "cache" -> "¿Borrar caché?"; else -> "¿Eliminar el modelo?" }) },
            text = { Text(when (what) {
                "historial" -> "Se eliminarán TODAS las conversaciones. No se puede deshacer."
                "cache" -> "Se borrarán los archivos temporales y las descargas a medias (tendrás que empezar esas descargas de cero)."
                else -> "Se liberará el espacio del modelo. Tendrás que volver a descargarlo para chatear."
            }) },
            confirmButton = {
                TextButton(onClick = {
                    when (what) {
                        "historial" -> { vm.clearHistory(); info = "Historial borrado" }
                        "cache" -> info = "Caché borrada (${formatBytes(vm.clearCache())} liberados)"
                        else -> { vm.models.deleteInstalled(); info = "Modelo eliminado" }
                    }
                    confirm = null
                }) { Text("Confirmar") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancelar") } },
        )
    }
    info?.let { msg ->
        AlertDialog(onDismissRequest = { info = null }, text = { Text(msg) },
            confirmButton = { TextButton(onClick = { info = null }) { Text("OK") } })
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

@Composable
private fun SliderRow(
    label: String, valueText: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int,
    hint: String?, onChange: (Float) -> Unit,
) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            Text(valueText, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        Slider(value = value.coerceIn(range), onValueChange = onChange, valueRange = range, steps = steps)
        if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
