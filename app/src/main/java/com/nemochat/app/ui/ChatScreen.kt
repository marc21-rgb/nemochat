package com.nemochat.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.*
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.input.pointer.pointerInput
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
import androidx.compose.ui.graphics.Color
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
    var toRename by remember { mutableStateOf<Conversation?>(null) }
    val contextUse by vm.contextUse.collectAsStateWithLifecycle()
    val prefill by vm.prefill.collectAsStateWithLifecycle()
    // En cuanto empiezas a escribir, si el modelo estaba dormido se carga ya (así no esperas al pulsar enviar)
    val asleep = (status as? UiStatus.Ready)?.asleep == true
    LaunchedEffect(input.isNotEmpty(), asleep) { if (input.isNotEmpty() && asleep) vm.prewarm() }
    val seenMax = remember(activeId) { messages.maxOfOrNull { it.id } ?: 0L }   // los mensajes ya existentes no se animan
    val lastMsg = messages.lastOrNull()
    val activity: String? = if (generating) when {
        lastMsg?.role == "assistant" && lastMsg.text.isNotEmpty() -> "Escribiendo…"
        lastMsg?.role == "assistant" && lastMsg.thought.isNotEmpty() -> "Pensando…"
        else -> "Preparando…"
    } else null
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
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
    // Seguir la respuesta solo mientras el usuario no haya subido a leer. Si arrastras hacia arriba se deja de
    // seguir; vuelve a seguir al llegar abajo, al enviar un mensaje o al pulsar el botón de bajar.
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect {
            when (it) {
                is androidx.compose.foundation.interaction.DragInteraction.Start -> follow = false
                is androidx.compose.foundation.interaction.DragInteraction.Stop,
                is androidx.compose.foundation.interaction.DragInteraction.Cancel -> if (!listState.canScrollForward) follow = true
                else -> {}
            }
        }
    }
    LaunchedEffect(messages.size) {
        follow = true
        if (messages.isNotEmpty()) { listState.scrollToItem(messages.size - 1); listState.scrollBy(100_000f) }
    }
    LaunchedEffect(messages.lastOrNull()?.text?.length, messages.lastOrNull()?.thought?.length) {
        if (follow && messages.isNotEmpty()) listState.scrollBy(100_000f)   // al final del mensaje, no a su principio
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
                onRename = { toRename = it },
                onSettings = { scope.launch { drawerState.close() }; onOpenSettings() },
            )
        },
    ) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            floatingActionButton = {
                AnimatedVisibility(
                    visible = messages.isNotEmpty() && !follow && listState.canScrollForward,
                    enter = fadeIn() + scaleIn(), exit = fadeOut() + scaleOut(),
                ) {
                    SmallFloatingActionButton(
                        onClick = { follow = true; scope.launch { listState.scrollBy(100_000f) } },
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) { Icon(Icons.Default.ArrowDownward, "Ir al final") }
                }
            },
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    navigationIcon = {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) { Icon(Icons.Default.Menu, "Conversaciones") }
                    },
                    title = {
                        val modelList by vm.models.models.collectAsStateWithLifecycle()
                        val activeModel by vm.models.installed.collectAsStateWithLifecycle()
                        var drag by remember { mutableFloatStateOf(0f) }
                        Column(
                            Modifier.pointerInput(modelList, activeModel) {
                                // Deslizar el título a izquierda/derecha cambia de modelo (como los modos de Bing Chat)
                                detectHorizontalDragGestures(
                                    onDragStart = { drag = 0f },
                                    onDragEnd = {
                                        val i = modelList.indexOfFirst { it.absolutePath == activeModel?.absolutePath }
                                        if (modelList.size > 1 && i >= 0 && kotlin.math.abs(drag) > 120f) {
                                            val n = if (drag < 0) (i + 1) % modelList.size else (i - 1 + modelList.size) % modelList.size
                                            vm.selectModel(modelList[n])
                                        }
                                    },
                                ) { _, amount -> drag += amount }
                            }
                        ) {
                            Text(conversations.firstOrNull { it.id == activeId }?.title ?: "NemoChat",
                                style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                StatusLine(status, activity)
                                if (modelList.isNotEmpty()) {
                                    Spacer(Modifier.width(10.dp))
                                    ModelPicker(modelList, activeModel, onSelect = vm::selectModel, onMore = onOpenSettings)
                                }
                            }
                        }
                    },
                    actions = {
                        val ctx = androidx.compose.ui.platform.LocalContext.current
                        IconButton(enabled = messages.isNotEmpty(), onClick = {
                            val text = messages.filter { !it.isError }.joinToString("\n\n") { (if (it.role == "user") "Yo: " else "NemoChat: ") + it.text }
                            val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(android.content.Intent.EXTRA_TEXT, text) }
                            try { ctx.startActivity(android.content.Intent.createChooser(send, "Compartir conversación")) } catch (_: Exception) {}
                        }) { Icon(Icons.Default.Share, "Compartir conversación") }
                        IconButton(onClick = vm::newChat, enabled = messages.isNotEmpty()) { Icon(Icons.Default.Add, "Nuevo chat") }
                        IconButton(onClick = onOpenSettings) { Icon(Icons.Default.Settings, "Configuración") }
                    },
                )
            },
            bottomBar = {
                Column {
                    if (messages.isNotEmpty()) ContextBar(contextUse)
                    InputBar(
                        value = input, onValueChange = { input = it },
                        enabled = status is UiStatus.Ready,
                        generating = generating,
                        onSend = {
                            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                            vm.send(input); input = ""
                        },
                        onStop = vm::stop,
                    )
                }
            },
        ) { pad ->
            Box(Modifier.padding(pad).fillMaxSize()) {
                if (status !is UiStatus.Ready && messages.isEmpty()) {
                    ModelSetupCard(status, vm, Modifier.align(Alignment.Center))
                } else {
                    Column(Modifier.fillMaxSize()) {
                        if (status !is UiStatus.Ready) ModelSetupCard(status, vm, Modifier.padding(12.dp), compact = true)
                        if (messages.isEmpty()) {
                            EmptyChat(ready = status is UiStatus.Ready, onPick = { input = it }, modifier = Modifier.weight(1f).fillMaxWidth())
                        } else {
                            LazyColumn(
                                state = listState, modifier = Modifier.weight(1f).fillMaxWidth(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                items(messages, key = { it.id }) { m ->
                                    val isLast = m == messages.last()
                                    Column(Modifier.entrance(m.id > seenMax)) {
                                        Bubble(m, typing = generating && isLast && m.role == "assistant" && m.text.isEmpty(), loadingModel = status is UiStatus.Loading,
                                            streaming = generating && isLast && m.role == "assistant" && m.text.isNotEmpty(),
                                            prefill = if (isLast) prefill else null)
                                        val canRegen = isLast && !generating && status is UiStatus.Ready
                                        val showFooter = m.role == "assistant" && !m.isError && m.text.isNotEmpty() && !(generating && isLast)
                                        if (m.cut != 0 && showFooter) {
                                            Text(
                                                if (m.cut == 3) "⚠ Respuesta cortada: se llenó la memoria de la conversación. Sube el «Contexto máximo» en Ajustes o empieza un chat nuevo."
                                                else "⚠ Respuesta cortada: llegó al límite de «Máx. tokens de respuesta».",
                                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.padding(start = 4.dp, top = 4.dp),
                                            )
                                        }
                                        if (showFooter || canRegen) {
                                            MessageFooter(
                                                m = m, showCopy = showFooter,
                                                regenLabel = if (canRegen) (if (m.role == "assistant") "Regenerar" else "Responder") else null,
                                                onCopy = { copyMessage(m.text) }, onRegen = vm::regenerate,
                                                onContinue = if (m.cut == 2 && canRegen) vm::continueReply else null,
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

    toRename?.let { c ->
        var name by remember(c.id) { mutableStateOf(c.title) }
        AlertDialog(
            onDismissRequest = { toRename = null },
            title = { Text("Renombrar conversación") },
            text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true) },
            confirmButton = { TextButton(onClick = { vm.renameChat(c.id, name); toRename = null }) { Text("Guardar") } },
            dismissButton = { TextButton(onClick = { toRename = null }) { Text("Cancelar") } },
        )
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
    onNew: () -> Unit, onOpen: (Long) -> Unit, onDelete: (Conversation) -> Unit, onRename: (Conversation) -> Unit, onSettings: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    ModalDrawerSheet(drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest) {
        Text("Conversaciones", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 24.dp, top = 24.dp, bottom = 12.dp))
        FilledTonalButton(onClick = onNew, modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth()) {
            Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text("Nuevo chat")
        }
        OutlinedTextField(
            value = query, onValueChange = { query = it }, singleLine = true,
            placeholder = { Text("Buscar chats") },
            leadingIcon = { Icon(Icons.Default.Search, null) },
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp).fillMaxWidth(),
        )
        LazyColumn(Modifier.weight(1f)) {
            items(list.filter { query.isBlank() || it.title.contains(query.trim(), ignoreCase = true) }, key = { it.id }) { c ->
                NavigationDrawerItem(
                    label = { Text(c.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    selected = c.id == activeId,
                    onClick = { onOpen(c.id) },
                    badge = {
                        Row {
                            IconButton(onClick = { onRename(c) }) { Icon(Icons.Default.Edit, "Renombrar conversación") }
                            IconButton(onClick = { onDelete(c) }) { Icon(Icons.Default.DeleteOutline, "Borrar conversación") }
                        }
                    },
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

/** Selector de modelo (modo) junto al estado: toca para elegir, o desliza el título. */
@Composable
private fun ModelPicker(models: List<java.io.File>, active: java.io.File?, onSelect: (java.io.File) -> Unit, onMore: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val label = active?.let { com.nemochat.app.data.prettyModel(it.name).first } ?: "Modelo"
    Box {
        Surface(onClick = { open = true }, shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(Modifier.padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp))
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            models.forEach { f ->
                val (t, d) = com.nemochat.app.data.prettyModel(f.name)
                DropdownMenuItem(
                    text = { Column { Text(t, style = MaterialTheme.typography.titleSmall); Text(d, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) } },
                    leadingIcon = { if (f.absolutePath == active?.absolutePath) Icon(Icons.Default.Check, null) },
                    onClick = { open = false; onSelect(f) },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(text = { Text("Descargar más modelos…") }, leadingIcon = { Icon(Icons.Default.Download, null) },
                onClick = { open = false; onMore() })
        }
    }
}

@Composable
private fun StatusLine(status: UiStatus, activity: String? = null) {
    val (baseLabel, color) = when (status) {
        is UiStatus.NotInstalled -> "Sin modelo" to MaterialTheme.colorScheme.onSurfaceVariant
        is UiStatus.Resolving -> "Descargando…" to MaterialTheme.colorScheme.tertiary
        is UiStatus.Downloading -> {
            val pct = if (status.s.total > 0) " ${(status.s.done * 100 / status.s.total)} %" else ""
            "Descargando$pct" to MaterialTheme.colorScheme.tertiary
        }
        is UiStatus.Importing -> "Importando…" to MaterialTheme.colorScheme.tertiary
        is UiStatus.Loading -> "Cargando…" to MaterialTheme.colorScheme.tertiary
        is UiStatus.Ready -> (if (status.asleep) "En reposo" else "Listo") to MaterialTheme.colorScheme.tertiary
        is UiStatus.Error -> "Error" to MaterialTheme.colorScheme.error
    }
    val label = if (status is UiStatus.Ready && !status.asleep && activity != null) activity else baseLabel
    val busy = (status is UiStatus.Ready && activity != null) || status is UiStatus.Loading || status is UiStatus.Downloading ||
        status is UiStatus.Resolving || status is UiStatus.Importing
    val t = rememberInfiniteTransition(label = "dot")
    val k by t.animateFloat(0f, 1f, infiniteRepeatable(tween(if (busy) 650 else 2600, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "dotK")
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).graphicsLayer {
            val s = 1f + (if (busy) 0.5f else 0.15f) * k
            scaleX = s; scaleY = s; alpha = 1f - 0.35f * k
        }.clip(CircleShape).background(color))
        Spacer(Modifier.width(6.dp))
        Crossfade(targetState = label, label = "statusText") { l ->
            Text(l, style = MaterialTheme.typography.labelMedium, color = color, maxLines = 1, softWrap = false)
        }
        val ver = appVersion(androidx.compose.ui.platform.LocalContext.current).removePrefix("compilación ")
        if (ver.isNotBlank()) Text("  ·  v$ver", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false)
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
private fun MessageFooter(m: ChatMessage, showCopy: Boolean, regenLabel: String?, onCopy: () -> Unit, onRegen: () -> Unit, onContinue: (() -> Unit)? = null) {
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
        if (onContinue != null) {
            TextButton(onClick = onContinue) { Text("Continuar") }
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
    val ideas = listOf("Traduce al español: ", "Resume este texto: ", "Corrige la ortografía de: ", "Explícame algo interesante")
    Column(modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        AliveOrb(size = 84.dp, busy = !ready)
        Spacer(Modifier.height(12.dp))
        Text("¿En qué puedo ayudarte?", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text("Todo se ejecuta en tu teléfono, sin conexión.", style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ideas.forEachIndexed { i, idea ->
                SuggestionChip(onClick = { onPick(idea) }, enabled = ready, shape = RoundedCornerShape(16.dp), label = { Text(idea) },
                    modifier = Modifier.entrance(true, 250L + 130L * i))
            }
        }
    }
}

// --------------------------------------------------------------------------- burbujas

@Composable
private fun Bubble(m: ChatMessage, typing: Boolean, loadingModel: Boolean = false, streaming: Boolean = false, prefill: Pair<Int, Int>? = null) {
    val isUser = m.role == "user"
    when {
        isUser -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(22.dp),
                modifier = Modifier.widthIn(max = 300.dp)) {
                SelectionContainer {
                    Text(m.text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp))
                }
            }
        }
        m.isError -> Surface(color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Text(m.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(14.dp))
        }
        // Respuesta del modelo: sin burbuja, a todo el ancho, como en ChatGPT
        else -> Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (m.thought.isNotEmpty()) ThoughtBlock(m.thought, live = typing)
            if (typing && m.thought.isEmpty()) {
                if (loadingModel) Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Cargando el modelo en memoria…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else Row(verticalAlignment = Alignment.CenterVertically) {
                    AliveOrb(size = 30.dp, busy = true)
                    if (prefill != null && prefill.second > 0) {
                        Spacer(Modifier.width(10.dp))
                        Text("Leyendo tu mensaje… ${prefill.first * 100 / prefill.second} %", style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else if (m.text.isNotEmpty()) {
                SelectionContainer { MarkdownText(m.text) }
                if (streaming) AliveOrb(size = 18.dp, busy = true)
            }
        }
    }
}

/** Bloque desplegable con el razonamiento del modelo. Abierto mientras piensa; se pliega al empezar la respuesta. */
@Composable
private fun ThoughtBlock(thought: String, live: Boolean) {
    var expanded by remember { mutableStateOf(live) }
    LaunchedEffect(live) { expanded = live }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth(),
        onClick = { expanded = !expanded }) {
        Column(Modifier.padding(12.dp).animateContentSize()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (live) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                else Icon(Icons.Default.Psychology, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Text(if (live) "Pensando…" else "Razonamiento", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f).pulse(live))
                Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (expanded) {
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(thought, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

// --------------------------------------------------------------------------- entrada

/** Barra fina con lo llena que está la memoria (contexto) de la conversación; solo aparece a partir del 50 %. */
@Composable
private fun ContextBar(use: Float) {
    val shown = use >= 0.5f
    val p by animateFloatAsState(use.coerceIn(0f, 1f), label = "ctxProgress")
    AnimatedVisibility(visible = shown, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
        ContextBarContent(use, p)
    }
}

@Composable
private fun ContextBarContent(use: Float, shownProgress: Float) {
    val warn = use >= 0.85f
    val color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    val pct = (use * 100).toInt().coerceAtMost(999)
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(top = 4.dp)) {
        Text(
            if (warn) "Memoria de la conversación casi llena (~$pct %). Empieza un chat nuevo o sube el «Contexto máximo» en Ajustes."
            else "Memoria de la conversación: ~$pct %",
            style = MaterialTheme.typography.labelSmall, color = color,
        )
        Spacer(Modifier.height(3.dp))
        LinearProgressIndicator(
            progress = { shownProgress }, color = color, trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
        )
    }
}

@Composable
private fun InputBar(
    value: String, onValueChange: (String) -> Unit, enabled: Boolean, generating: Boolean,
    onSend: () -> Unit, onStop: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.background) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp),
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Row(Modifier.padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.Bottom) {
                TextField(
                    value = value, onValueChange = onValueChange,
                    modifier = Modifier.weight(1f), enabled = !generating,
                    placeholder = { Text(if (enabled) "Pregunta lo que quieras" else "Esperando al modelo…") },
                    maxLines = 6,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                        disabledContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                        disabledIndicatorColor = Color.Transparent,
                    ),
                )
                val canSend = enabled && value.isNotBlank()
                val sendScale by animateFloatAsState(if (generating || canSend) 1f else 0.88f, spring(dampingRatio = 0.5f), label = "sendScale")
                FilledIconButton(
                    onClick = if (generating) onStop else onSend,
                    enabled = generating || canSend,
                    modifier = Modifier.padding(bottom = 4.dp).size(40.dp).scale(sendScale),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                ) {
                    Crossfade(targetState = generating, label = "sendIcon") { g ->
                        if (g) Icon(Icons.Default.Stop, "Detener generación", Modifier.size(20.dp))
                        else Icon(Icons.Default.ArrowUpward, "Enviar", Modifier.size(22.dp))
                    }
                }
            }
        }
    }
}
