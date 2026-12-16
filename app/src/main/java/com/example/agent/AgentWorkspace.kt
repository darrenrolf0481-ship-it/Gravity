package com.example.agent

import com.example.data.local.AgentMessageEntity
import com.example.data.local.CommandSnippetEntity
import com.example.data.local.ConnectionProfile
import com.example.data.local.TerminalLogEntity
import com.example.data.network.BridgeResult
import com.example.data.network.FileContentResponse
import com.example.data.network.SimpleStatusResponse
import com.example.data.network.TreeResponse
import com.example.ui.AgentMode
import com.example.ui.ConnectionStatus
import com.example.ui.GravityViewModel

internal interface GatewayBackend {
    fun activeProfile(): ConnectionProfile?
    fun connectionStatus(): ConnectionStatus
    fun currentCwd(): String
    fun isAgentRunning(): Boolean
    fun isShellRunning(): Boolean
    fun hasActiveBridgeToken(): Boolean
    fun agentMessages(): List<AgentMessageEntity>
    fun terminalLogs(): List<TerminalLogEntity>
    fun snippets(): List<CommandSnippetEntity>
    fun stopAgentRun()
    fun stopShellRun()
    fun cancelAllActiveRuns()
    suspend fun fetchTree(rootPath: String, depth: Int): BridgeResult<TreeResponse>
    suspend fun readFile(path: String): BridgeResult<FileContentResponse>
    suspend fun saveFile(path: String, content: String): BridgeResult<SimpleStatusResponse>
    suspend fun deleteFile(path: String): BridgeResult<SimpleStatusResponse>
    suspend fun runAgent(prompt: String, mode: AgentMode, cwd: String): BridgeResult<AgentMessageEntity>
    suspend fun runShell(command: String, cwd: String): BridgeResult<TerminalLogEntity>
    suspend fun revokeBridge(reason: String): String
}

internal class ViewModelGatewayBackend(private val vm: GravityViewModel) : GatewayBackend {
    override fun activeProfile(): ConnectionProfile? = vm.activeProfile.value
    override fun connectionStatus(): ConnectionStatus = vm.connectionStatus.value
    override fun currentCwd(): String = vm.currentCwd.value
    override fun isAgentRunning(): Boolean = vm.isAgentRunning.value
    override fun isShellRunning(): Boolean = vm.isShellRunning.value
    override fun hasActiveBridgeToken(): Boolean = vm.hasActiveBridgeToken()
    override fun agentMessages(): List<AgentMessageEntity> = vm.agentMessages.value
    override fun terminalLogs(): List<TerminalLogEntity> = vm.terminalLogs.value
    override fun snippets(): List<CommandSnippetEntity> = vm.snippets.value
    override fun stopAgentRun() = vm.stopAgentRun()
    override fun stopShellRun() = vm.stopShellRun()
    override fun cancelAllActiveRuns() = vm.cancelAllActiveRuns()
    override suspend fun fetchTree(rootPath: String, depth: Int) = vm.gatewayFetchTree(rootPath, depth)
    override suspend fun readFile(path: String) = vm.gatewayReadFile(path)
    override suspend fun saveFile(path: String, content: String) = vm.gatewaySaveFile(path, content)
    override suspend fun deleteFile(path: String) = vm.gatewayDeleteFile(path)
    override suspend fun runAgent(prompt: String, mode: AgentMode, cwd: String) = vm.gatewayRunAgent(prompt, mode, cwd)
    override suspend fun runShell(command: String, cwd: String) = vm.gatewayRunShell(command, cwd)
    override suspend fun revokeBridge(reason: String) = vm.gatewayRevokeBridge(reason)
}

/**
 * Exposes GravityLink's workspace and PRoot Ubuntu bridge to trusted local agents via MCP/CLI
 * under privilege-separated scopes (READ_CHAT vs ADMIN_CLI), hard middleware revocation,
 * and runaway-loop circuit-breaker guardrails.
 */
