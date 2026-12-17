package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.local.AgentMessageEntity
import com.example.data.local.CommandSnippetEntity
import com.example.data.local.ConnectionProfile
import com.example.data.local.GravityDatabase
import com.example.data.local.TerminalLogEntity
import com.example.data.network.BridgeClient
import com.example.data.network.BridgeResult
import com.example.data.network.BridgeScriptGenerator
import com.example.data.network.CronRunLogEntry
import com.example.data.network.CronStatusResponse
import com.example.data.network.FileContentResponse
import com.example.data.network.FileEntry
import com.example.data.network.HealthResponse
import com.example.data.network.SimpleStatusResponse
import com.example.data.network.TreeResponse
import com.example.data.repository.GravityRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface ConnectionStatus {
    data class Offline(val reason: String? = null) : ConnectionStatus
    data object Connecting : ConnectionStatus
    data class Connected(val health: HealthResponse, val latencyMs: Long) : ConnectionStatus
}

data class CodeEditorState(
    val isOpen: Boolean = false,
    val filePath: String = "",
    val fileName: String = "",
    val language: String = "text",
    val content: String = "",
    val originalContent: String = "",
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    val error: String? = null
) {
    val hasUnsavedChanges: Boolean get() = content != originalContent
}

enum class AgentMode(val key: String, val label: String) {
    CHAT("chat", "Chat"),
    CODE("code", "Code"),
    PLAN("plan", "Plan"),
    EXPLAIN("explain", "Explain"),
    REVIEW("review", "Review"),
    RAW("raw", "Raw CLI")
}

@OptIn(ExperimentalCoroutinesApi::class)
class GravityViewModel(application: Application) : AndroidViewModel(application) {

    private val database = GravityDatabase.getInstance(application)
    private val repository = GravityRepository(
        profileDao = database.profileDao(),
        agentMessageDao = database.agentMessageDao(),
        terminalLogDao = database.terminalLogDao(),
        snippetDao = database.snippetDao(),
        bridgeClient = BridgeClient()
    )

