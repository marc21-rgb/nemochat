package com.nemochat.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nemochat.app.ui.ChatScreen
import com.nemochat.app.ui.ChatViewModel
import com.nemochat.app.ui.NemoTheme
import com.nemochat.app.ui.SettingsScreen

class MainActivity : ComponentActivity() {
    private val vm: ChatViewModel by viewModels()

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* opcional: la app funciona sin él */ }

    override fun onStop() {
        super.onStop()
        // Al salir de la app, guarda en disco la memoria de la conversación (se hace en el proceso del motor).
        try { (application as App).engine.saveState() } catch (_: Throwable) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)

        setContent {
            val settings by vm.settings.collectAsStateWithLifecycle()
            var showSettings by rememberSaveable { mutableStateOf(false) }
            var crash by remember { mutableStateOf((application as App).lastCrash()) }
            NemoTheme(settings.themeMode) {
                crash?.let { log ->
                    val clipboard = LocalClipboardManager.current
                    AlertDialog(
                        onDismissRequest = { (application as App).clearCrash(); crash = null },
                        title = { Text("La app se cerró inesperadamente") },
                        text = {
                            Column {
                                Text("Lo sentimos. Tu conversación está guardada. Si el problema se repite, copia el informe y envíalo para poder corregirlo.")
                                Spacer(Modifier.height(8.dp))
                                Text(log.take(600), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        },
                        confirmButton = { TextButton(onClick = { (application as App).clearCrash(); crash = null }) { Text("Cerrar") } },
                        dismissButton = { TextButton(onClick = { clipboard.setText(AnnotatedString(log)) }) { Text("Copiar informe") } },
                    )
                }
                if (showSettings) {
                    BackHandler { showSettings = false }
                    SettingsScreen(vm, onBack = { showSettings = false })
                } else {
                    ChatScreen(vm, onOpenSettings = { showSettings = true })
                }
            }
        }
    }
}
