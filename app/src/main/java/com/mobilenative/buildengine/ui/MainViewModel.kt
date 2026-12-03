package com.mobilenative.buildengine.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mobilenative.buildengine.build.BuildService
import com.mobilenative.buildengine.core.model.BuildRequest
import com.mobilenative.buildengine.core.model.BuildType
import com.mobilenative.buildengine.core.model.BuildVariant
import com.mobilenative.buildengine.core.model.OutputFormat
import com.mobilenative.buildengine.core.model.SigningConfig
import com.mobilenative.buildengine.core.util.CancellationToken
import com.mobilenative.buildengine.graph
import com.mobilenative.buildengine.project.StoredProject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class SigningMode { DEBUG_KEY, KEYSTORE }

data class BuildOptions(
    val type: BuildType = BuildType.KOTLIN_ANDROID,
    val variant: BuildVariant = BuildVariant.DEBUG,
    val format: OutputFormat = OutputFormat.APK,
    val signing: SigningMode = SigningMode.DEBUG_KEY,
    val keystoreName: String? = null,
    val keyAlias: String = "",
    val storePassword: String = "",
    val keyPassword: String = "",
)

data class UiState(
    val projects: List<StoredProject> = emptyList(),
    val selected: StoredProject? = null,
    val importing: Boolean = false,
    val options: BuildOptions = BuildOptions(),
    val message: String? = null,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    val toolchain = graph.toolchain.state
    val build = graph.buildRepository.status
    val logs = graph.buildRepository.logs
    val outputsRoot: File = graph.outputsRoot

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private var importCancel: CancellationToken? = null

    init {
        viewModelScope.launch { graph.toolchain.prepare() }
        refreshProjects(selectFirst = true)
    }

    fun retryToolchain(deep: Boolean) {
        viewModelScope.launch { graph.toolchain.prepare(deepVerify = deep) }
    }

    private fun refreshProjects(selectFirst: Boolean = false, select: StoredProject? = null) {
        viewModelScope.launch {
            val list = withContext(Dispatchers.IO) { graph.projects.list() }
            _ui.update { s ->
                val sel = select ?: s.selected?.let { cur -> list.firstOrNull { it.id == cur.id } }
                    ?: if (selectFirst) list.firstOrNull() else null
                s.copy(projects = list, selected = sel,
                    options = if (sel?.detectedType != null && sel != s.selected) s.options.copy(type = sel.detectedType) else s.options)
            }
        }
    }

    fun select(project: StoredProject) {
        _ui.update { it.copy(selected = project, options = it.options.copy(type = project.detectedType ?: it.options.type)) }
    }

    fun deleteSelected() {
        val p = _ui.value.selected ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { graph.projects.delete(p) }
            _ui.update { it.copy(selected = null) }
            refreshProjects(selectFirst = true)
        }
    }

    fun importZip(uri: Uri) = runImport { graph.projects.importZip(uri, it) }

    fun importFolder(uri: Uri) = runImport { graph.projects.importTree(uri, it) }

    private fun runImport(block: (CancellationToken) -> StoredProject) {
        if (_ui.value.importing) return
        val token = CancellationToken().also { importCancel = it }
        _ui.update { it.copy(importing = true, message = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { block(token) } }
            _ui.update { it.copy(importing = false, message = result.exceptionOrNull()?.let { e -> "Import failed: ${e.message}" }) }
            result.getOrNull()?.let { refreshProjects(select = it) }
        }
    }

    fun updateOptions(transform: (BuildOptions) -> BuildOptions) = _ui.update { it.copy(options = transform(it.options)) }

    fun importKeystore(uri: Uri) {
        viewModelScope.launch {
            val name = withContext(Dispatchers.IO) {
                runCatching {
                    val app = getApplication<Application>()
                    val display = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    } ?: "release.keystore"
                    val safe = display.replace(Regex("[^A-Za-z0-9._-]+"), "_")
                    graph.keystoresDir.mkdirs()
                    val dest = File(graph.keystoresDir, safe)
                    app.contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().use { input.copyTo(it) } }
                        ?: error("Cannot read keystore")
                    safe
                }
            }
            name.onSuccess { n -> updateOptions { it.copy(keystoreName = n, signing = SigningMode.KEYSTORE) } }
                .onFailure { e -> _ui.update { it.copy(message = "Keystore import failed: ${e.message}") } }
        }
    }

    fun dismissMessage() = _ui.update { it.copy(message = null) }

    fun startBuild() {
        val s = _ui.value
        val project = s.selected ?: return run { _ui.update { it.copy(message = "Select or import a project first") } }
        val o = s.options
        val signing = when (o.signing) {
            SigningMode.DEBUG_KEY -> SigningConfig.Debug
            SigningMode.KEYSTORE -> {
                val ks = o.keystoreName?.let { File(graph.keystoresDir, it) }
                if (ks == null || !ks.isFile) return run { _ui.update { it.copy(message = "Choose a keystore file first") } }
                SigningConfig.Keystore(ks, o.storePassword.toCharArray(), o.keyAlias.trim(),
                    (o.keyPassword.ifEmpty { o.storePassword }).toCharArray())
            }
        }
        val request = BuildRequest(
            projectDir = project.root,
            type = o.type,
            variant = o.variant,
            format = o.format,
            signing = signing,
            outputDir = File(outputsRoot, project.id),
            workDir = File(graph.workRoot, project.id),
        )
        if (!BuildService.start(getApplication(), BuildService.Job(project.name, request))) {
            _ui.update { it.copy(message = "A build is already running") }
        }
    }

    fun cancelBuild() = BuildService.cancel(getApplication())

    override fun onCleared() {
        importCancel?.cancel()
    }
}
