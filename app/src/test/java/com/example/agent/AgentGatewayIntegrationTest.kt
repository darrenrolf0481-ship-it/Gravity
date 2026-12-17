package com.example.agent

import com.example.data.local.AgentMessageEntity
import com.example.data.local.CommandSnippetEntity
import com.example.data.local.ConnectionProfile
import com.example.data.local.TerminalLogEntity
import com.example.data.network.BridgeClient
import com.example.data.network.BridgeResult
import com.example.data.network.BridgeScriptGenerator
import com.example.data.network.FileContentResponse
import com.example.data.network.SimpleStatusResponse
import com.example.data.network.TreeResponse
import com.example.ui.AgentMode
import com.example.ui.ConnectionStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AgentGatewayIntegrationTest {

    private class InMemoryGatewayBackend(
        private val profile: ConnectionProfile = ConnectionProfile(
            id = 1L,
            name = "Loopback",
            host = "127.0.0.1",
            port = 8787,
            authToken = "",
            workspacePath = "/root/workspace"
        )
    ) : GatewayBackend {
        override fun activeProfile(): ConnectionProfile = profile
        override fun connectionStatus(): ConnectionStatus = ConnectionStatus.Offline()
        override fun currentCwd(): String = profile.workspacePath
        override fun isAgentRunning(): Boolean = false
        override fun isShellRunning(): Boolean = false
        override fun hasActiveBridgeToken(): Boolean = true
        override fun agentMessages(): List<AgentMessageEntity> = emptyList()
        override fun terminalLogs(): List<TerminalLogEntity> = emptyList()
        override fun snippets(): List<CommandSnippetEntity> = emptyList()
        override fun stopAgentRun() = Unit
        override fun stopShellRun() = Unit
        override fun cancelAllActiveRuns() = Unit
        override suspend fun fetchTree(rootPath: String, depth: Int): BridgeResult<TreeResponse> =
            BridgeResult.Failure("Offline", 503)
        override suspend fun readFile(path: String): BridgeResult<FileContentResponse> =
            BridgeResult.Failure("Offline", 503)
        override suspend fun saveFile(path: String, content: String): BridgeResult<SimpleStatusResponse> =
            BridgeResult.Failure("Offline", 503)
        override suspend fun deleteFile(path: String): BridgeResult<SimpleStatusResponse> =
            BridgeResult.Failure("Offline", 503)
        override suspend fun runAgent(prompt: String, mode: AgentMode, cwd: String): BridgeResult<AgentMessageEntity> =
            BridgeResult.Failure("Offline", 503)
        override suspend fun runShell(command: String, cwd: String): BridgeResult<TerminalLogEntity> =
            BridgeResult.Failure("Offline", 503)
        override suspend fun revokeBridge(reason: String): String = "Bridge revoked ($reason)"
    }

    private fun findFreePort(): Int = ServerSocket(0).use { it.localPort }

    private fun resolveTool(name: String): File {
        val candidates = listOf(File("../tools/$name"), File("tools/$name"))
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate tools/$name from ${File(".").absolutePath}")
    }

    @Test
    fun generatedBridgePassesAdversarialSecuritySuite() {
        val scriptFile = Files.createTempFile("agy_bridge_test_", ".py").toFile()
        try {
            scriptFile.writeText(BridgeScriptGenerator.pythonBridgeScript())
            val testRunner = resolveTool("test_bridge_security.py")
            val proc = ProcessBuilder("python3", testRunner.absolutePath, scriptFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            if (!proc.waitFor(90, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                fail("test_bridge_security.py timed out")
            }
            val output = proc.inputStream.bufferedReader().readText()
            assertEquals(output, 0, proc.exitValue())
        } finally {
            scriptFile.delete()
        }
    }

    @Test
    fun launcherCommandsNeverLeakTokensOrBindAllInterfaces() {
        val profile = ConnectionProfile(
            name = "Test",
            host = "192.168.1.50",
            port = 8787,
            authToken = "should-never-appear-in-cmd",
            distroName = "ubuntu",
            workspacePath = "/root/workspace"
        )
        val termuxCmd = BridgeScriptGenerator.oneLineTermuxStartCommand(profile)
        val ubuntuCmd = BridgeScriptGenerator.oneLineInsideUbuntuStartCommand(profile)
        listOf(termuxCmd, ubuntuCmd).forEach { cmd ->
            assertTrue("Must bind 127.0.0.1", cmd.contains("--host 127.0.0.1"))
            assertTrue("Must configure manual-kill-only default TTL", cmd.contains("--ttl-sec 0"))
            assertFalse("Must never bind 0.0.0.0", cmd.contains("0.0.0.0"))
            assertFalse("Must never pass --token on CLI", cmd.contains("--token"))
            assertFalse("Must never embed authToken in command", cmd.contains("should-never-appear-in-cmd"))
        }
    }

    @Test
    fun kotlinBridgeClientScopedTokensJailAndRevokeEndToEnd() = runBlocking {
        val tempDir = Files.createTempDirectory("gravity_kotlin_bridge_").toFile()
        val workspace = File(tempDir, "ws").apply { mkdirs() }
        val incidents = File(tempDir, "incidents")
        val outside = File(tempDir, "secret.txt").apply { writeText("OUTSIDE") }
        val scriptFile = File(tempDir, "agy_bridge.py").apply {
            writeText(BridgeScriptGenerator.pythonBridgeScript())
        }
        val port = findFreePort()
        val adminToken = BridgeScriptGenerator.generateSecureToken()
        val chatToken = BridgeScriptGenerator.generateSecureToken()
        assertTrue(BridgeScriptGenerator.isValidSessionToken(adminToken))
        assertTrue(BridgeScriptGenerator.isValidSessionToken(chatToken))

        val bridgeProc = ProcessBuilder(
            "python3",
            scriptFile.absolutePath,
            "--host", "127.0.0.1",
            "--port", port.toString(),
            "--workspace", workspace.absolutePath,
            "--distro", "ubuntu",
            "--incident-dir", incidents.absolutePath
        ).apply {
            environment()["GRAVITY_BRIDGE_TOKEN"] = adminToken
            environment()["GRAVITY_BRIDGE_CHAT_TOKEN"] = chatToken
            redirectErrorStream(true)
        }.start()

        try {
            var ready = false
            repeat(50) {
                if (!ready) {
                    ready = runCatching { Socket("127.0.0.1", port).close(); true }.getOrDefault(false)
                    if (!ready) Thread.sleep(50)
                }
            }
            assertTrue("Bridge failed to start on $port", ready)

            val client = BridgeClient()
            val profile = ConnectionProfile(
                name = "Loopback",
                host = "127.0.0.1",
                port = port,
                authToken = "",
                workspacePath = workspace.absolutePath
            )

            // 1. Wrong token fails mutual HMAC (401)
            val badProbe = client.probeHealth(profile, "00".repeat(32))
            assertTrue(badProbe is BridgeResult.Failure)
            assertEquals(401, (badProbe as BridgeResult.Failure).code)

            // 2. chat_read token probes ok, CANNOT run shell or write files (403 insufficient_scope)
            val chatProbe = client.probeHealth(profile, chatToken)
            assertTrue("Expected chat probe success, got $chatProbe", chatProbe is BridgeResult.Success)
            assertEquals("chat_read", (chatProbe as BridgeResult.Success).data.health.tokenScope)

            val chatShell = client.streamShellCommand(profile, chatToken, "echo pwn", workspace.absolutePath) {}
            assertTrue(chatShell is BridgeResult.Failure)
            assertEquals(403, (chatShell as BridgeResult.Failure).code)
            assertEquals("insufficient_scope", chatShell.errorCode)

            val insideFile = File(workspace, "notes.txt")
            val chatWrite = client.saveFile(profile, chatToken, insideFile.absolutePath, "blocked")
            assertTrue(chatWrite is BridgeResult.Failure)
            assertEquals(403, (chatWrite as BridgeResult.Failure).code)

            // 3. admin_cli token works within workspace jail, still blocked outside jail
            val escaped = client.readFile(profile, adminToken, outside.absolutePath)
            assertTrue(escaped is BridgeResult.Failure)
            assertEquals(403, (escaped as BridgeResult.Failure).code)

            assertTrue(client.saveFile(profile, adminToken, insideFile.absolutePath, "hello hmac") is BridgeResult.Success)
            val chatRead = client.readFile(profile, chatToken, insideFile.absolutePath)
            assertTrue(chatRead is BridgeResult.Success)
            assertEquals("hello hmac", (chatRead as BridgeResult.Success).data.content)

            // 4. Admin yanks ONLY chat_read token -> chat gets 401 session_revoked, admin stays live
            val chatRevoked = client.revokeChatToken(profile, adminToken, "kotlin_yank_chat")
            assertTrue(chatRevoked is BridgeResult.Success)
            val chatAfter = client.probeHealth(profile, chatToken)
            assertTrue(chatAfter is BridgeResult.Failure)
            assertEquals(401, (chatAfter as BridgeResult.Failure).code)
            assertEquals("session_revoked", chatAfter.errorCode)
            assertTrue(client.probeHealth(profile, adminToken) is BridgeResult.Success)

            // 5. Full revoke kills session -> admin gets 401 session_revoked
            val revoked = client.revokeSession(profile, adminToken, "kotlin_test_yank")
            assertTrue(revoked is BridgeResult.Success)
            val afterRevoke = client.probeHealth(profile, adminToken)
            assertTrue(afterRevoke is BridgeResult.Failure)
            assertEquals(401, (afterRevoke as BridgeResult.Failure).code)
            assertEquals("session_revoked", afterRevoke.errorCode)
        } finally {
            bridgeProc.destroyForcibly()
            bridgeProc.waitFor(5, TimeUnit.SECONDS)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun localAgentServerScopesHardRevocationAndMcpCliEndToEnd() = runBlocking {
        val incidentDir = Files.createTempDirectory("gravity_gateway_incidents_").toFile()
        val fakeBridgeToken = BridgeScriptGenerator.generateSecureToken()
        val backend = InMemoryGatewayBackend()

        try {
            val port = LocalAgentServer(incidentDir = incidentDir).use { server ->
                val workspace = AgentWorkspace(
                    backend = backend,
                    isShellAllowed = { false },
                    onRevokeChatToken = { reason -> server.revokeChatToken(reason) },
                    ttlRemainingProvider = { server.ttlRemainingSeconds() },
                    lastIncidentLogProvider = { server.lastIncidentLog.value }
                )
                server.start(workspace::dispatch)
                val script = resolveTool("check_agent.py")
                val proc = ProcessBuilder("python3", script.absolutePath)
                    .redirectErrorStream(true)
                    .apply {
                        environment()["GRAVITY_PORT"] = server.port.toString()
                        environment()["GRAVITY_TOKEN"] = server.adminToken
                        environment()["GRAVITY_CHAT_TOKEN"] = server.chatToken
                        environment()["GRAVITY_BRIDGE_TOKEN"] = fakeBridgeToken
                    }
                    .start()
                if (!proc.waitFor(45, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                    fail("check_agent.py timed out")
                }
                val output = proc.inputStream.bufferedReader().readText()
                assertEquals(output, 0, proc.exitValue())
                server.port
            }
            assertTrue(runCatching { Socket("127.0.0.1", port).close() }.isFailure)
        } finally {
            incidentDir.deleteRecursively()
        }
    }

    @Test
    fun localAgentServerDeadManTtlAutoExpiresAndDumpsLog() = runBlocking {
        val incidentDir = Files.createTempDirectory("gravity_ttl_incidents_").toFile()
        val shutdownLatch = CountDownLatch(1)
        var capturedLog = ""
        val server = LocalAgentServer(
            ttlSeconds = 2,
            incidentDir = incidentDir,
            onAutoShutdown = { _, logPath ->
                capturedLog = logPath
                shutdownLatch.countDown()
            }
        )
        try {
            val adminHex = server.adminToken
            val chatHex = server.chatToken
            server.start { _, _ -> json("ok" to true) }

            assertTrue("Expected dead-man TTL auto-shutdown", shutdownLatch.await(6, TimeUnit.SECONDS))
            assertTrue(server.sessionExpired)
            assertTrue(server.sessionRevoked)
            assertTrue("Incident log file must exist: $capturedLog", File(capturedLog).isFile)
            val content = File(capturedLog).readText()
            assertTrue(content.contains("ttl_expired"))
            assertFalse("Admin token must never appear in incident log", content.contains(adminHex))
            assertFalse("Chat token must never appear in incident log", content.contains(chatHex))
        } finally {
            server.close()
            incidentDir.deleteRecursively()
        }
    }

    @Test
    fun generatedBridgePassesAdversarialCronSecuritySuite() {
        val scriptFile = Files.createTempFile("agy_bridge_cron_test_", ".py").toFile()
        try {
            scriptFile.writeText(BridgeScriptGenerator.pythonBridgeScript())
            val testRunner = resolveTool("test_cron_security.py")
            val proc = ProcessBuilder("python3", testRunner.absolutePath, scriptFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            if (!proc.waitFor(90, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                fail("test_cron_security.py timed out")
            }
            val output = proc.inputStream.bufferedReader().readText()
            assertEquals(output, 0, proc.exitValue())
        } finally {
            scriptFile.delete()
        }
    }

    @Test
    fun kotlinBridgeClientCronControlsEndToEnd() = runBlocking {
        val tempDir = Files.createTempDirectory("gravity_kotlin_cron_").toFile()
        val workspace = File(tempDir, "ws").apply { mkdirs() }
        val incidents = File(tempDir, "incidents")
        val cronLogs = File(tempDir, "cron_logs")
        val scriptFile = File(tempDir, "agy_bridge.py").apply {
            writeText(BridgeScriptGenerator.pythonBridgeScript())
        }
        val port = findFreePort()
        val adminToken = BridgeScriptGenerator.generateSecureToken()
        val chatToken = BridgeScriptGenerator.generateSecureToken()

        val bridgeProc = ProcessBuilder(
            "python3",
            scriptFile.absolutePath,
            "--host", "127.0.0.1",
            "--port", port.toString(),
            "--workspace", workspace.absolutePath,
            "--distro", "ubuntu",
            "--incident-dir", incidents.absolutePath,
            "--cron-log-dir", cronLogs.absolutePath
        ).apply {
            environment()["GRAVITY_BRIDGE_TOKEN"] = adminToken
            environment()["GRAVITY_BRIDGE_CHAT_TOKEN"] = chatToken
            redirectErrorStream(true)
        }.start()

        try {
            var ready = false
            repeat(50) {
                if (!ready) {
                    ready = runCatching { Socket("127.0.0.1", port).close(); true }.getOrDefault(false)
                    if (!ready) Thread.sleep(50)
                }
            }
            assertTrue("Bridge failed to start on $port", ready)

            val client = BridgeClient()
            val profile = ConnectionProfile(
                name = "Loopback",
                host = "127.0.0.1",
                port = port,
                authToken = "",
                workspacePath = workspace.absolutePath
            )

            val initial = client.fetchCronStatus(profile, adminToken)
            assertTrue("Expected cron status success, got $initial", initial is BridgeResult.Success)
            val statusData = (initial as BridgeResult.Success).data
            assertFalse("Cron must start OFF by default", statusData.armed)
            assertEquals(5, statusData.jobs.size)
            assertTrue("All jobs must start disabled", statusData.jobs.none { it.enabled })

            val chatArm = client.armCron(profile, chatToken, 300)
            assertTrue("chat_read must be blocked from arming cron", chatArm is BridgeResult.Failure)
            assertEquals(403, (chatArm as BridgeResult.Failure).code)

            val armed = client.armCron(profile, adminToken, 300)
            assertTrue("admin_cli should arm cron, got $armed", armed is BridgeResult.Success)
            assertTrue((armed as BridgeResult.Success).data.armed)

            val toggled = client.updateCronJob(
                profile,
                adminToken,
                jobId = "channel_watchdog",
                enabled = true,
                emergency = true
            )
            assertTrue(toggled is BridgeResult.Success)

            val ran = client.runCronJob(profile, adminToken, "channel_watchdog")
            assertTrue("Expected watchdog run ok, got $ran", ran is BridgeResult.Success)
            assertEquals("ok", (ran as BridgeResult.Success).data.receipt?.status)

            val logs = client.fetchCronLogs(profile, chatToken, limit = 10)
            assertTrue(logs is BridgeResult.Success)
            assertTrue((logs as BridgeResult.Success).data.entries.any { it.jobId == "channel_watchdog" })

            val revoked = client.revokeCron(profile, adminToken, "kotlin_e2e_revoke", disableJobs = true)
            assertTrue(revoked is BridgeResult.Success)

            val afterRevoke = client.fetchCronStatus(profile, adminToken)
            assertTrue(afterRevoke is BridgeResult.Success)
            val afterData = (afterRevoke as BridgeResult.Success).data
            assertFalse(afterData.armed)
            assertTrue(afterData.jobs.none { it.enabled })
        } finally {
            bridgeProc.destroyForcibly()
            bridgeProc.waitFor(5, TimeUnit.SECONDS)
            tempDir.deleteRecursively()
        }
    }
}
