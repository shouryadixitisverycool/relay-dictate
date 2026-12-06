package dev.relaydictate

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private lateinit var settings: Settings
    /** A server offered by a relaydictate://add link, waiting for confirmation. */
    private var offered by mutableStateOf<Server?>(null)

    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        settings = Settings(this)
        handleLink(intent)
        setContent {
            AppTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    SettingsScreen()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLink(intent)
    }

    private fun handleLink(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "relaydictate" || uri.host != "add") return
        val url = uri.getQueryParameter("url") ?: return
        offered = Server(
            name = uri.getQueryParameter("name") ?: Uri.parse(Server.normalizeUrl(url)).host ?: "Server",
            url = Server.normalizeUrl(url),
            kind = if (uri.getQueryParameter("kind") == "openai") ServerKind.OPENAI else ServerKind.T3,
            token = uri.getQueryParameter("token") ?: "",
            model = uri.getQueryParameter("model") ?: "",
        )
    }

    private fun accessibilityEnabled(): Boolean {
        val enabled = AndroidSettings.Secure.getString(contentResolver, AndroidSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        val me = ComponentName(this, DictationService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    @Composable
    private fun SettingsScreen() {
        var servers by remember { mutableStateOf(settings.servers) }
        var editing by remember { mutableStateOf<Server?>(null) }
        var micOk by remember { mutableStateOf(granted(Manifest.permission.RECORD_AUDIO)) }
        var notifOk by remember {
            mutableStateOf(Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS))
        }
        var a11yOk by remember { mutableStateOf(accessibilityEnabled()) }
        var snoozeUntil by remember { mutableStateOf(settings.snoozeUntil) }
        val testResults = remember { mutableStateMapOf<String, String>() }

        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            micOk = granted(Manifest.permission.RECORD_AUDIO)
            notifOk = Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)
            a11yOk = accessibilityEnabled()
            snoozeUntil = settings.snoozeUntil
        }

        fun save(list: List<Server>) {
            servers = list
            settings.servers = list
        }

        Column(
            Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Relay Dictate", style = MaterialTheme.typography.headlineMedium)
            Text(
                "Tap the floating mic in any app, speak, then tap the tick. Audio is transcribed on the " +
                    "first computer below that answers, and the text is typed where your cursor is.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            SectionTitle("Setup")
            Group {
                SetupRow("Microphone", micOk, "Allow") { askPermission.launch(Manifest.permission.RECORD_AUDIO) }
                if (Build.VERSION.SDK_INT >= 33) {
                    HorizontalDivider()
                    SetupRow("Notifications (shown while listening)", notifOk, "Allow") {
                        askPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                HorizontalDivider()
                SetupRow("Floating mic (accessibility service)", a11yOk, "Turn on") {
                    startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }

            SectionTitle("Transcribe on (tried in this order)")
            Group {
                if (servers.isEmpty()) {
                    Text(
                        "No servers yet. On a computer running T3 Code, run pair-t3.sh and scan the QR code, or add one by hand.",
                        Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                servers.forEachIndexed { i, s ->
                    if (i > 0) HorizontalDivider()
                    ServerRow(
                        server = s,
                        result = testResults[s.id],
                        canUp = i > 0,
                        canDown = i < servers.lastIndex,
                        onToggle = { on -> save(servers.map { if (it.id == s.id) it.copy(enabled = on) else it }) },
                        onUp = { save(servers.toMutableList().apply { add(i - 1, removeAt(i)) }) },
                        onDown = { save(servers.toMutableList().apply { add(i + 1, removeAt(i)) }) },
                        onEdit = { editing = s },
                        onTest = {
                            testResults[s.id] = "Testing…"
                            thread {
                                val r = runCatching { Transcriber(settings).status(s) }
                                    .fold({ "✓ $it" }, { "✗ ${Transcriber.describe(it)}" })
                                runOnUiThread { testResults[s.id] = r }
                            }
                        },
                    )
                }
            }
            FilledTonalButton(onClick = { editing = Server(name = "", url = "") }) {
                Icon(Icons.Default.Add, null)
                Spacer(Modifier.width(8.dp))
                Text("Add server")
            }

            SectionTitle("Transcription")
            Group {
                var cleanup by remember { mutableStateOf(settings.cleanup) }
                var fillers by remember { mutableStateOf(settings.removeFillers) }
                var context by remember { mutableStateOf(settings.sendContext) }
                SwitchRow("Clean up with AI", "Fixes punctuation, corrections like \"Tuesday, sorry, Wednesday\", and lists. Runs on the T3 Code server with its configured model.", cleanup) {
                    cleanup = it; settings.cleanup = it
                }
                HorizontalDivider()
                SwitchRow("Use the field's text as context", "Sends what is already in the text field to the cleanup model, to get names and terms right.", context) {
                    context = it; settings.sendContext = it
                }
                HorizontalDivider()
                SwitchRow("Remove filler words", "Drops um, uh and similar during transcription.", fillers) {
                    fillers = it; settings.removeFillers = it
                }
            }
            var language by remember { mutableStateOf(settings.language) }
            OutlinedTextField(
                value = language,
                onValueChange = { language = it.trim(); settings.language = it.trim() },
                label = { Text("Language code") },
                supportingText = { Text("\"en\", \"de\", … or \"auto\". Must be one the server's model supports.") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            var words by remember { mutableStateOf(settings.customWordsText) }
            OutlinedTextField(
                value = words,
                onValueChange = { words = it; settings.customWordsText = it },
                label = { Text("Dictionary") },
                supportingText = { Text("One per line. \"Term\" or \"Term: what it sounds like, another\". Example: \"Kubernetes: cube a net ease\"") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            var prompt by remember { mutableStateOf(settings.customPrompt) }
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it; settings.customPrompt = it },
                label = { Text("Custom cleanup instructions (optional)") },
                supportingText = { Text("Leave empty to use T3 Code's default cleanup prompt.") },
                minLines = 2,
                modifier = Modifier.fillMaxWidth(),
            )

            SectionTitle("Bubble")
            Group {
                var mode by remember { mutableStateOf(settings.bubbleMode) }
                ChoiceRow("Show while the keyboard is open", mode == "keyboard") { mode = "keyboard"; settings.bubbleMode = "keyboard" }
                HorizontalDivider()
                ChoiceRow("Always show", mode == "always") { mode = "always"; settings.bubbleMode = "always" }
                if (snoozeUntil > System.currentTimeMillis()) {
                    HorizontalDivider()
                    val until = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(snoozeUntil))
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Snoozed until $until", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        FilledTonalButton(onClick = { settings.snoozeUntil = 0L; snoozeUntil = 0L }) { Text("Show now") }
                    }
                }
            }
            Group {
                var insert by remember { mutableStateOf(settings.insertMode) }
                ChoiceRow("Type into the field (paste if the app refuses)", insert == "auto") { insert = "auto"; settings.insertMode = "auto" }
                HorizontalDivider()
                ChoiceRow("Always paste from the clipboard", insert == "paste") { insert = "paste"; settings.insertMode = "paste" }
            }
            Text(
                "Drag the bubble to move it and it snaps to the nearest side. Drop it on the snooze target at the bottom to hide it for an hour. Long-press it to open this screen.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            SectionTitle("Try it")
            var scratch by remember { mutableStateOf("") }
            OutlinedTextField(
                value = scratch,
                onValueChange = { scratch = it },
                label = { Text("Tap here, then tap the floating mic") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(24.dp))
        }

        editing?.let { s ->
            ServerDialog(
                initial = s,
                isNew = servers.none { it.id == s.id },
                onDismiss = { editing = null },
                onDelete = { save(servers.filter { it.id != s.id }); editing = null },
                onSave = { updated ->
                    save(if (servers.any { it.id == updated.id }) servers.map { if (it.id == updated.id) updated else it } else servers + updated)
                    editing = null
                },
            )
        }

        offered?.let { s ->
            AlertDialog(
                onDismissRequest = { offered = null },
                title = { Text("Add ${s.name}?") },
                text = { Text("Dictation will be sent to ${s.url} (${s.kind.label}).") },
                confirmButton = {
                    TextButton(onClick = {
                        // Re-pairing the same URL replaces its token instead of adding a duplicate.
                        val existing = servers.firstOrNull { it.url == s.url }
                        save(if (existing != null) servers.map { if (it.id == existing.id) s.copy(id = existing.id) else it } else servers + s)
                        offered = null
                    }) { Text("Add") }
                },
                dismissButton = { TextButton(onClick = { offered = null }) { Text("Cancel") } },
            )
        }
    }

    @Composable
    private fun ServerRow(
        server: Server, result: String?, canUp: Boolean, canDown: Boolean,
        onToggle: (Boolean) -> Unit, onUp: () -> Unit, onDown: () -> Unit, onEdit: () -> Unit, onTest: () -> Unit,
    ) {
        Column(Modifier.padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(server.name.ifBlank { "Unnamed" }, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "${server.url} · ${server.kind.label}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(checked = server.enabled, onCheckedChange = onToggle)
                Spacer(Modifier.width(8.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onTest) { Text("Test") }
                IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, "Edit") }
                IconButton(onClick = onUp, enabled = canUp) { Icon(Icons.Default.KeyboardArrowUp, "Move up") }
                IconButton(onClick = onDown, enabled = canDown) { Icon(Icons.Default.KeyboardArrowDown, "Move down") }
            }
            if (result != null) {
                Text(result, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp))
            }
        }
    }

    @Composable
    private fun ServerDialog(
        initial: Server, isNew: Boolean, onDismiss: () -> Unit, onDelete: () -> Unit, onSave: (Server) -> Unit,
    ) {
        var name by remember { mutableStateOf(initial.name) }
        var url by remember { mutableStateOf(initial.url) }
        var kind by remember { mutableStateOf(initial.kind) }
        var token by remember { mutableStateOf(initial.token) }
        var model by remember { mutableStateOf(initial.model) }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(if (isNew) "Add server" else "Edit server") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ServerKind.entries.forEach { k ->
                        Row(
                            Modifier.fillMaxWidth().selectable(kind == k) { kind = k },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = kind == k, onClick = { kind = k })
                            Text(k.label)
                        }
                    }
                    OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                    OutlinedTextField(
                        url, { url = it },
                        label = { Text("URL") },
                        placeholder = { Text(if (kind == ServerKind.T3) "http://100.124.90.55:3773" else "http://host:8000") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                    OutlinedTextField(
                        token, { token = it },
                        label = { Text(if (kind == ServerKind.T3) "Access token" else "API key (optional)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    )
                    if (kind == ServerKind.T3) {
                        Text(
                            "Get a token on that computer with:\nt3 auth session issue --scope orchestration:operate --ttl 365d --token-only",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    } else {
                        OutlinedTextField(model, { model = it }, label = { Text("Model") }, placeholder = { Text("whisper-1") }, singleLine = true)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = url.isNotBlank(),
                    onClick = {
                        val normalized = Server.normalizeUrl(url)
                        onSave(initial.copy(
                            name = name.ifBlank { Uri.parse(normalized).host ?: "Server" },
                            url = normalized, kind = kind, token = token.trim(), model = model.trim(),
                        ))
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                Row {
                    if (!isNew) TextButton(onClick = onDelete) {
                        Icon(Icons.Default.Delete, null)
                        Text("Delete")
                    }
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                }
            },
        )
    }
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = if (Build.VERSION.SDK_INT >= 31) {
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else if (dark) darkColorScheme() else lightColorScheme()
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 12.dp, start = 4.dp),
    )
}

@Composable
private fun Group(content: @Composable () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) { Column { content() } }
}

@Composable
private fun SetupRow(label: String, ok: Boolean, action: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        if (ok) Text("✓ Done", color = MaterialTheme.colorScheme.primary)
        else Button(onClick = onClick) { Text(action) }
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, onClick = onClick).padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}
