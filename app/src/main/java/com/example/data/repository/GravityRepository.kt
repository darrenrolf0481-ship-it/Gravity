package com.example.data.repository

import com.example.data.local.AgentMessageDao
import com.example.data.local.AgentMessageEntity
import com.example.data.local.CommandSnippetDao
import com.example.data.local.CommandSnippetEntity
import com.example.data.local.ConnectionProfile
import com.example.data.local.ConnectionProfileDao
import com.example.data.local.TerminalLogDao
import com.example.data.local.TerminalLogEntity
import com.example.data.network.BridgeClient
import com.example.data.network.BridgeResult
import com.example.data.network.BridgeScriptGenerator
import com.example.data.network.DirectoryResponse
import com.example.data.network.FileContentResponse
import com.example.data.network.HealthProbeResult
import com.example.data.network.SimpleStatusResponse
import com.example.data.network.StreamEvent
import kotlinx.coroutines.flow.Flow

class GravityRepository(
    private val profileDao: ConnectionProfileDao,
    private val agentMessageDao: AgentMessageDao,
    private val terminalLogDao: TerminalLogDao,
    private val snippetDao: CommandSnippetDao,
    private val bridgeClient: BridgeClient
) {
    val profiles: Flow<List<ConnectionProfile>> = profileDao.observeAll()
    val activeProfile: Flow<ConnectionProfile?> = profileDao.observeActive()
    val snippets: Flow<List<CommandSnippetEntity>> = snippetDao.observeAll()

    suspend fun ensureDefaultsSeeded() {
        if (profileDao.count() == 0) {
            profileDao.insert(
                ConnectionProfile(
                    name = "Termux PRoot Ubuntu",
                    host = "127.0.0.1",
                    port = 8787,
                    useHttps = false,
                    authToken = BridgeScriptGenerator.generateSecureToken(),
                    distroName = "ubuntu",
                    workspacePath = "/root/workspace",
                    agyCommand = "agy",
                    isActive = true
                )
            )
        }
        if (snippetDao.count() == 0) {
            val defaultSnippets = listOf(
                CommandSnippetEntity(label = "Check Antigravity", command = "which agy && agy --version", category = "Antigravity"),
                CommandSnippetEntity(label = "Antigravity Help", command = "agy --help", category = "Antigravity"),
                CommandSnippetEntity(label = "Git Status", command = "git status -sb", category = "Git"),
                CommandSnippetEntity(label = "Git Diff Stat", command = "git diff --stat", category = "Git"),
                CommandSnippetEntity(label = "Ubuntu Info", command = "uname -a && cat /etc/os-release | head -n 4", category = "Ubuntu"),
                CommandSnippetEntity(label = "List Workspace", command = "ls -la", category = "Ubuntu"),
                CommandSnippetEntity(label = "Disk & Memory", command = "df -h . && free -h", category = "Ubuntu"),
                CommandSnippetEntity(label = "Python & Node", command = "python3 --version; node --version 2>/dev/null || echo 'node not installed'", category = "Build")
            )
            defaultSnippets.forEach { snippetDao.insert(it) }
        }
    }

    suspend fun saveProfile(profile: ConnectionProfile, setAsActive: Boolean = false): Long {
        val id = if (profile.id == 0L) {
            profileDao.insert(profile)
        } else {
            profileDao.update(profile)
            profile.id
        }
        if (setAsActive) {
            profileDao.clearActive()
            profileDao.markActive(id)
        }
        return id
    }

    suspend fun selectProfile(profileId: Long) {
        profileDao.clearActive()
        profileDao.markActive(profileId)
    }

    suspend fun deleteProfile(profileId: Long) {
        profileDao.deleteById(profileId)
    }

    suspend fun markConnectedNow(profileId: Long) {
        profileDao.updateLastConnected(profileId, System.currentTimeMillis())
    }

    fun observeAgentMessages(profileId: Long): Flow<List<AgentMessageEntity>> =
        agentMessageDao.observeForProfile(profileId)

    suspend fun insertAgentMessage(message: AgentMessageEntity): Long =
        agentMessageDao.insert(message)

    suspend fun updateAgentMessage(
        id: Long,
        content: String,
        stderr: String,
        exitCode: Int?,
        durationMs: Long,
        commandExecuted: String
    ) = agentMessageDao.updateOutput(id, content, stderr, exitCode, durationMs, commandExecuted)

    suspend fun clearAgentMessages(profileId: Long) = agentMessageDao.clearForProfile(profileId)

    fun observeTerminalLogs(profileId: Long): Flow<List<TerminalLogEntity>> =
        terminalLogDao.observeForProfile(profileId)

    suspend fun insertTerminalLog(log: TerminalLogEntity): Long = terminalLogDao.insert(log)

    suspend fun updateTerminalLog(
        id: Long,
        stdout: String,
        stderr: String,
        exitCode: Int,
        workingDir: String,
        durationMs: Long
    ) = terminalLogDao.updateOutput(id, stdout, stderr, exitCode, workingDir, durationMs)

    suspend fun clearTerminalLogs(profileId: Long) = terminalLogDao.clearForProfile(profileId)

    suspend fun addSnippet(label: String, command: String, category: String) {
        snippetDao.insert(CommandSnippetEntity(label = label, command = command, category = category))
    }

    suspend fun deleteSnippet(id: Long) = snippetDao.deleteById(id)

    suspend fun probeHealth(profile: ConnectionProfile): BridgeResult<HealthProbeResult> =
        bridgeClient.probeHealth(profile)

    suspend fun listFiles(profile: ConnectionProfile, path: String): BridgeResult<DirectoryResponse> =
        bridgeClient.listFiles(profile, path)

    suspend fun fetchTree(
        profile: ConnectionProfile,
        rootPath: String,
        depth: Int = 2
    ) = bridgeClient.fetchTree(profile, rootPath, depth)

    suspend fun readFile(profile: ConnectionProfile, path: String): BridgeResult<FileContentResponse> =
        bridgeClient.readFile(profile, path)

    suspend fun saveFile(profile: ConnectionProfile, path: String, content: String): BridgeResult<SimpleStatusResponse> =
        bridgeClient.saveFile(profile, path, content)

    suspend fun createEntry(profile: ConnectionProfile, path: String, isDir: Boolean): BridgeResult<SimpleStatusResponse> =
        bridgeClient.createEntry(profile, path, isDir)

    suspend fun deleteEntry(profile: ConnectionProfile, path: String): BridgeResult<SimpleStatusResponse> =
        bridgeClient.deleteEntry(profile, path)

    suspend fun streamShellCommand(
        profile: ConnectionProfile,
        command: String,
        cwd: String,
        onEvent: suspend (StreamEvent) -> Unit
    ): BridgeResult<Unit> = bridgeClient.streamShellCommand(profile, command, cwd, onEvent)

    suspend fun streamAgyPrompt(
        profile: ConnectionProfile,
        prompt: String,
        cwd: String,
        mode: String,
        extraArgs: String,
        onEvent: suspend (StreamEvent) -> Unit
    ): BridgeResult<Unit> = bridgeClient.streamAgyPrompt(profile, prompt, cwd, mode, extraArgs, onEvent)

    fun cancelAgentRun() = bridgeClient.cancelActiveAgentCall()
    fun cancelShellRun() = bridgeClient.cancelActiveShellCall()
}
