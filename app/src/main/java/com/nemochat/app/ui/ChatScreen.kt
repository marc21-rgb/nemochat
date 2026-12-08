package com.nemochat.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nemochat.app.data.ChatMessage
import com.nemochat.app.data.Conversation
import com.nemochat.app.data.formatBytes
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(vm: ChatViewModel, onOpenSettings: () -> Unit) {
    val messages by vm.messages.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    val generating by vm.generating.collectAsStateWithLifecycle()
    val conversations by vm.conversations.collectAsStateWithLifecycle()
    val activeId by vm.activeId.collectAsStateWithLifecycle()
    var input by rememberSaveable { mutableStateOf("") }
    var toDelete by remember { mutableStateOf<Conversation?>(null) }
    val listState = rememberLazyListState()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val clipboard = LocalClipboardManager.current
    val copyMessage: (String) -> Unit = { text ->
        clipboard.setText(AnnotatedString(text))
        scope.launch { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar("Mensaje copiado", duration = SnackbarDuration.Short) }
    }

    // Evita que la pantalla se apague (y el sistema pause la app) mientras el modelo escribe
    val view = LocalView.current
    DisposableEffect(generating) {
        view.keepScreenOn = generating
        onDispose { view.keepScreenOn = false }
    }

    // Scroll suave al final cuando llegan mensajes o tokens nuevos
    LaunchedEffect(messages.size, messages.lastOrNull()?.text?.length) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }
    BackHandler(drawerState.isOpen) { scope.launch { drawerState.close() } }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ChatDrawer(
                list = conversations, activeId = activeId,
                onNew = { vm.newChat(); scope.launch { drawerState.close() } },
                onOpen = { vm.openChat(it); scope.launch { drawerState.close() } },
                onDelete = { toDelete = it },
                onSettings = { scope.launch { drawerState.close() }; onOpenSettings() },
            )
        },
    ) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) { Icon(Icons.Default.Menu, "Conversaciones") }
                    },
                    title = {
                        Column {
                            Text(conversations.firstOrNull { it.id == activeId }?.title ?: "NemoChat",
                                style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            StatusLine(status)
                        }
                    },
                    actions = {
                        val turbo by vm.settings.collectAsStateWithLifecycle()
                        IconButton(onClick = { vm.updateSettings { it.copy(turbo = !it.turbo) } }) {
                            Icon(Icons.Default.Bolt, "Modo Turbo",
                                tint = if (turbo.turbo) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = vm::newChat, enabled = messages.isNotEmpty()) { Icon(Icons.Default.Add, "Nuevo chat") }
                        IconButton(onClick = onOpenSettings) { Icon(Icons.Default.Settings, "Configuración") }
                    },
                )
            },
            bottomBar = {
                InputBar(
                    value = input, onValueChange = { input = it },
                    enabled = status is UiStatus.Ready,
                    generating = generating,
                    onSend = { vm.send(input); input = "" },
                    onStop = vm::stop,
                )
            },
        ) { pad ->
            Box(Modifier.padding(pad).fillMaxSize()) {
                if (status !is UiStatus.Ready && messages.isEmpty()) {
                    ModelSetupCard(status, vm, Modifier.align(Alignment.Center))
                } else {
                    Column(Modifier.fillMaxSize()) {
                        if (status !is UiStatus.Ready) ModelSetupCard(status, vm, Modifier.padding(12.dp), compact = true)
                        if (messages.isEmpty()) {
                            EmptyChat(ready = status is UiStatus.Ready, onPick = vm::send, modifier = Modifier.weight(1f).fillMaxWidth())
                        } else {
                            LazyColumn(
                                state = listState, modifier = Modifier.weight(1f).fillMaxWidth(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(messages, key = { it.id }) { m ->
                                    val isLast = m == messages.last()
                                    Column {
                                        Bubble(m, typing = generating && isLast && m.role == "assistant" && m.text.isEmpty())
                                        val canRegen = isLast && !generating && status is UiStatus.Ready
                                        val showFooter = m.role == "assistant" && !m.isError && m.text.isNotEmpty() && !(generating && isLast)
                                        if (showFooter || canRegen) {
                                            MessageFooter(
                                                m = m, showCopy = showFooter,
                                                regenLabel = if (canRegen) (if (m.role == "assistant") "Regenerar" else "Responder") else null,
                                                onCopy = { copyMessage(m.text) }, onRegen = vm::regenerate,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    toDelete?.let { c ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("¿Borrar conversación?") },
            text = { Text("«${c.title}» se eliminará de forma permanente.") },
            confirmButton = { TextButton(onClick = { vm.deleteChat(c.id); toDelete = null }) { Text("Borrar") } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancelar") } },
        )
    }
}

@Composable
private fun ChatDrawer(
    list: List<Conversation>, activeId: Long,
    onNew: () -> Unit, onOpen: (Long) -> Unit, onDelete: (Conversation) -> Unit, onSettings: () -> Unit,
) {
    ModalDrawerSheet {
        Text("Conversaciones", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 24.dp, top = 24.dp, bottom = 12.dp))
        FilledTonalButton(onClick = onNew, modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth()) {
            Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text("Nuevo chat")
        }
        Spacer(Modifier.height(12.dp))
        LazyColumn(Modifier.weight(1f)) {
            items(list, key = { it.id }) { c ->
                NavigationDrawerItem(
                    label = { Text(c.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    selected = c.id == activeId,
                    onClick = { onOpen(c.id) },
                    badge = { IconButton(onClick = { onDelete(c) }) { Icon(Icons.Default.DeleteOutline, "Borrar conversación") } },
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
        }
        HorizontalDivider()
        NavigationDrawerItem(
            label = { Text("Configuración") }, icon = { Icon(Icons.Default.Settings, null) },
            selected = false, onClick = onSettings,
            modifier = Modifier.padding(12.dp).navigationBarsPadding(),
        )
    }
}

// --------------------------------------------------------------------------- estado

fun appVersion(ctx: android.content.Context): String = try {
    ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
} catch (_: Exception) { "" }

@Composable
private fun StatusLine(status: UiStatus) {
    val (label, color) = when (status) {
        is UiStatus.NotInstalled -> "Sin modelo" to MaterialTheme.colorScheme.onSurfaceVariant
        is UiStatus.Resolving -> "Descargando…" to MaterialTheme.colorScheme.tertiary
        is UiStatus.Downloading -> {
            val pct = if (status.s.total > 0) " ${(status.s.done * 100 / status.s.total)} %" else ""
            "Descargando$pct" to MaterialTheme.colorScheme.tertiary
        }
        is UiStatus.Importing -> "Importando…" to MaterialTheme.colorScheme.tertiary
        is UiStatus.Loading -> "Cargando modelo…" to MaterialTheme.colorScheme.tertiary
        is UiStatus.Ready -> (if (status.asleep) "En reposo (RAM libre)" else "Listo") to MaterialTheme.colorScheme.primary
        is UiStatus.Error -> "Error" to MaterialTheme.colorScheme.error
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = color)
        val ver = appVersion(androidx.compose.ui.platform.LocalContext.current).removePrefix("compilación ")
        if (ver.isNotBlank()) Text("  ·  v$ver", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun ModelSetupCard(status: UiStatus, vm: ChatViewModel, modifier: Modifier = Modifier, compact: Boolean = false) {
    var showLinkDialog by remember { mutableStateOf(false) }
    ElevatedCard(modifier.fillMaxWidth().padding(if (compact) 0.dp else 20.dp)) {
        Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (status) {
                is UiStatus.NotInstalled -> {
                    Icon(Icons.Default.CloudDownload, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
                    Text("Necesitas descargar el modelo", style = MaterialTheme.typography.titleMedium)
                    Text("Son unos 4 GB. Se recomienda usar Wi-Fi. Después la app funciona 100 % sin conexión.",
                        textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = vm::retry) { Icon(Icons.Default.Download, null); Spacer(Modifier.width(8.dp)); Text("Descargar modelo") }
                    OutlinedButton(onClick = { showLinkDialog = true }) { Icon(Icons.Default.Link, null); Spacer(Modifier.width(8.dp)); Text("Usar otro enlace") }
                }
                is UiStatus.Resolving -> {
                    CircularProgressIndicator()
                    Text("Buscando el archivo del modelo…")
                    TextButton(onClick = vm.models::cancel) { Text("Cancelar") }
                }
                is UiStatus.Downloading -> DownloadProgress(status.s.done, status.s.total, status.s.bytesPerSec, status.s.retry, vm)
                is UiStatus.Importing -> {
                    val p = if (status.s.total > 0) status.s.done.toFloat() / status.s.total else null
                    Text("Importando modelo…", style = MaterialTheme.typography.titleMedium)
                    if (p != null) LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth()) else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(formatBytes(status.s.done))
                }
                is UiStatus.Loading -> {
                    CircularProgressIndicator()
                    Text("Cargando el modelo en memoria…")
                    Text("Puede tardar unos segundos.", style = MaterialTheme.typography.bodySmall)
                }
                is UiStatus.Error -> {
                    Icon(Icons.Default.ErrorOutline, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.error)
                    Text(if (status.fromDownload) "Error de descarga" else "No se pudo cargar el modelo",
                        style = MaterialTheme.typography.titleMedium)
                    Text(status.message, style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = vm::retry) { Icon(Icons.Default.Refresh, null); Spacer(Modifier.width(8.dp)); Text("Reintentar") }
                    if (status.fromDownload) {
                        OutlinedButton(onClick = { showLinkDialog = true }) {
                            Icon(Icons.Default.Link, null); Spacer(Modifier.width(8.dp)); Text("Pegar enlace directo a un .gguf")
                        }
                    }
                }
                is UiStatus.Ready -> {}
            }
        }
    }

    if (showLinkDialog) {
        var link by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showLinkDialog = false },
            title = { Text("Enlace del modelo") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Pega el enlace directo a un archivo .gguf. En Hugging Face: abre el archivo dentro del repositorio " +
                            "y copia la dirección de esa página (o el enlace de descarga).", style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(
                        value = link, onValueChange = { link = it }, singleLine = true,
                        placeholder = { Text("https://huggingface.co/…/modelo.gguf") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = link.isNotBlank(), onClick = { vm.downloadFrom(link); showLinkDialog = false }) { Text("Descargar") }
            },
            dismissButton = { TextButton(onClick = { showLinkDialog = false }) { Text("Cancelar") } },
        )
    }
}

/** Barra de progreso con porcentaje, tamaño y velocidad. Reutilizada en Configuración. */
@Composable
fun DownloadProgress(done: Long, total: Long, speed: Long, retry: Int, vm: ChatViewModel) {
    val p = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
    Text(if (retry > 0) "Reintentando… (intento $retry)" else "Descargando modelo", style = MaterialTheme.typography.titleMedium)
    if (p != null) LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)))
    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    val pct = if (p != null) "${(p * 100).toInt()} %" else ""
    val eta = if (speed > 0 && total > 0) {
        val s = (total - done) / speed
        "  ·  quedan ${if (s >= 3600) "${s / 3600} h ${s % 3600 / 60} min" else if (s >= 60) "${s / 60} min" else "$s s"}"
    } else ""
    Text("$pct  ·  ${formatBytes(done)} / ${if (total > 0) formatBytes(total) else "?"}", style = MaterialTheme.typography.bodyMedium)
    Text("${formatBytes(speed)}/s$eta", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    TextButton(onClick = vm.models::cancel) { Text("Pausar / cancelar") }
}

// --------------------------------------------------------------------------- pie de mensaje / vacío

/** Copiar (un toque), velocidad de generación y regenerar. */
@Composable
private fun MessageFooter(m: ChatMessage, showCopy: Boolean, regenLabel: String?, onCopy: () -> Unit, onRegen: () -> Unit) {
    Row(Modifier.padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (showCopy) {
            IconButton(onClick = onCopy, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.ContentCopy, "Copiar mensaje", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (m.tps > 0f) {
                Text("%.1f tok/s · %d tokens".format(m.tps, m.tokens), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
            }
        }
        if (regenLabel != null) {
            TextButton(onClick = onRegen) {
                Icon(Icons.Default.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(regenLabel)
            }
        }
    }
}

/** Pantalla vacía con sugerencias para empezar con un toque. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmptyChat(ready: Boolean, onPick: (String) -> Unit, modifier: Modifier = Modifier) {
    val ideas = listOf("Explícame algo interesante", "Ayúdame a escribir un correo", "Dame ideas para la cena", "Resume un concepto difícil")
    Column(modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Icon(Icons.Default.AutoAwesome, null, Modifier.size(44.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(12.dp))
        Text("¿En qué puedo ayudarte?", style = MaterialTheme.typography.headlineSmall)
        Text("Todo se ejecuta en tu teléfono, sin conexión.", style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ideas.forEach { idea -> SuggestionChip(onClick = { onPick(idea) }, enabled = ready, label = { Text(idea) }) }
        }
    }
}

// --------------------------------------------------------------------------- burbujas

@Composable
private fun Bubble(m: ChatMessage, typing: Boolean) {
    val isUser = m.role == "user"
    val bg = when {
        m.isError -> MaterialTheme.colorScheme.errorContainer
        isUser -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val fg = when {
        m.isError -> MaterialTheme.colorScheme.onErrorContainer
        isUser -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start) {
        Surface(
            color = bg, contentColor = fg,
            shape = RoundedCornerShape(20.dp, 20.dp, if (isUser) 4.dp else 20.dp, if (isUser) 20.dp else 4.dp),
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            Box(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                if (typing) TypingDots() else SelectionContainer {
                    // Markdown solo en respuestas del modelo; tus mensajes y los errores van en texto plano
                    if (isUser || m.isError) Text(m.text, style = MaterialTheme.typography.bodyLarge)
                    else MarkdownText(m.text)
                }
            }
        }
    }
}

@Composable
private fun TypingDots() {
    val t = rememberInfiniteTransition(label = "typing")
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.height(22.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(3) { i ->
            val a by t.animateFloat(0.25f, 1f,
                infiniteRepeatable(keyframes { durationMillis = 900; 0.25f at 0; 1f at 300; 0.25f at 600 }, RepeatMode.Restart, StartOffset(i * 150)),
                label = "dot$i")
            Box(Modifier.size(8.dp).alpha(a).clip(CircleShape).background(MaterialTheme.colorScheme.onSurfaceVariant))
        }
    }
}

// --------------------------------------------------------------------------- entrada

@Composable
private fun InputBar(
    value: String, onValueChange: (String) -> Unit, enabled: Boolean, generating: Boolean,
    onSend: () -> Unit, onStop: () -> Unit,
) {
    Surface(tonalElevation = 3.dp) {
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = value, onValueChange = onValueChange,
                modifier = Modifier.weight(1f), enabled = enabled && !generating,
                placeholder = { Text(if (enabled) "Escribe un mensaje…" else "Esperando al modelo…") },
                shape = RoundedCornerShape(24.dp), maxLines = 5,
            )
            if (generating) {
                FilledIconButton(onClick = onStop, Modifier.size(52.dp),
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.error)) {
                    Icon(Icons.Default.Stop, "Detener generación")
                }
            } else {
                FilledIconButton(onClick = onSend, Modifier.size(52.dp), enabled = enabled && value.isNotBlank()) {
                    Icon(Icons.AutoMirrored.Filled.Send, "Enviar")
                }
            }
        }
    }
}
