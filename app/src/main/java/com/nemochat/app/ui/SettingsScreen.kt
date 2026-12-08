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
    var confirm by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importLocal(uri)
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
                Text(installed?.let { "Activo: ${it.name} (${formatBytes(it.length())})" } ?: "No hay ningún modelo instalado",
                    style = MaterialTheme.typography.bodyMedium)
                val mi = remember { ActivityManager.MemoryInfo() }
                val am = LocalContext.current.getSystemService(ActivityManager::class.java)
                am.getMemoryInfo(mi)
                Text("Versión de la app: " + appVersion(androidx.compose.ui.platform.LocalContext.current),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (sysInfo.isNotBlank()) {
                    Text("Motor: " + sysInfo.replace(Regex("\\s+"), " ").trim(),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("Memoria del dispositivo: ${formatBytes(mi.totalMem)} totales · ${formatBytes(mi.availMem)} libres",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                when (val d = download) {
                    is DownloadState.Downloading -> DownloadProgress(d.done, d.total, d.bytesPerSec, d.retry, vm)
                    is DownloadState.Resolving -> { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()); Text("Buscando archivo…") }
                    is DownloadState.Importing -> { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()); Text("Importando… ${formatBytes(d.done)}") }
                    is DownloadState.Failed -> Text(d.message, color = MaterialTheme.colorScheme.error)
                    else -> {}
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
                TextButton(onClick = { url = com.nemochat.app.data.DEFAULT_MODEL_URL }) { Text("Restaurar modelo por defecto") }
                if (status is UiStatus.Error && !(status as UiStatus.Error).fromDownload) {
                    Text((status as UiStatus.Error).message, color = MaterialTheme.colorScheme.error)
                }
            }

            // ------------------------------------------------ Generación
            Section("Generación") {
                SliderRow("Temperatura", "%.2f".format(s.temperature), s.temperature, 0f..2f, 39,
                    "Más alta = más creativo; 0 = determinista") { v -> vm.updateSettings { it.copy(temperature = (v * 20).toInt() / 20f) } }
                SliderRow("Top-p", "%.2f".format(s.topP), s.topP, 0.05f..1f, 18,
                    "Muestrea solo entre los tokens más probables que sumen p") { v -> vm.updateSettings { it.copy(topP = (v * 20).toInt() / 20f) } }
                SliderRow("Top-k", if (s.topK == 0) "desactivado" else "${s.topK}", s.topK.toFloat(), 0f..100f, 19,
                    "Nº máximo de candidatos por token (0 = sin límite)") { v -> vm.updateSettings { it.copy(topK = (v / 5).toInt() * 5) } }
                SliderRow("Máx. tokens de respuesta", "${s.maxTokens}", s.maxTokens.toFloat(), 64f..4096f, 62,
                    null) { v -> vm.updateSettings { it.copy(maxTokens = (v / 64).toInt() * 64) } }

                SliderRow("Hilos de CPU", if (s.threads == 0) "automático" else "${s.threads}", s.threads.toFloat(), 0f..8f, 7,
                    "Automático usa solo los núcleos rápidos de tu procesador (lo mejor en casi todos los móviles). Si pruebas un número, mira los tok/s. Cambiarlo recarga el modelo.") { v ->
                    vm.updateSettings { it.copy(threads = v.toInt()) }
                }

                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Checkbox(checked = s.gpu, onCheckedChange = { v -> vm.updateSettings { it.copy(gpu = v) } })
                    Column(Modifier.weight(1f)) {
                        Text("Aceleración por GPU (experimental)", style = MaterialTheme.typography.titleSmall)
                        Text("Usa la GPU (Vulkan) junto con la CPU. Puede ir más rápido o más lento según tu móvil: " +
                            "compara los tok/s. Si falla, se desactiva sola. Recarga el modelo.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Checkbox(checked = s.turbo, onCheckedChange = { v -> vm.updateSettings { it.copy(turbo = v) } })
                    Column(Modifier.weight(1f)) {
                        Text("Modo Turbo ⚡", style = MaterialTheme.typography.titleSmall)
                        Text("Máxima prioridad, hilos en espera activa, rendimiento sostenido sin que el móvil baje la velocidad " +
                            "y CPU despierta mientras responde. Gasta más batería y calienta más. También está en el rayo de la barra superior.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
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
