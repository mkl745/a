package com.mobilenative.buildengine.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobilenative.buildengine.build.BuildStatus
import com.mobilenative.buildengine.build.LogLine
import com.mobilenative.buildengine.core.model.ArtifactKind
import com.mobilenative.buildengine.core.model.BuildArtifact
import com.mobilenative.buildengine.core.model.BuildType
import com.mobilenative.buildengine.core.model.BuildVariant
import com.mobilenative.buildengine.core.model.LogLevel
import com.mobilenative.buildengine.core.model.OutputFormat
import com.mobilenative.buildengine.core.util.formatBytes
import com.mobilenative.buildengine.toolchain.ToolchainState
import java.io.File

@Composable
fun MainScreen(vm: MainViewModel, requestNotificationPermission: () -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val toolchain by vm.toolchain.collectAsStateWithLifecycle()
    val build by vm.build.collectAsStateWithLifecycle()
    val logs by vm.logs.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val pickZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::importZip) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> uri?.let(vm::importFolder) }
    val pickKeystore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::importKeystore) }
    var saveSource by remember { mutableStateOf<File?>(null) }
    val saveCopy = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val src = saveSource
        if (uri != null && src != null) {
            runCatching { ApkActions.copyTo(context, src, uri) }
                .onSuccess { Toast.makeText(context, "Saved ${src.name}", Toast.LENGTH_SHORT).show() }
                .onFailure { Toast.makeText(context, "Save failed: ${it.message}", Toast.LENGTH_LONG).show() }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Mobile Native Build Engine", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)

        ToolchainCard(toolchain, onRetry = { vm.retryToolchain(deep = true) })

        // ---- Project ----
        Section("Project") {
            ProjectPicker(ui.projects, ui.selected?.id, onSelect = vm::select)
            ui.selected?.let {
                Text("${it.source} · detected: ${it.detectedType?.displayName ?: "unknown"}", style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { pickFolder.launch(null) }, enabled = !ui.importing && !build.running) { Text("Select folder") }
                OutlinedButton(onClick = { pickZip.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
                    enabled = !ui.importing && !build.running) { Text("Select ZIP") }
                if (ui.selected != null) TextButton(onClick = vm::deleteSelected, enabled = !build.running) { Text("Remove") }
            }
            if (ui.importing) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Importing…", style = MaterialTheme.typography.bodySmall) }
        }

        // ---- Options ----
        Section("Build type") {
            ChipRow(BuildType.entries, ui.options.type, { it.displayName }) { t -> vm.updateOptions { it.copy(type = t) } }
            val flutterReason = (toolchain as? ToolchainState.Ready)?.flutterUnavailableReason
            if (ui.options.type == BuildType.FLUTTER && flutterReason != null) {
                Text("Flutter builds are unavailable: $flutterReason", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            ChipRow(BuildVariant.entries, ui.options.variant, { it.id.replaceFirstChar(Char::uppercase) }) { v -> vm.updateOptions { it.copy(variant = v) } }
            ChipRow(OutputFormat.entries, ui.options.format, { if (it == OutputFormat.APK) "APK" else "AAB (bundle)" }) { f -> vm.updateOptions { it.copy(format = f) } }
            ChipRow(SigningMode.entries, ui.options.signing, { if (it == SigningMode.DEBUG_KEY) "Debug key" else "Release keystore" }) { m ->
                vm.updateOptions { it.copy(signing = m) }
            }
            if (ui.options.signing == SigningMode.KEYSTORE) KeystoreFields(ui.options, vm, onPick = { pickKeystore.launch(arrayOf("*/*")) })
        }

        // ---- Build ----
        val ready = toolchain is ToolchainState.Ready
        if (!build.running) {
            Button(
                onClick = { requestNotificationPermission(); vm.startBuild() },
                enabled = ready && ui.selected != null && !ui.importing,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (ui.options.format == OutputFormat.AAB) "Build AAB" else "Build APK") }
        } else {
            OutlinedButton(onClick = vm::cancelBuild, modifier = Modifier.fillMaxWidth()) { Text("Cancel build") }
        }
        ui.message?.let { msg ->
            Text(msg, color = MaterialTheme.colorScheme.error)
            LaunchedEffect(msg) { kotlinx.coroutines.delay(8000); vm.dismissMessage() }
        }

        ProgressAndResult(build, vm.outputsRoot,
            onInstall = { ApkActions.install(context, it) },
            onShare = { ApkActions.share(context, it) },
            onSave = { saveSource = it; saveCopy.launch(it.name) })

        ErrorsSection(build)
        LogSection(logs, build.running)
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        content()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> ChipRow(values: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        values.forEach { v -> FilterChip(selected = v == selected, onClick = { onSelect(v) }, label = { Text(label(v)) }) }
    }
}

@Composable
private fun ToolchainCard(state: ToolchainState, onRetry: () -> Unit) {
    val (text, isError) = when (state) {
        ToolchainState.Checking -> "Checking embedded toolchain…" to false
        is ToolchainState.Installing -> "Setting up toolchain: ${state.stage} (${(state.fraction * 100).toInt()}%)" to false
        is ToolchainState.Ready -> state.summary to false
        is ToolchainState.Missing -> state.reason to true
        is ToolchainState.Failed -> state.message to true
    }
    Card(colors = CardDefaults.cardColors(containerColor = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(12.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(text, style = MaterialTheme.typography.bodySmall)
            when (state) {
                is ToolchainState.Installing -> LinearProgressIndicator(progress = { state.fraction }, modifier = Modifier.fillMaxWidth())
                ToolchainState.Checking -> LinearProgressIndicator(Modifier.fillMaxWidth())
                is ToolchainState.Failed -> TextButton(onClick = onRetry) { Text("Verify & retry") }
                else -> {}
            }
        }
    }
}

@Composable
private fun ProjectPicker(projects: List<com.mobilenative.buildengine.project.StoredProject>, selectedId: String?,
                          onSelect: (com.mobilenative.buildengine.project.StoredProject) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val selected = projects.firstOrNull { it.id == selectedId }
    Box {
        OutlinedButton(onClick = { open = true }, enabled = projects.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
            Text(selected?.name ?: if (projects.isEmpty()) "No project imported yet" else "Select project")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            projects.forEach { p ->
                DropdownMenuItem(text = { Text("${p.name}  (${p.detectedType?.displayName ?: "?"})") }, onClick = { onSelect(p); open = false })
            }
        }
    }
}

@Composable
private fun KeystoreFields(o: BuildOptions, vm: MainViewModel, onPick: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = onPick) { Text(o.keystoreName ?: "Choose keystore (.jks/.p12/.bks)") }
    }
    OutlinedTextField(o.keyAlias, { v -> vm.updateOptions { it.copy(keyAlias = v) } }, label = { Text("Key alias") },
        singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(o.storePassword, { v -> vm.updateOptions { it.copy(storePassword = v) } }, label = { Text("Keystore password") },
        singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
    OutlinedTextField(o.keyPassword, { v -> vm.updateOptions { it.copy(keyPassword = v) } }, label = { Text("Key password (blank = same)") },
        singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
}

@Composable
private fun ProgressAndResult(build: BuildStatus, outputsRoot: File, onInstall: (File) -> Unit, onShare: (File) -> Unit, onSave: (File) -> Unit) {
    if (build.running) {
        LinearProgressIndicator(progress = { build.fraction }, modifier = Modifier.fillMaxWidth())
        Text(build.stage, style = MaterialTheme.typography.bodySmall)
    }
    val result = build.result ?: return
    HorizontalDivider()
    if (!result.success) {
        Text(build.stage, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
        result.failureMessage?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) } }
    } else {
        Text("${build.stage} in ${result.durationMs / 1000}s", color = Color(0xFF2E7D32), fontWeight = FontWeight.SemiBold)
    }
    result.artifacts.filter { it.kind != ArtifactKind.LOG || !result.success }.forEach { ArtifactRow(it, onInstall, onShare, onSave) }
    result.artifacts.firstOrNull { it.kind == ArtifactKind.LOG && result.success }?.let { ArtifactRow(it, onInstall, onShare, onSave) }
    Text("Output folder: ${outputsRoot.path}", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ArtifactRow(a: BuildArtifact, onInstall: (File) -> Unit, onShare: (File) -> Unit, onSave: (File) -> Unit) {
    Column {
        SelectionContainer {
            Text("${a.description}: ${a.file.path} (${formatBytes(a.file.length())})", style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (a.kind == ArtifactKind.APK) Button(onClick = { onInstall(a.file) }) { Text("Install") }
            OutlinedButton(onClick = { onShare(a.file) }) { Text("Share") }
            OutlinedButton(onClick = { onSave(a.file) }) { Text("Save copy…") }
        }
    }
}

@Composable
private fun ErrorsSection(build: BuildStatus) {
    if (build.errors.isEmpty()) return
    Section("Compile errors (${build.errors.size})") {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                build.errors.take(100).forEach { d ->
                    Text(d.format(), color = MaterialTheme.colorScheme.error, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun LogSection(logs: List<LogLine>, running: Boolean) {
    if (logs.isEmpty()) return
    Section("Build log") {
        val listState = rememberLazyListState()
        LaunchedEffect(logs.size, running) { if (logs.isNotEmpty()) listState.scrollToItem(logs.size - 1) }
        Box(
            Modifier
                .fillMaxWidth()
                .height(320.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(6.dp)
        ) {
            SelectionContainer {
                LazyColumn(state = listState, modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    items(logs, key = { it.id }) { line ->
                        Text(
                            line.text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            softWrap = false,
                            color = when (line.level) {
                                LogLevel.ERROR -> MaterialTheme.colorScheme.error
                                LogLevel.WARN -> Color(0xFFB26A00)
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(24.dp))
}