internal class AgentWorkspace(
    private val backend: GatewayBackend,
    val breaker: AgentCircuitBreaker = AgentCircuitBreaker(onTrip = { backend.cancelAllActiveRuns() }),
    private val isShellAllowed: () -> Boolean = { false },
    private val onRevokeChatToken: ((String) -> String)? = null,
    private val ttlRemainingProvider: (() -> Long)? = null,
    private val lastIncidentLogProvider: (() -> String)? = null
) {
    private val tools = AgentTools()

    init {
        tools.tool(
            "status",
            "Inspect bridge connection, active profile (redacted), caller token scope, TTL, and loop guard state.",
            requiredScope = TokenScope.READ_CHAT
        ) { callerScope ->
            val profile = backend.activeProfile()
            val status = backend.connectionStatus()
            val snap = breaker.snapshot()
            val bridgeHealth = (status as? ConnectionStatus.Connected)?.health
            json(
                "connected" to (status is ConnectionStatus.Connected),
                "connectionStatus" to when (status) {
                    is ConnectionStatus.Connected -> "connected"
                    is ConnectionStatus.Connecting -> "connecting"
                    is ConnectionStatus.Offline -> "offline"
                },
                "offlineReason" to (status as? ConnectionStatus.Offline)?.reason,
                "tokenScope" to callerScope.wireName,
                "ttlRemainingSec" to (ttlRemainingProvider?.invoke() ?: 0L),
                "lastIncidentLog" to (lastIncidentLogProvider?.invoke() ?: ""),
                "activeProfile" to profile?.let {
                    // Security: never return authToken or live bridge session key.
                    json(
                        "id" to it.id,
                        "name" to it.name,
                        "host" to it.host,
                        "port" to it.port,
                        "distroName" to it.distroName,
                        "workspacePath" to it.workspacePath,
                        "agyCommand" to it.agyCommand,
                        "hasSessionToken" to backend.hasActiveBridgeToken()
                    )
                },
                "cwd" to backend.currentCwd(),
                "isAgentRunning" to backend.isAgentRunning(),
                "isShellRunning" to backend.isShellRunning(),
                "allowShell" to isShellAllowed(),
                "messageCount" to backend.agentMessages().size,
                "logCount" to backend.terminalLogs().size,
                "breaker" to json(
                    "turnsUsed" to snap.turnsUsed,
                    "maxTurns" to snap.maxTurns,
                    "burstCount" to snap.burstCount,
                    "burstLimit" to snap.burstLimit,
                    "burstWindowSec" to snap.burstWindowSec,
                    "consecutiveFailures" to snap.consecutiveFailures,
                    "failureLimit" to snap.failureLimit,
                    "tripped" to snap.tripped,
                    "tripReason" to snap.tripReason
                ),
                "bridgeGuard" to bridgeHealth?.let {
                    json(
                        "tokenScope" to it.tokenScope,
                        "ttlRemainingSec" to it.ttlRemainingSec,
                        "turnsUsed" to it.turnsUsed,
                        "maxTurns" to it.maxTurns,
                        "breakerTripped" to it.breakerTripped,
                        "breakerReason" to it.breakerReason,
                        "activeProcesses" to it.activeProcesses,
                        "sessionRevoked" to it.sessionRevoked,
                        "chatTokenRevoked" to it.chatTokenRevoked,
                        "lastIncidentLog" to it.lastIncidentLog
                    )
                }
            )
        }

        tools.tool(
            "messages",
            "Read recent Antigravity agent conversation messages.",
            count("limit", min = 1, max = 100, required = false),
            requiredScope = TokenScope.READ_CHAT
        ) { _ ->
            val limit = optInt("limit", 30)
            val rows = backend.agentMessages().takeLast(limit)
            json(
                "messages" to rows.map { msg ->
                    json(
                        "id" to msg.id,
                        "role" to msg.role,
                        "promptMode" to msg.promptMode,
                        "content" to msg.content,
                        "commandExecuted" to msg.commandExecuted,
                        "stderr" to msg.stderr,
                        "exitCode" to msg.exitCode,
                        "durationMs" to msg.durationMs,
                        "workingDir" to msg.workingDir,
                        "timestamp" to msg.timestamp
                    )
                }
            )
        }

        tools.tool(
            "logs",
            "Read recent PRoot Ubuntu terminal command logs.",
            count("limit", min = 1, max = 100, required = false),
            requiredScope = TokenScope.READ_CHAT
        ) { _ ->
            val limit = optInt("limit", 30)
            val rows = backend.terminalLogs().takeLast(limit)
            json(
                "logs" to rows.map { log ->
                    json(
                        "id" to log.id,
                        "command" to log.command,
                        "stdout" to log.stdout,
                        "stderr" to log.stderr,
                        "exitCode" to log.exitCode,
                        "workingDir" to log.workingDir,
                        "durationMs" to log.durationMs,
                        "timestamp" to log.timestamp
                    )
                }
            )
        }

        tools.tool(
            "snippets",
            "List saved shell command snippets.",
            requiredScope = TokenScope.READ_CHAT
        ) { _ ->
            json(
                "snippets" to backend.snippets().map { s ->
                    json("id" to s.id, "label" to s.label, "command" to s.command, "category" to s.category)
                }
            )
        }

        tools.tool(
            "files",
            "List workspace files inside the PRoot bridge jail.",
            string("path", required = false, max = 2048),
            count("depth", min = 1, max = 4, required = false),
            requiredScope = TokenScope.READ_CHAT
        ) { _ ->
            val path = optString("path", "").ifBlank { backend.currentCwd() }
            val depth = optInt("depth", 2)
            when (val res = backend.fetchTree(path, depth)) {
                is BridgeResult.Success -> {
                    val dirsMap = linkedMapOf<String, Any?>()
                    res.data.directories.forEach { (dirPath, entries) ->
                        dirsMap[dirPath] = entries.map { e ->
                            json("name" to e.name, "path" to e.path, "isDir" to e.isDir, "size" to e.size)
                        }
                    }
                    json("root" to res.data.root, "parent" to res.data.parent, "directories" to dirsMap)
                }
                is BridgeResult.Failure -> throw mapBridgeFailure(res)
            }
        }

        tools.tool(
            "read_file",
            "Read a file inside the PRoot workspace jail.",
            string("path", required = true, max = 2048),
            requiredScope = TokenScope.READ_CHAT
        ) { _ ->
            when (val res = backend.readFile(reqString("path"))) {
                is BridgeResult.Success -> json(
                    "path" to res.data.path,
                    "content" to res.data.content,
                    "size" to res.data.size,
                    "language" to res.data.language
                )
                is BridgeResult.Failure -> throw mapBridgeFailure(res)
            }
        }

        tools.tool(
            "write_file",
            "Write file content inside the PRoot workspace jail. Admin token + confirm=true required.",
            string("path", required = true, max = 2048),
            string("content", required = true, max = 2 * 1024 * 1024, allowEmpty = true),
            flag("confirm", required = true),
            requiredScope = TokenScope.ADMIN_CLI
        ) { _ ->
            if (!reqBoolean("confirm")) invalid("confirm must be true to write files.")
            breaker.acquireTurn()
            when (val res = backend.saveFile(reqString("path"), reqString("content"))) {
                is BridgeResult.Success -> {
                    breaker.recordOutcome(true)
                    json("ok" to true, "path" to res.data.path, "message" to res.data.message)
                }
                is BridgeResult.Failure -> {
                    breaker.recordOutcome(false)
                    throw mapBridgeFailure(res)
                }
            }
        }

        tools.tool(
            "delete_file",
            "Permanently delete a file or folder inside the PRoot workspace jail. Admin token + confirm=true required.",
            string("path", required = true, max = 2048),
            flag("confirm", required = true),
            requiredScope = TokenScope.ADMIN_CLI
        ) { _ ->
            if (!reqBoolean("confirm")) invalid("confirm must be true to delete files.")
            breaker.acquireTurn()
            when (val res = backend.deleteFile(reqString("path"))) {
                is BridgeResult.Success -> {
                    breaker.recordOutcome(true)
                    json("ok" to true, "path" to res.data.path, "message" to res.data.message)
                }
                is BridgeResult.Failure -> {
                    breaker.recordOutcome(false)
                    throw mapBridgeFailure(res)
                }
            }
        }

        tools.tool(
            "run_agent",
            "Send a prompt to Antigravity CLI (raw CLI mode is blocked for agent callers).",
            string("prompt", required = true, max = 30_000),
            enumString("mode", listOf("code", "plan", "explain", "review"), required = false),
            string("cwd", required = false, max = 2048),
            requiredScope = TokenScope.READ_CHAT
        ) { _ ->
            if (backend.isAgentRunning()) throw AgentError("busy", "An Antigravity run is already active.", 409)
            val modeKey = optString("mode", "code").ifBlank { "code" }
            val mode = AgentMode.entries.firstOrNull { it.key == modeKey && it != AgentMode.RAW }
                ?: invalid("Unsupported agent mode.")
            breaker.acquireTurn()
            val cwd = optString("cwd", "").ifBlank { backend.currentCwd() }
            when (val res = backend.runAgent(reqString("prompt"), mode, cwd)) {
                is BridgeResult.Success -> {
                    breaker.recordOutcome(res.data.exitCode == 0)
                    json(
                        "exitCode" to res.data.exitCode,
                        "durationMs" to res.data.durationMs,
                        "command" to res.data.commandExecuted,
                        "stdout" to res.data.content,
                        "stderr" to res.data.stderr,
                        "cwd" to res.data.workingDir
                    )
                }
                is BridgeResult.Failure -> {
                    breaker.recordOutcome(false)
                    throw mapBridgeFailure(res)
                }
            }
        }

        tools.tool(
            "stop_agent",
            "Cancel any active Antigravity run.",
            requiredScope = TokenScope.READ_CHAT
        ) { _ ->
            backend.stopAgentRun()
            json("stopped" to true)
        }

        tools.tool(
            "run_shell",
            "Run a shell command in PRoot Ubuntu. Requires ADMIN_CLI token, UI Allow Shell toggle, and confirm=true.",
            string("command", required = true, max = 4000),
            flag("confirm", required = true),
            string("cwd", required = false, max = 2048),
            requiredScope = TokenScope.ADMIN_CLI
        ) { _ ->
            if (!isShellAllowed()) {
                throw AgentError("forbidden", "Shell access is disabled in Local Agent Gateway settings.", 403)
            }
            if (!reqBoolean("confirm")) invalid("confirm must be true to execute shell commands.")
            if (backend.isShellRunning()) throw AgentError("busy", "A shell command is already active.", 409)
            breaker.acquireTurn()
            val cwd = optString("cwd", "").ifBlank { backend.currentCwd() }
            when (val res = backend.runShell(reqString("command"), cwd)) {
                is BridgeResult.Success -> {
                    breaker.recordOutcome(res.data.exitCode == 0)
                    json(
                        "exitCode" to res.data.exitCode,
                        "durationMs" to res.data.durationMs,
                        "stdout" to res.data.stdout,
                        "stderr" to res.data.stderr,
                        "cwd" to res.data.workingDir
                    )
                }
                is BridgeResult.Failure -> {
                    breaker.recordOutcome(false)
                    throw mapBridgeFailure(res)
                }
            }
        }

        tools.tool(
            "stop_shell",
            "Cancel any active PRoot Ubuntu shell command. Requires ADMIN_CLI token.",
            requiredScope = TokenScope.ADMIN_CLI
        ) { _ ->
            backend.stopShellRun()
            json("stopped" to true)
        }

        tools.tool(
            "revoke_chat_token",
            "Operator kill switch: hard-revoke ONLY the bridged chat_read token (instant 401) while keeping admin_cli active.",
            string("reason", required = false, max = 120),
            requiredScope = TokenScope.ADMIN_CLI
        ) { _ ->
            val reason = optString("reason", "operator_yanked_chat").ifBlank { "operator_yanked_chat" }
            val logPath = onRevokeChatToken?.invoke(reason) ?: ""
            json("revoked" to true, "scope" to TokenScope.READ_CHAT.wireName, "incidentLog" to logPath)
        }

        tools.tool(
            "revoke_bridge",
            "Emergency kill switch: immediately revoke the PRoot bridge session token and SIGKILL active processes.",
            string("reason", required = false, max = 120),
            requiredScope = TokenScope.READ_CHAT
        ) { _ ->
            val reason = optString("reason", "agent_emergency_revoke").ifBlank { "agent_emergency_revoke" }
            val result = backend.revokeBridge(reason)
            json("revoked" to true, "message" to result)
        }
    }

    suspend fun dispatch(request: Map<String, Any?>, callerScope: TokenScope = TokenScope.ADMIN_CLI): Map<String, Any?> =
        tools.dispatch(request, callerScope)

    private fun mapBridgeFailure(failure: BridgeResult.Failure): AgentError {
        val code = when {
            failure.errorCode == "circuit_breaker_tripped" || failure.code == 429 -> "circuit_breaker_tripped"
            failure.errorCode == "session_revoked" -> "session_revoked"
            failure.errorCode == "session_expired" -> "session_expired"
            failure.errorCode == "insufficient_scope" -> "insufficient_scope"
            failure.code == 401 -> "unauthorized"
            failure.code == 403 -> "forbidden"
            failure.code == 404 -> "not_found"
            else -> "bridge_error"
        }
        return AgentError(code, failure.message, failure.code ?: 500)
    }
}