    val profiles: StateFlow<List<ConnectionProfile>> = repository.profiles
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeProfile: StateFlow<ConnectionProfile?> = repository.activeProfile
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val snippets: StateFlow<List<CommandSnippetEntity>> = repository.snippets
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val agentMessages: StateFlow<List<AgentMessageEntity>> = activeProfile
        .flatMapLatest { profile ->
            if (profile != null) repository.observeAgentMessages(profile.id) else flowOf(emptyList())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val terminalLogs: StateFlow<List<TerminalLogEntity>> = activeProfile
        .flatMapLatest { profile ->
            if (profile != null) repository.observeTerminalLogs(profile.id) else flowOf(emptyList())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Ephemeral 256-bit bridge session key held strictly in memory (never written to SQLite). */
    private val _bridgeSessionToken = MutableStateFlow("")
    val bridgeSessionToken: StateFlow<String> = _bridgeSessionToken.asStateFlow()

    private val _connectionStatus = MutableStateFlow<ConnectionStatus>(ConnectionStatus.Offline())
    val connectionStatus: StateFlow<ConnectionStatus> = _connectionStatus.asStateFlow()

    private val _cronStatus = MutableStateFlow<CronStatusResponse?>(null)
    val cronStatus: StateFlow<CronStatusResponse?> = _cronStatus.asStateFlow()

    private val _cronLogs = MutableStateFlow<List<CronRunLogEntry>>(emptyList())
    val cronLogs: StateFlow<List<CronRunLogEntry>> = _cronLogs.asStateFlow()

    private val _isCronBusy = MutableStateFlow(false)
    val isCronBusy: StateFlow<Boolean> = _isCronBusy.asStateFlow()

    private val _currentCwd = MutableStateFlow("/root/workspace")
    val currentCwd: StateFlow<String> = _currentCwd.asStateFlow()

    private val _selectedAgentMode = MutableStateFlow(AgentMode.CHAT)
    val selectedAgentMode: StateFlow<AgentMode> = _selectedAgentMode.asStateFlow()

    private val _continueAgentThread = MutableStateFlow(true)
    val continueAgentThread: StateFlow<Boolean> = _continueAgentThread.asStateFlow()

    private val _agentExtraArgs = MutableStateFlow("")
    val agentExtraArgs: StateFlow<String> = _agentExtraArgs.asStateFlow()

    private val _agentDraftPrompt = MutableStateFlow("")
    val agentDraftPrompt: StateFlow<String> = _agentDraftPrompt.asStateFlow()

    private val _isAgentRunning = MutableStateFlow(false)
    val isAgentRunning: StateFlow<Boolean> = _isAgentRunning.asStateFlow()

    private val _isShellRunning = MutableStateFlow(false)
    val isShellRunning: StateFlow<Boolean> = _isShellRunning.asStateFlow()

    private val _fileTree = MutableStateFlow(FileTreeState())
    val fileTree: StateFlow<FileTreeState> = _fileTree.asStateFlow()

    private val _codeEditor = MutableStateFlow(CodeEditorState())
    val codeEditor: StateFlow<CodeEditorState> = _codeEditor.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    init {
        viewModelScope.launch {
            repository.ensureDefaultsSeeded()
        }
        viewModelScope.launch {
            activeProfile.collect { profile ->
                if (profile != null) {
                    val ws = profile.workspacePath.ifBlank { "/root/workspace" }
                    _currentCwd.value = ws
                    _fileTree.update { it.copy(rootPath = ws) }
                }
            }
        }
    }

    override fun onCleared() {
        repository.cancelAllRuns()
        _bridgeSessionToken.value = ""
        super.onCleared()
    }

    fun hasActiveBridgeToken(): Boolean =
        BridgeScriptGenerator.isValidSessionToken(_bridgeSessionToken.value)

    fun setBridgeSessionToken(token: String) {
        _bridgeSessionToken.value = token.trim()
    }

    fun clearBridgeSessionToken() {
        _bridgeSessionToken.value = ""
        _connectionStatus.value = ConnectionStatus.Offline("Session token cleared")
    }

    fun consumeSnackbar() {
        _snackbarMessage.value = null
    }

    fun showMessage(msg: String) {
        _snackbarMessage.value = msg
    }

    fun probeConnection() {
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        if (!BridgeScriptGenerator.isValidSessionToken(token)) {
            val msg = "Paste the 64-hex ephemeral session key printed by agy_bridge.py first."
            _connectionStatus.value = ConnectionStatus.Offline(msg)
            showMessage(msg)
            return
        }
        viewModelScope.launch {
            _connectionStatus.value = ConnectionStatus.Connecting
            when (val res = repository.probeHealth(profile, token)) {
                is BridgeResult.Success -> {
                    val health = res.data.health
                    _connectionStatus.value = ConnectionStatus.Connected(health, res.data.latencyMs)
                    repository.markConnectedNow(profile.id)
                    val ws = health.workspace.ifBlank { profile.workspacePath }
                    _currentCwd.value = ws
                    loadWorkspaceTree(ws)
                    refreshCronState(profile, token)
                    val agyTag = if (health.agyAvailable) "Antigravity ready" else "agy CLI not in PATH"
                    showMessage("Connected via mutual HMAC (${res.data.latencyMs}ms) • $agyTag")
                }
                is BridgeResult.Failure -> {
                    _connectionStatus.value = ConnectionStatus.Offline(res.message)
                    showMessage(res.message)
                }
            }
        }
    }

    fun revokeBridgeSession(reason: String = "user_revoked") {
        viewModelScope.launch {
            val msg = gatewayRevokeBridge(reason)
            showMessage(msg)
        }
    }

    suspend fun gatewayRevokeBridge(reason: String = "user_revoked"): String {
        val profile = activeProfile.value
        val token = _bridgeSessionToken.value
        repository.cancelAllRuns()
        _isAgentRunning.value = false
        _isShellRunning.value = false
        val message = if (profile != null && BridgeScriptGenerator.isValidSessionToken(token)) {
            when (val res = repository.revokeSession(profile, token, reason)) {
                is BridgeResult.Success -> {
                    "Bridge session revoked (${res.data.killedProcesses} active process group(s) killed)"
                }
                is BridgeResult.Failure -> {
                    "Local session token cleared (${res.message})"
                }
            }
        } else {
            "Local bridge session token cleared"
        }
        _bridgeSessionToken.value = ""
        _cronStatus.value = null
        _cronLogs.value = emptyList()
        _connectionStatus.value = ConnectionStatus.Offline("Session revoked — restart agy_bridge.py for a new key")
        return message
    }

    private suspend fun refreshCronState(profile: ConnectionProfile, token: String) {
        when (val st = repository.fetchCronStatus(profile, token)) {
            is BridgeResult.Success -> _cronStatus.value = st.data
            is BridgeResult.Failure -> Unit
        }
        when (val logs = repository.fetchCronLogs(profile, token, limit = 10)) {
            is BridgeResult.Success -> _cronLogs.value = logs.data.entries
            is BridgeResult.Failure -> Unit
        }
    }

    fun refreshCron() {
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        if (!BridgeScriptGenerator.isValidSessionToken(token)) return
        viewModelScope.launch {
            refreshCronState(profile, token)
        }
    }

    fun armCron(ttlSec: Int = 1200) {
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        if (!BridgeScriptGenerator.isValidSessionToken(token)) {
            showMessage("No active bridge session key.")
            return
        }
        viewModelScope.launch {
            _isCronBusy.value = true
            try {
                when (val res = repository.armCron(profile, token, ttlSec)) {
                    is BridgeResult.Success -> {
                        _cronStatus.value = res.data
                        showMessage(res.data.message.ifBlank { "Cron scheduler armed (${ttlSec}s)" })
                    }
                    is BridgeResult.Failure -> showMessage(res.message)
                }
            } finally {
                _isCronBusy.value = false
            }
        }
    }

    fun revokeAllCron(reason: String = "operator_one_tap_revoke") {
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        if (!BridgeScriptGenerator.isValidSessionToken(token)) {
            showMessage("No active bridge session key.")
            return
        }
        viewModelScope.launch {
            _isCronBusy.value = true
            try {
                when (val res = repository.revokeCron(profile, token, reason, disableJobs = true)) {
                    is BridgeResult.Success -> {
                        showMessage(res.data.message.ifBlank { "All cron jobs revoked & disabled" })
                        refreshCronState(profile, token)
                    }
                    is BridgeResult.Failure -> showMessage(res.message)
                }
            } finally {
                _isCronBusy.value = false
            }
        }
    }

    fun toggleCronJob(jobId: String, enabled: Boolean) {
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        if (!BridgeScriptGenerator.isValidSessionToken(token)) return
        viewModelScope.launch {
            _isCronBusy.value = true
            try {
                when (val res = repository.updateCronJob(profile, token, jobId, enabled = enabled)) {
                    is BridgeResult.Success -> {
                        _cronStatus.value = res.data
                        showMessage(if (enabled) "Enabled cron job '$jobId'" else "Disabled cron job '$jobId'")
                    }
                    is BridgeResult.Failure -> showMessage(res.message)
                }
            } finally {
                _isCronBusy.value = false
            }
        }
    }

    fun toggleCronJobEmergency(jobId: String, emergency: Boolean) {
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        if (!BridgeScriptGenerator.isValidSessionToken(token)) return
        viewModelScope.launch {
            _isCronBusy.value = true
            try {
                when (val res = repository.updateCronJob(profile, token, jobId, emergency = emergency)) {
                    is BridgeResult.Success -> {
                        _cronStatus.value = res.data
                        showMessage(
                            if (emergency) "Emergency quiet-hours override ON for '$jobId'"
                            else "Emergency quiet-hours override OFF for '$jobId'"
                        )
                    }
                    is BridgeResult.Failure -> showMessage(res.message)
                }
            } finally {
                _isCronBusy.value = false
            }
        }
    }

    fun runCronJobNow(jobId: String) {
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        if (!BridgeScriptGenerator.isValidSessionToken(token)) return
        viewModelScope.launch {
            _isCronBusy.value = true
            try {
                when (val res = repository.runCronJob(profile, token, jobId)) {
                    is BridgeResult.Success -> {
                        showMessage(res.data.message.ifBlank { "Cron job '$jobId' finished" })
                        refreshCronState(profile, token)
                    }
                    is BridgeResult.Failure -> {
                        showMessage(res.message)
                        refreshCronState(profile, token)
                    }
                }
            } finally {
                _isCronBusy.value = false
            }
        }
    }

    fun resetBridgeCircuitBreaker() {
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        if (!BridgeScriptGenerator.isValidSessionToken(token)) {
            showMessage("No active bridge session key.")
            return
        }
        viewModelScope.launch {
            when (val res = repository.resetCircuitBreaker(profile, token)) {
                is BridgeResult.Success -> {
                    showMessage("Bridge circuit breaker reset")
                    probeConnection()
                }
                is BridgeResult.Failure -> showMessage(res.message)
            }
        }
    }

    fun selectProfile(profile: ConnectionProfile) {
        viewModelScope.launch {
            repository.cancelAllRuns()
            _bridgeSessionToken.value = ""
            repository.selectProfile(profile.id)
            _connectionStatus.value = ConnectionStatus.Offline()
            _currentCwd.value = profile.workspacePath
            _fileTree.value = FileTreeState(rootPath = profile.workspacePath)
            _codeEditor.value = CodeEditorState()
        }
    }

    fun saveProfile(profile: ConnectionProfile, setAsActive: Boolean = true) {
        viewModelScope.launch {
            repository.saveProfile(profile, setAsActive = setAsActive)
            showMessage("Saved profile \"${profile.name}\"")
        }
    }

    fun deleteProfile(profile: ConnectionProfile) {
        viewModelScope.launch {
            if (profiles.value.size <= 1) {
                showMessage("At least one connection profile is required")
                return@launch
            }
            repository.deleteProfile(profile.id)
            val remaining = profiles.value.firstOrNull { it.id != profile.id }
            if (profile.isActive && remaining != null) {
                repository.selectProfile(remaining.id)
            }
            showMessage("Deleted \"${profile.name}\"")
        }
    }

    fun setAgentMode(mode: AgentMode) {
        _selectedAgentMode.value = mode
    }

    fun setContinueAgentThread(enabled: Boolean) {
        _continueAgentThread.value = enabled
    }

    fun setAgentExtraArgs(args: String) {
        _agentExtraArgs.value = args
    }

    fun setAgentDraftPrompt(draft: String) {
        _agentDraftPrompt.value = draft
    }

    fun sendAgentPrompt(rawPrompt: String) {
        val prompt = rawPrompt.trim()
        val profile = activeProfile.value ?: return
        if (prompt.isBlank() || _isAgentRunning.value) return

        _agentDraftPrompt.value = ""
        val mode = _selectedAgentMode.value
        val cwd = _currentCwd.value.ifBlank { profile.workspacePath }
        val extraArgs = _agentExtraArgs.value.trim()
        val continueThread = _continueAgentThread.value

        viewModelScope.launch {
            executeAgentPrompt(profile, prompt, mode, cwd, extraArgs, continueThread)
        }
    }

    suspend fun gatewayRunAgent(
        prompt: String,
        mode: AgentMode,
        cwd: String
    ): BridgeResult<AgentMessageEntity> {
        val profile = activeProfile.value
            ?: return BridgeResult.Failure("No active connection profile", code = 400)
        return executeAgentPrompt(profile, prompt.trim(), mode, cwd, extraArgs = "", continueThread = false)
    }

    private suspend fun executeAgentPrompt(
        profile: ConnectionProfile,
        prompt: String,
        mode: AgentMode,
        cwd: String,
        extraArgs: String,
        continueThread: Boolean = false
    ): BridgeResult<AgentMessageEntity> {
        val token = _bridgeSessionToken.value
        if (!BridgeScriptGenerator.isValidSessionToken(token)) {
            val msg = "No active bridge session key. Paste the ephemeral key on Connect."
            showMessage(msg)
            return BridgeResult.Failure(msg, code = 401, errorCode = "missing_token")
        }
        _isAgentRunning.value = true
        try {
            repository.insertAgentMessage(
                AgentMessageEntity(
                    profileId = profile.id,
                    role = "user",
                    promptMode = mode.key,
                    content = prompt,
                    workingDir = cwd
                )
            )
            val agentMsgId = repository.insertAgentMessage(
                AgentMessageEntity(
                    profileId = profile.id,
                    role = "agent",
                    promptMode = mode.key,
                    content = "",
                    commandExecuted = "${profile.agyCommand} …",
                    workingDir = cwd
                )
            )

            val stdoutBuf = StringBuilder()
            val stderrBuf = StringBuilder()
            var executedCmd = "${profile.agyCommand} -p ..."
            var exitCode: Int? = null
            var durationMs = 0L

            val result = repository.streamAgyPrompt(
                profile = profile,
                sessionToken = token,
                prompt = prompt,
                cwd = cwd,
                mode = mode.key,
                extraArgs = extraArgs,
                continueThread = continueThread
            ) { event ->
                when (event.type) {
                    "meta" -> {
                        if (event.command.isNotBlank()) executedCmd = event.command
                    }
                    "stdout" -> stdoutBuf.append(event.data)
                    "stderr" -> stderrBuf.append(event.data)
                    "done" -> {
                        exitCode = event.exitCode
                        durationMs = event.durationMs
                    }
                }
                repository.updateAgentMessage(
                    id = agentMsgId,
                    content = stdoutBuf.toString(),
                    stderr = stderrBuf.toString(),
                    exitCode = exitCode,
                    durationMs = durationMs,
                    commandExecuted = executedCmd
                )
            }

            if (result is BridgeResult.Failure) {
                if (stderrBuf.isNotEmpty()) stderrBuf.append("\n")
                stderrBuf.append(result.message)
                repository.updateAgentMessage(
                    id = agentMsgId,
                    content = stdoutBuf.toString(),
                    stderr = stderrBuf.toString(),
                    exitCode = exitCode ?: -1,
                    durationMs = durationMs,
                    commandExecuted = executedCmd
                )
                if (result.code == 401 || _connectionStatus.value !is ConnectionStatus.Connected) {
                    _connectionStatus.value = ConnectionStatus.Offline(result.message)
                }
                return result
            }
            return BridgeResult.Success(
                AgentMessageEntity(
                    id = agentMsgId,
                    profileId = profile.id,
                    role = "agent",
                    promptMode = mode.key,
                    content = stdoutBuf.toString(),
                    commandExecuted = executedCmd,
                    stderr = stderrBuf.toString(),
                    exitCode = exitCode ?: 0,
                    durationMs = durationMs,
                    workingDir = cwd
                )
            )
        } finally {
            _isAgentRunning.value = false
        }
    }

    fun stopAgentRun() {
        repository.cancelAgentRun()
        _isAgentRunning.value = false
        val profile = activeProfile.value
        val token = _bridgeSessionToken.value
        if (profile != null && BridgeScriptGenerator.isValidSessionToken(token)) {
            viewModelScope.launch { repository.cancelBridgeProcesses(profile, token) }
        }
    }

    fun cancelAllActiveRuns() {
        repository.cancelAllRuns()
        _isAgentRunning.value = false
        _isShellRunning.value = false
        val profile = activeProfile.value
        val token = _bridgeSessionToken.value
        if (profile != null && BridgeScriptGenerator.isValidSessionToken(token)) {
            viewModelScope.launch { repository.cancelBridgeProcesses(profile, token) }
        }
    }

    fun clearAgentHistory() {
        val profile = activeProfile.value ?: return
        viewModelScope.launch {
            repository.clearAgentMessages(profile.id)
            showMessage("Cleared Antigravity session log")
        }
    }

    suspend fun gatewayFetchTree(rootPath: String, depth: Int = 2): BridgeResult<TreeResponse> {
        val profile = activeProfile.value ?: return BridgeResult.Failure("No active connection profile", code = 400)
        return repository.fetchTree(profile, _bridgeSessionToken.value, rootPath, depth)
    }

    suspend fun gatewayReadFile(path: String): BridgeResult<FileContentResponse> {
        val profile = activeProfile.value ?: return BridgeResult.Failure("No active connection profile", code = 400)
        return repository.readFile(profile, _bridgeSessionToken.value, path)
    }

    suspend fun gatewaySaveFile(path: String, content: String): BridgeResult<SimpleStatusResponse> {
        val profile = activeProfile.value ?: return BridgeResult.Failure("No active connection profile", code = 400)
        return repository.saveFile(profile, _bridgeSessionToken.value, path, content)
    }

    suspend fun gatewayDeleteFile(path: String): BridgeResult<SimpleStatusResponse> {
        val profile = activeProfile.value ?: return BridgeResult.Failure("No active connection profile", code = 400)
        return repository.deleteEntry(profile, _bridgeSessionToken.value, path, confirm = true)
    }

    fun loadWorkspaceTree(rootPath: String? = null) {
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        val targetRoot = (rootPath ?: _fileTree.value.rootPath).ifBlank { profile.workspacePath }
        viewModelScope.launch {
            _fileTree.update { it.copy(rootPath = targetRoot, isLoadingRoot = true, error = null) }
            when (val res = repository.fetchTree(profile, token, targetRoot, depth = 2)) {
                is BridgeResult.Success -> {
                    val data = res.data
                    val existingExpanded = _fileTree.value.expandedPaths
                    val autoExpand = if (existingExpanded.isEmpty()) {
                        data.directories[data.root]
                            .orEmpty()
                            .filter { it.isDir && it.name in setOf("src", "app", "lib", "pkg", "cmd") }
                            .map { it.path }
                            .toSet()
                    } else {
                        existingExpanded
                    }
                    _fileTree.update {
                        it.copy(
                            rootPath = data.root,
                            parentPath = data.parent,
                            childrenByPath = data.directories,
                            expandedPaths = autoExpand,
                            loadingPaths = emptySet(),
                            isLoadingRoot = false,
                            error = null
                        )
                    }
                    _currentCwd.value = data.root
                }
                is BridgeResult.Failure -> {
                    _fileTree.update {
                        it.copy(isLoadingRoot = false, error = res.message)
                    }
                }
            }
        }
    }

    fun toggleDirectoryExpanded(dirPath: String) {
        val state = _fileTree.value
        if (dirPath in state.expandedPaths) {
            _fileTree.update { it.copy(expandedPaths = it.expandedPaths - dirPath) }
            return
        }
        _fileTree.update { it.copy(expandedPaths = it.expandedPaths + dirPath) }
        if (dirPath !in state.childrenByPath) {
            fetchDirectoryChildren(dirPath)
        }
    }

    fun refreshDirectoryNode(dirPath: String) {
        fetchDirectoryChildren(dirPath)
    }

    private fun fetchDirectoryChildren(dirPath: String) {
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        viewModelScope.launch {
            _fileTree.update { it.copy(loadingPaths = it.loadingPaths + dirPath, error = null) }
            when (val res = repository.listFiles(profile, token, dirPath)) {
                is BridgeResult.Success -> {
                    _fileTree.update {
                        it.copy(
                            childrenByPath = it.childrenByPath + (res.data.path to res.data.entries),
                            loadingPaths = it.loadingPaths - dirPath
                        )
                    }
                }
                is BridgeResult.Failure -> {
                    _fileTree.update {
                        it.copy(
                            loadingPaths = it.loadingPaths - dirPath,
                            error = res.message
                        )
                    }
                }
            }
        }
    }

    fun expandAllLoaded() {
        _fileTree.update { state ->
            val allLoadedDirs = state.childrenByPath.values
                .flatten()
                .filter { it.isDir }
                .map { it.path }
                .toSet()
            state.copy(expandedPaths = state.expandedPaths + allLoadedDirs)
        }
    }

    fun collapseAll() {
        _fileTree.update { it.copy(expandedPaths = emptySet()) }
    }

    fun setTreeSearchQuery(query: String) {
        _fileTree.update { it.copy(searchQuery = query) }
    }

    fun toggleShowHiddenFiles() {
        _fileTree.update { it.copy(showHidden = !it.showHidden) }
    }

    fun toggleSourceCodeOnly() {
        _fileTree.update { it.copy(sourceCodeOnly = !it.sourceCodeOnly) }
    }

    fun togglePinFileForAgent(filePath: String) {
        _fileTree.update { state ->
            val next = if (filePath in state.pinnedContextPaths) {
                state.pinnedContextPaths - filePath
            } else {
                state.pinnedContextPaths + filePath
            }
            state.copy(pinnedContextPaths = next)
        }
    }

    fun clearPinnedFiles() {
        _fileTree.update { it.copy(pinnedContextPaths = emptySet()) }
    }

    fun prepareAskAgentWithPinnedFiles(): Boolean {
        val pinned = _fileTree.value.pinnedContextPaths.sorted()
        if (pinned.isEmpty()) return false
        val fileList = pinned.joinToString("\n") { "- $it" }
        _agentDraftPrompt.value = "Analyze these workspace source files:\n$fileList\n\n"
        _fileTree.update { it.copy(pinnedContextPaths = emptySet()) }
        return true
    }

    fun openFile(entry: FileEntry) {
        if (entry.isDir) {
            toggleDirectoryExpanded(entry.path)
            return
        }
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        _fileTree.update { it.copy(selectedFilePath = entry.path) }
        viewModelScope.launch {
            _codeEditor.value = CodeEditorState(
                isOpen = true,
                filePath = entry.path,
                fileName = entry.name,
                isLoading = true
            )
            when (val res = repository.readFile(profile, token, entry.path)) {
                is BridgeResult.Success -> {
                    _codeEditor.value = CodeEditorState(
                        isOpen = true,
                        filePath = res.data.path,
                        fileName = entry.name,
                        language = res.data.language,
                        content = res.data.content,
                        originalContent = res.data.content,
                        isLoading = false
                    )
                }
                is BridgeResult.Failure -> {
                    _codeEditor.update { it.copy(isLoading = false, error = res.message) }
                    showMessage(res.message)
                }
            }
        }
    }

    fun updateEditorContent(newContent: String) {
        _codeEditor.update { it.copy(content = newContent) }
    }

    fun saveOpenFile() {
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        val editor = _codeEditor.value
        if (!editor.isOpen || editor.isSaving) return
        viewModelScope.launch {
            _codeEditor.update { it.copy(isSaving = true, error = null) }
            when (val res = repository.saveFile(profile, token, editor.filePath, editor.content)) {
                is BridgeResult.Success -> {
                    _codeEditor.update {
                        it.copy(isSaving = false, originalContent = it.content)
                    }
                    showMessage("Saved ${editor.fileName} to PRoot Ubuntu")
                }
                is BridgeResult.Failure -> {
                    _codeEditor.update { it.copy(isSaving = false, error = res.message) }
                    showMessage(res.message)
                }
            }
        }
    }

    fun closeEditor() {
        _codeEditor.value = CodeEditorState()
    }

    fun createFileOrFolder(parentDir: String, name: String, isDir: Boolean) {
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        val cleanName = name.trim().trim('/')
        if (cleanName.isBlank()) return
        val base = parentDir.ifBlank { _fileTree.value.rootPath }.trimEnd('/')
        val fullPath = "$base/$cleanName"
        viewModelScope.launch {
            when (val res = repository.createEntry(profile, token, fullPath, isDir)) {
                is BridgeResult.Success -> {
                    showMessage("Created $cleanName")
                    _fileTree.update { it.copy(expandedPaths = it.expandedPaths + base) }
                    if (base == _fileTree.value.rootPath) {
                        loadWorkspaceTree(base)
                    } else {
                        fetchDirectoryChildren(base)
                    }
                }
                is BridgeResult.Failure -> showMessage(res.message)
            }
        }
    }

    fun deleteEntry(entry: FileEntry) {
        val profile = activeProfile.value ?: return
        val token = _bridgeSessionToken.value
        val parentDir = entry.path.substringBeforeLast('/', _fileTree.value.rootPath).ifBlank { "/" }
        viewModelScope.launch {
            when (val res = repository.deleteEntry(profile, token, entry.path, confirm = true)) {
                is BridgeResult.Success -> {
                    showMessage("Deleted ${entry.name}")
                    if (_codeEditor.value.filePath == entry.path) {
                        _codeEditor.value = CodeEditorState()
                    }
                    _fileTree.update {
                        it.copy(
                            pinnedContextPaths = it.pinnedContextPaths - entry.path,
                            selectedFilePath = if (it.selectedFilePath == entry.path) null else it.selectedFilePath
                        )
                    }
                    if (parentDir == _fileTree.value.rootPath) {
                        loadWorkspaceTree(parentDir)
                    } else {
                        fetchDirectoryChildren(parentDir)
                    }
                }
                is BridgeResult.Failure -> showMessage(res.message)
            }
        }
    }

    fun prepareAskAgentAboutFile(filePath: String) {
        _agentDraftPrompt.value = "Inspect $filePath and suggest improvements or fix any bugs."
        _codeEditor.value = CodeEditorState()
    }

    fun runShellCommand(rawCommand: String) {
        val cmd = rawCommand.trim()
        val profile = activeProfile.value ?: return
        if (cmd.isBlank() || _isShellRunning.value) return
        val cwd = _currentCwd.value.ifBlank { profile.workspacePath }

        viewModelScope.launch {
            executeShellCommand(profile, cmd, cwd)
        }
    }

    suspend fun gatewayRunShell(command: String, cwd: String): BridgeResult<TerminalLogEntity> {
        val profile = activeProfile.value
            ?: return BridgeResult.Failure("No active connection profile", code = 400)
        return executeShellCommand(profile, command.trim(), cwd)
    }

    private suspend fun executeShellCommand(
        profile: ConnectionProfile,
        cmd: String,
        cwd: String
    ): BridgeResult<TerminalLogEntity> {
        val token = _bridgeSessionToken.value
        if (!BridgeScriptGenerator.isValidSessionToken(token)) {
            val msg = "No active bridge session key. Paste the ephemeral key on Connect."
            showMessage(msg)
            return BridgeResult.Failure(msg, code = 401, errorCode = "missing_token")
        }
        _isShellRunning.value = true
        try {
            val logId = repository.insertTerminalLog(
                TerminalLogEntity(
                    profileId = profile.id,
                    command = cmd,
                    stdout = "",
                    stderr = "",
                    exitCode = 0,
                    workingDir = cwd,
                    durationMs = 0
                )
            )
            val stdoutBuf = StringBuilder()
            val stderrBuf = StringBuilder()
            var exitCode = 0
            var durationMs = 0L
            var newCwd = cwd

            val result = repository.streamShellCommand(
                profile = profile,
                sessionToken = token,
                command = cmd,
                cwd = cwd
            ) { event ->
                when (event.type) {
                    "stdout" -> stdoutBuf.append(event.data)
                    "stderr" -> stderrBuf.append(event.data)
                    "done" -> {
                        exitCode = event.exitCode ?: 0
                        durationMs = event.durationMs
                        if (!event.cwd.isNullOrBlank()) {
                            newCwd = event.cwd
                            _currentCwd.value = newCwd
                        }
                    }
                }
                repository.updateTerminalLog(
                    id = logId,
                    stdout = stdoutBuf.toString(),
                    stderr = stderrBuf.toString(),
                    exitCode = exitCode,
                    workingDir = newCwd,
                    durationMs = durationMs
                )
            }

            if (result is BridgeResult.Failure) {
                if (stderrBuf.isNotEmpty()) stderrBuf.append("\n")
                stderrBuf.append(result.message)
                repository.updateTerminalLog(
                    id = logId,
                    stdout = stdoutBuf.toString(),
                    stderr = stderrBuf.toString(),
                    exitCode = -1,
                    workingDir = newCwd,
                    durationMs = durationMs
                )
                if (result.code == 401) {
                    _connectionStatus.value = ConnectionStatus.Offline(result.message)
                }
                return result
            }
            return BridgeResult.Success(
                TerminalLogEntity(
                    id = logId,
                    profileId = profile.id,
                    command = cmd,
                    stdout = stdoutBuf.toString(),
                    stderr = stderrBuf.toString(),
                    exitCode = exitCode,
                    workingDir = newCwd,
                    durationMs = durationMs
                )
            )
        } finally {
            _isShellRunning.value = false
        }
    }

    fun stopShellRun() {
        repository.cancelShellRun()
        _isShellRunning.value = false
        val profile = activeProfile.value
        val token = _bridgeSessionToken.value
        if (profile != null && BridgeScriptGenerator.isValidSessionToken(token)) {
            viewModelScope.launch { repository.cancelBridgeProcesses(profile, token) }
        }
    }

    fun clearShellLogs() {
        val profile = activeProfile.value ?: return
        viewModelScope.launch {
            repository.clearTerminalLogs(profile.id)
            showMessage("Cleared terminal history")
        }
    }

    fun addSnippet(label: String, command: String, category: String) {
        if (label.isBlank() || command.isBlank()) return
        viewModelScope.launch {
            repository.addSnippet(label.trim(), command.trim(), category.trim().ifBlank { "Ubuntu" })
            showMessage("Saved snippet \"$label\"")
        }
    }

    fun deleteSnippet(snippet: CommandSnippetEntity) {
        viewModelScope.launch {
            repository.deleteSnippet(snippet.id)
            showMessage("Removed snippet \"${snippet.label}\"")
        }
    }
}
