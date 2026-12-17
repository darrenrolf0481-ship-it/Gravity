package com.example.agent

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class TokenScope(val wireName: String) {
    READ_CHAT("chat_read"),
    ADMIN_CLI("admin_cli")
}

/**
 * Loopback-only, mutually authenticated HMAC-SHA256 gateway server with:
 * - Privilege-separated ephemeral 256-bit tokens (READ_CHAT vs ADMIN_CLI)
 * - Hard middleware 401 revocation cutting off queued/in-flight payloads cold
 * - Dead-man's switch session TTL watchdog + sanitized incident review log dumps
 */
internal class LocalAgentServer(
    val ttlSeconds: Long = DEFAULT_TTL_SECONDS,
    private val incidentDir: File? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val onAutoShutdown: ((String, String) -> Unit)? = null
) : Closeable {

    private class TokenSlot(val scope: TokenScope, val key: ByteArray) {
        val keyId: ByteArray = computeKeyId(key)
        val hex: String = key.joinToString("") { "%02x".format(it) }
        @Volatile var revoked: Boolean = false
        @Volatile var revokeReason: String = ""
    }

    private val random = SecureRandom()
    private val adminSlot = TokenSlot(TokenScope.ADMIN_CLI, ByteArray(32).also(random::nextBytes))
    private val chatSlot = TokenSlot(TokenScope.READ_CHAT, ByteArray(32).also(random::nextBytes))

    val adminToken: String get() = adminSlot.hex
    val chatToken: String get() = chatSlot.hex
    val token: String get() = adminToken

    private val createdAtMs: Long = clockMs()
    val hasAutoExpiry: Boolean = ttlSeconds > 0L
    val expiresAtMs: Long = if (hasAutoExpiry) createdAtMs + (ttlSeconds * 1000L) else Long.MAX_VALUE

    private val listener = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    val port: Int = listener.localPort

    private val clients = ConcurrentHashMap<Socket, TokenScope>()
    private val auditLock = Any()
    private val auditRing = ArrayDeque<Map<String, Any?>>(64)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile var sessionRevoked: Boolean = false
        private set
    @Volatile var sessionExpired: Boolean = false
        private set
    @Volatile var revokeReason: String = ""
        private set

    private val _chatTokenRevoked = MutableStateFlow(false)
    val chatTokenRevoked: StateFlow<Boolean> = _chatTokenRevoked.asStateFlow()

    private val _lastIncidentLog = MutableStateFlow("")
    val lastIncidentLog: StateFlow<String> = _lastIncidentLog.asStateFlow()

    fun ttlRemainingSeconds(): Long =
        if (!hasAutoExpiry) -1L else ((expiresAtMs - clockMs()) / 1000L).coerceAtLeast(0L)

    fun isChatTokenRevoked(): Boolean = chatSlot.revoked || sessionRevoked || isExpired()

    fun isExpired(): Boolean = sessionExpired || (hasAutoExpiry && clockMs() >= expiresAtMs)

    fun recordAudit(event: String, tokenScope: String, detail: String) {
        synchronized(auditLock) {
            if (auditRing.size >= 64) auditRing.removeFirst()
            auditRing.addLast(
                json(
                    "ts" to isoNow(),
                    "event" to event.take(64),
                    "scope" to tokenScope.take(32),
                    "detail" to detail.take(240)
                )
            )
        }
    }

    fun start(dispatch: suspend (Map<String, Any?>, TokenScope) -> Map<String, Any?>) {
        if (hasAutoExpiry) {
            scope.launch {
                while (isActive) {
                    if (clockMs() >= expiresAtMs) {
                        handleTtlExpiry()
                        break
                    }
                    delay(250)
                }
            }
        }

        scope.launch {
            try {
                while (isActive) {
                    val client = listener.accept()
                    if (clients.size >= 4) {
                        runCatching { client.close() }
                        continue
                    }
                    clients[client] = TokenScope.READ_CHAT
                    launch {
                        try {
                            client.use { serve(it, dispatch) }
                        } catch (_: IOException) {
                            // Disconnect, read timeout, or hard revocation.
                        } finally {
                            clients.remove(client)
                        }
                    }
                }
            } catch (_: IOException) {
                close()
            }
        }
    }

    private fun handleTtlExpiry() {
        if (sessionExpired) return
        sessionExpired = true
        sessionRevoked = true
        revokeReason = "session_ttl_expired"
        revokeSlotLocked(chatSlot, "session_ttl_expired")
        revokeSlotLocked(adminSlot, "session_ttl_expired")
        _chatTokenRevoked.value = true
        recordAudit("ttl_expired", "system", "Dead-man TTL (${ttlSeconds}s) expired")
        val logPath = dumpIncidentLog("ttl_expired", "Dead-man session TTL (${ttlSeconds}s) expired.")
        onAutoShutdown?.invoke("Dead-man session TTL expired", logPath)
        scope.launch {
            delay(150)
            close()
        }
    }

    /** Hard-revokes ONLY the bridged READ_CHAT token at middleware (instant 401) while keeping ADMIN_CLI active. */
    fun revokeChatToken(reason: String = "operator_yanked_chat"): String {
        revokeSlotLocked(chatSlot, reason)
        _chatTokenRevoked.value = true
        clients.entries.filter { it.value == TokenScope.READ_CHAT }.forEach { (sock, _) ->
            runCatching { sock.close() }
            clients.remove(sock)
        }
        recordAudit("chat_token_revoked", TokenScope.READ_CHAT.wireName, reason)
        return dumpIncidentLog("chat_token_revoked", reason)
    }

    /** Hard-revokes ALL tokens at middleware, dumps a review log, and shuts down the gateway. */
    fun revokeAll(reason: String = "user_revoked", closeListener: Boolean = true): String {
        sessionRevoked = true
        revokeReason = reason
        revokeSlotLocked(chatSlot, reason)
        revokeSlotLocked(adminSlot, reason)
        _chatTokenRevoked.value = true
        recordAudit("session_revoked", "all", reason)
        val logPath = dumpIncidentLog("session_revoked", reason)
        if (closeListener) {
            close()
        }
        return logPath
    }

    fun dumpIncidentLog(trigger: String, reason: String): String {
        val dir = incidentDir ?: return ""
        return runCatching {
            dir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date(clockMs()))
            val safeTrigger = trigger.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(40).ifBlank { "incident" }
            val file = File(dir, "incident_${stamp}_${safeTrigger}.log")
            val events = synchronized(auditLock) { auditRing.toList() }
            val report = json(
                "trigger" to trigger,
                "reason" to reason,
                "timestamp_utc" to isoNow(),
                "port" to port,
                "ttl_seconds" to ttlSeconds,
                "ttl_remaining_sec" to ttlRemainingSeconds(),
                "session_revoked" to sessionRevoked,
                "session_expired" to sessionExpired,
                "chat_token_revoked" to chatSlot.revoked,
                "recent_events" to events
            )
            file.writeText(AgentJson.encode(report, pretty = true) + "\n", Charsets.UTF_8)
            _lastIncidentLog.value = file.absolutePath
            file.absolutePath
        }.getOrDefault("")
    }

    private fun revokeSlotLocked(slot: TokenSlot, reason: String) {
        slot.revoked = true
        slot.revokeReason = reason
        slot.key.fill(0)
    }

    private fun proof(key: ByteArray, role: String, challenge: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            update(role.toByteArray())
            doFinal(challenge)
        }

    private fun matchSlot(keyId: ByteArray): TokenSlot? {
        val matchAdmin = MessageDigest.isEqual(keyId, adminSlot.keyId)
        val matchChat = MessageDigest.isEqual(keyId, chatSlot.keyId)
        return when {
            matchAdmin -> adminSlot
            matchChat -> chatSlot
            else -> null
        }
    }

    private fun writeHandshakeError(output: DataOutputStream, status: Int, code: String, message: String) {
        val payload = AgentJson.encode(errorResponse(code, message, status)).toByteArray(Charsets.UTF_8)
        output.write(MAGIC_ERR)
        output.writeInt(payload.size)
        output.write(payload)
        output.flush()
    }

    private suspend fun serve(socket: Socket, dispatch: suspend (Map<String, Any?>, TokenScope) -> Map<String, Any?>) {
        socket.soTimeout = 5000
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())

        val magic = ByteArray(3).also(input::readFully)
        if (!MessageDigest.isEqual(magic, MAGIC_GL2)) {
            writeHandshakeError(output, 401, "unauthorized", "Unsupported gateway protocol version.")
            return
        }
        val keyId = ByteArray(8).also(input::readFully)
        val clientNonce = ByteArray(32).also(input::readFully)

        if (isExpired()) {
            handleTtlExpiry()
            writeHandshakeError(output, 401, "session_expired", "Session TTL expired.")
            return
        }
        if (sessionRevoked) {
            writeHandshakeError(output, 401, "session_revoked", "Session revoked ($revokeReason).")
            return
        }
        val slot = matchSlot(keyId)
        if (slot == null) {
            writeHandshakeError(output, 401, "unauthorized", "Session authentication failed. Check port and token.")
            return
        }
        if (slot.revoked) {
            writeHandshakeError(output, 401, "session_revoked", "Token '${slot.scope.wireName}' revoked (${slot.revokeReason}).")
            return
        }

        clients[socket] = slot.scope
        val keyCopy = slot.key.copyOf()
        if (slot.revoked || sessionRevoked || isExpired()) {
            writeHandshakeError(output, 401, "session_revoked", "Session revoked.")
            return
        }

        val serverNonce = ByteArray(32).also(random::nextBytes)
        val challenge = clientNonce + serverNonce
        output.write(MAGIC_OK)
        output.write(serverNonce)
        output.write(proof(keyCopy, "server", challenge))
        output.flush()

        val answer = ByteArray(32).also(input::readFully)
        if (!MessageDigest.isEqual(answer, proof(keyCopy, "client", challenge))) {
            return
        }

        val size = input.readInt()
        if (size !in 1..MAX_REQUEST_BYTES) return
        val bytes = ByteArray(size).also(input::readFully)

        // Hard middleware re-check BEFORE dispatching queued/in-flight payload!
        if (isExpired()) {
            handleTtlExpiry()
            output.write(AgentJson.encode(errorResponse("session_expired", "Session TTL expired.", 401)).toByteArray())
            return
        }
        if (sessionRevoked || slot.revoked) {
            output.write(AgentJson.encode(errorResponse("session_revoked", "Session revoked.", 401)).toByteArray())
            return
        }

        val result = try {
            val request = AgentJson.parseObject(bytes.decodeToString(throwOnInvalidSequence = true))
            val toolName = (request["name"] as? String) ?: "unknown"
            recordAudit("tool_call", slot.scope.wireName, toolName)
            val response = withTimeout(90_000) { dispatch(request, slot.scope) }
            if (isExpired()) {
                errorResponse("session_expired", "Session TTL expired mid-flight.", 401)
            } else if (sessionRevoked || slot.revoked) {
                errorResponse("session_revoked", "Session revoked mid-flight.", 401)
            } else {
                json("ok" to true, "status" to 200, "result" to response)
            }
        } catch (_: TimeoutCancellationException) {
            errorResponse("timeout", "Check status before retrying. A command may still be running.", 504)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AgentError) {
            errorResponse(e.code, e.message, e.httpStatus)
        } catch (_: JsonParseException) {
            errorResponse("invalid_request", "Expected a JSON command object.", 400)
        } catch (_: Exception) {
            errorResponse("failed", "Operation failed. Check bridge connection and app status.", 500)
        }
        currentCoroutineContext().ensureActive()
        output.write(AgentJson.encode(result).toByteArray(Charsets.UTF_8))
        output.flush()
    }

    override fun close() {
        adminSlot.key.fill(0)
        chatSlot.key.fill(0)
        scope.cancel()
        runCatching { listener.close() }
        clients.keys.forEach { runCatching { it.close() } }
        clients.clear()
    }

    private fun errorResponse(code: String, message: String, status: Int = 400): Map<String, Any?> =
        json("ok" to false, "status" to status, "error" to code, "message" to message)

    private fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(clockMs()))

    companion object {
        const val MAX_REQUEST_BYTES = 12 * 1024 * 1024
        const val DEFAULT_TTL_SECONDS = 0L // Manual kill switch only (no auto-disconnect) // 20 minutes
        private val MAGIC_GL2 = "GL2".toByteArray(Charsets.US_ASCII)
        private val MAGIC_OK = "OK!".toByteArray(Charsets.US_ASCII)
        private val MAGIC_ERR = "ERR".toByteArray(Charsets.US_ASCII)

        fun computeKeyId(key: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256")
                .digest("gravity-key-id:".toByteArray(Charsets.UTF_8) + key)
                .copyOf(8)
    }
}

internal class AgentError(
    val code: String,
    override val message: String,
    val httpStatus: Int = 400
) : Exception(message)
