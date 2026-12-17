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
import com.example.data.network.CronLogsResponse
import com.example.data.network.CronRunResponse
import com.example.data.network.CronStatusResponse
import com.example.data.network.DirectoryResponse
import com.example.data.network.FileContentResponse
import com.example.data.network.HealthProbeResult
import com.example.data.network.RevokeSessionResponse
import com.example.data.network.SimpleStatusResponse
import com.example.data.network.StreamEvent
import com.example.data.network.TreeResponse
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
                    authToken = "", // Ephemeral session tokens are held strictly in memory, never persisted.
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
        // Never persist session keys to SQLite.
        val sanitized = profile.copy(authToken = "")
        val id = if (sanitized.id == 0L) {
            profileDao.insert(sanitized)
        } else {
            profileDao.update(sanitized)
            sanitized.id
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

    suspend fun probeHealth(profile: ConnectionProfile, sessionToken: String): BridgeResult<HealthProbeResult> =
        bridgeClient.probeHealth(profile, sessionToken)

    suspend fun revokeSession(
        profile: ConnectionProfile,
        sessionToken: String,
        reason: String = "user_revoked"
    ): BridgeResult<RevokeSessionResponse> = bridgeClient.revokeSession(profile, sessionToken, reason)

    suspend fun revokeChatToken(
        profile: ConnectionProfile,
        sessionToken: String,
        reason: String = "operator_yanked_chat"
    ): BridgeResult<RevokeSessionResponse> = bridgeClient.revokeChatToken(profile, sessionToken, reason)

    suspend fun resetCircuitBreaker(
        profile: ConnectionProfile,
        sessionToken: String
    ): BridgeResult<SimpleStatusResponse> = bridgeClient.resetCircuitBreaker(profile, sessionToken)

    suspend fun cancelBridgeProcesses(
        profile: ConnectionProfile,
        sessionToken: String
    ): BridgeResult<SimpleStatusResponse> = bridgeClient.cancelBridgeProcesses(profile, sessionToken)

    suspend fun listFiles(
        profile: ConnectionProfile,
        sessionToken: String,
        path: String
    ): BridgeResult<DirectoryResponse> = bridgeClient.listFiles(profile, sessionToken, path)

    suspend fun fetchTree(
        profile: ConnectionProfile,
        sessionToken: String,
        rootPath: String,
        depth: Int = 2
    ): BridgeResult<TreeResponse> = bridgeClient.fetchTree(profile, sessionToken, rootPath, depth)

    suspend fun readFile(
        profile: ConnectionProfile,
        sessionToken: String,
        path: String
    ): BridgeResult<FileContentResponse> = bridgeClient.readFile(profile, sessionToken, path)

    suspend fun saveFile(
        profile: ConnectionProfile,
        sessionToken: String,
        path: String,
        content: String
    ): BridgeResult<SimpleStatusResponse> = bridgeClient.saveFile(profile, sessionToken, path, content)

    suspend fun createEntry(
        profile: ConnectionProfile,
        sessionToken: String,
        path: String,
        isDir: Boolean
    ): BridgeResult<SimpleStatusResponse> = bridgeClient.createEntry(profile, sessionToken, path, isDir)

    suspend fun deleteEntry(
        profile: ConnectionProfile,
        sessionToken: String,
        path: String,
        confirm: Boolean = true
    ): BridgeResult<SimpleStatusResponse> = bridgeClient.deleteEntry(profile, sessionToken, path, confirm)

    suspend fun streamShellCommand(
        profile: ConnectionProfile,
        sessionToken: String,
        command: String,
        cwd: String,
        onEvent: suspend (StreamEvent) -> Unit
    ): BridgeResult<Unit> = bridgeClient.streamShellCommand(profile, sessionToken, command, cwd, onEvent)

    suspend fun streamAgyPrompt(
        profile: ConnectionProfile,
        sessionToken: String,
        prompt: String,
        cwd: String,
        mode: String,
        extraArgs: String,
        continueThread: Boolean = false,
        conversationId: String = "",
        onEvent: suspend (StreamEvent) -> Unit
    ): BridgeResult<Unit> = bridgeClient.streamAgyPrompt(
        profile,
        sessionToken,
        prompt,
        cwd,
        mode,
        extraArgs,
        continueThread,
        conversationId,
        onEvent
    )

    suspend fun fetchCronStatus(
        profile: ConnectionProfile,
        sessionToken: String
    ): BridgeResult<CronStatusResponse> = bridgeClient.fetchCronStatus(profile, sessionToken)

    suspend fun fetchCronLogs(
        profile: ConnectionProfile,
        sessionToken: String,
        limit: Int = 20
    ): BridgeResult<CronLogsResponse> = bridgeClient.fetchCronLogs(profile, sessionToken, limit)

    suspend fun armCron(
        profile: ConnectionProfile,
        sessionToken: String,
        ttlSec: Int = 1200
    ): BridgeResult<CronStatusResponse> = bridgeClient.armCron(profile, sessionToken, ttlSec)

    suspend fun revokeCron(
        profile: ConnectionProfile,
        sessionToken: String,
        reason: String = "operator_revoked_cron",
        disableJobs: Boolean = true
    ): BridgeResult<RevokeSessionResponse> = bridgeClient.revokeCron(profile, sessionToken, reason, disableJobs)

    suspend fun updateCronJob(
        profile: ConnectionProfile,
        sessionToken: String,
        jobId: String,
        enabled: Boolean? = null,
        emergency: Boolean? = null,
        maxTurns: Int? = null,
        timeoutSec: Int? = null
    ): BridgeResult<CronStatusResponse> =
        bridgeClient.updateCronJob(profile, sessionToken, jobId, enabled, emergency, maxTurns, timeoutSec)

    suspend fun runCronJob(
        profile: ConnectionProfile,
        sessionToken: String,
        jobId: String
    ): BridgeResult<CronRunResponse> = bridgeClient.runCronJob(profile, sessionToken, jobId)

    fun cancelAgentRun() = bridgeClient.cancelActiveAgentCall()
    fun cancelShellRun() = bridgeClient.cancelActiveShellCall()
    fun cancelAllRuns() = bridgeClient.cancelAllActiveCalls()
}
