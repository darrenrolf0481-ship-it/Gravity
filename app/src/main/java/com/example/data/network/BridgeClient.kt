package com.example.data.network

import com.example.data.local.ConnectionProfile
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class BridgeClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val random = SecureRandom()

    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val probeClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    private val streamClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val activeAgentCall = AtomicReference<Call?>(null)
    private val activeShellCall = AtomicReference<Call?>(null)

    private val authChallengeReqAdapter = moshi.adapter(AuthChallengeRequest::class.java)
    private val authChallengeRespAdapter = moshi.adapter(AuthChallengeResponse::class.java)
    private val revokeReqAdapter = moshi.adapter(RevokeSessionRequest::class.java)
    private val revokeRespAdapter = moshi.adapter(RevokeSessionResponse::class.java)
    private val healthAdapter = moshi.adapter(HealthResponse::class.java)
    private val dirAdapter = moshi.adapter(DirectoryResponse::class.java)
    private val treeAdapter = moshi.adapter(TreeResponse::class.java)
    private val fileContentAdapter = moshi.adapter(FileContentResponse::class.java)
    private val saveFileAdapter = moshi.adapter(SaveFileRequest::class.java)
    private val createEntryAdapter = moshi.adapter(CreateEntryRequest::class.java)
    private val simpleStatusAdapter = moshi.adapter(SimpleStatusResponse::class.java)
    private val execReqAdapter = moshi.adapter(ExecRequest::class.java)
    private val agyReqAdapter = moshi.adapter(AgyRunRequest::class.java)
    private val streamEventAdapter = moshi.adapter(StreamEvent::class.java)
    private val cronStatusAdapter = moshi.adapter(CronStatusResponse::class.java)
    private val cronLogsAdapter = moshi.adapter(CronLogsResponse::class.java)
    private val cronArmReqAdapter = moshi.adapter(CronArmRequest::class.java)
    private val cronRevokeReqAdapter = moshi.adapter(CronRevokeRequest::class.java)
    private val cronJobUpdateReqAdapter = moshi.adapter(CronJobUpdateRequest::class.java)
    private val cronRunReqAdapter = moshi.adapter(CronRunRequest::class.java)
    private val cronRunRespAdapter = moshi.adapter(CronRunResponse::class.java)

    private data class SignedRequest(
        val request: Request,
        val key: ByteArray,
        val clientNonce: ByteArray,
        val serverNonce: ByteArray
    )

    fun cancelActiveAgentCall() {
        activeAgentCall.getAndSet(null)?.cancel()
    }

    fun cancelActiveShellCall() {
        activeShellCall.getAndSet(null)?.cancel()
    }

    fun cancelAllActiveCalls() {
        cancelActiveAgentCall()
        cancelActiveShellCall()
    }

    private fun decodeKey(sessionToken: String): ByteArray? {
        val hex = sessionToken.trim()
        if (!BridgeScriptGenerator.isValidSessionToken(hex)) return null
        return ByteArray(32) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun hmacSha256(key: ByteArray, vararg chunks: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            chunks.forEach { update(it) }
            doFinal()
        }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun computeKeyId(key: ByteArray): String =
        sha256Hex("gravity-key-id:".toByteArray(Charsets.UTF_8) + key).take(16)

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.hexToBytesOrNull(expectedLen: Int): ByteArray? {
        if (length != expectedLen * 2) return null
        return runCatching {
            ByteArray(expectedLen) { i -> substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }

    private fun buildUrl(
        profile: ConnectionProfile,
        path: String,
        queryParams: Map<String, String> = emptyMap()
    ): HttpUrl? {
        val baseUrl = profile.baseUrl.toHttpUrlOrNull() ?: return null
        val urlBuilder = baseUrl.newBuilder().addPathSegments(path.trimStart('/'))
        queryParams.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
        return urlBuilder.build()
    }

    private fun requestTarget(url: HttpUrl): String {
        val encodedQuery = url.encodedQuery
        return if (encodedQuery != null) "${url.encodedPath}?$encodedQuery" else url.encodedPath
    }

    /**
     * Performs mutual HMAC-SHA256 challenge-response with the bridge before constructing the
     * authenticated request. Verifies the bridge's HMAC proof BEFORE sending sensitive payloads.
     */
    private fun buildSignedRequest(
        profile: ConnectionProfile,
        sessionToken: String,
        method: String,
        path: String,
        queryParams: Map<String, String> = emptyMap(),
        bodyBytes: ByteArray = ByteArray(0),
        extraHeaders: Map<String, String> = emptyMap()
    ): BridgeResult<SignedRequest> {
        val key = decodeKey(sessionToken)
            ?: return BridgeResult.Failure(
                "Enter the 64-hex ephemeral session key printed by agy_bridge.py.",
                code = 401,
                errorCode = "missing_token"
            )
        val challengeUrl = buildUrl(profile, "auth/challenge")
            ?: return BridgeResult.Failure("Invalid host or port: ${profile.baseUrl}")
        val targetUrl = buildUrl(profile, path, queryParams)
            ?: return BridgeResult.Failure("Invalid bridge URL")

        val clientNonce = ByteArray(32).also(random::nextBytes)
        val keyId = computeKeyId(key)
        val challengeJson = authChallengeReqAdapter.toJson(AuthChallengeRequest(clientNonce.toHex(), keyId))
        val challengeReq = Request.Builder()
            .url(challengeUrl)
            .post(challengeJson.toRequestBody(jsonMediaType))
            .build()

        val serverNonce: ByteArray
        val serverNonceHex: String
        try {
            probeClient.newCall(challengeReq).execute().use { chResp ->
                val chBody = chResp.body?.string().orEmpty()
                if (!chResp.isSuccessful) {
                    return BridgeResult.Failure(
                        parseErrorMessage(chBody, chResp.code),
                        chResp.code,
                        parseErrorCode(chBody)
                    )
                }
                val parsed = authChallengeRespAdapter.fromJson(chBody)
                    ?: return BridgeResult.Failure("Malformed challenge response from bridge.")
                val sn = parsed.serverNonce.hexToBytesOrNull(32)
                    ?: return BridgeResult.Failure("Invalid server nonce from bridge.")
                val sp = parsed.serverProof.hexToBytesOrNull(32)
                    ?: return BridgeResult.Failure("Invalid server proof from bridge.")
                val expectedServer = hmacSha256(key, "server".toByteArray(), clientNonce, sn)
                if (!MessageDigest.isEqual(sp, expectedServer)) {
                    return BridgeResult.Failure(
                        "Mutual authentication failed — verify the bridge port and ephemeral session key.",
                        code = 401,
                        errorCode = "auth_failed"
                    )
                }
                serverNonce = sn
                serverNonceHex = parsed.serverNonce
            }
        } catch (e: IOException) {
            return BridgeResult.Failure(
                "Cannot reach ${profile.baseUrl}. Start agy_bridge.py inside Termux PRoot Ubuntu."
            )
        } catch (e: Exception) {
            return BridgeResult.Failure(e.message ?: "Authentication handshake error")
        }

        val target = requestTarget(targetUrl)
        val bodySha = sha256Hex(bodyBytes)
        val clientProof = hmacSha256(
            key,
            "client".toByteArray(),
            clientNonce,
            serverNonce,
            "${method.uppercase()}\n$target\n$bodySha".toByteArray(Charsets.UTF_8)
        ).toHex()

        val reqBuilder = Request.Builder()
            .url(targetUrl)
            .header("X-Gravity-Client-Nonce", clientNonce.toHex())
            .header("X-Gravity-Server-Nonce", serverNonceHex)
            .header("X-Gravity-Client-Proof", clientProof)
        extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        when (method.uppercase()) {
            "GET" -> reqBuilder.get()
            "DELETE" -> reqBuilder.delete()
            "PUT" -> reqBuilder.put(bodyBytes.toRequestBody(jsonMediaType))
            "POST" -> reqBuilder.post(bodyBytes.toRequestBody(jsonMediaType))
            else -> return BridgeResult.Failure("Unsupported HTTP method: $method")
        }
        return BridgeResult.Success(SignedRequest(reqBuilder.build(), key, clientNonce, serverNonce))
    }

    private fun verifyResponseProof(signed: SignedRequest, statusCode: Int, proofHeader: String?): Boolean {
        if (statusCode != 200) return true
        val received = proofHeader?.hexToBytesOrNull(32) ?: return false
        val expected = hmacSha256(
            signed.key,
            "response".toByteArray(),
            signed.clientNonce,
            signed.serverNonce,
            statusCode.toString().toByteArray(Charsets.UTF_8)
        )
        return MessageDigest.isEqual(received, expected)
    }

    suspend fun probeHealth(
        profile: ConnectionProfile,
        sessionToken: String
    ): BridgeResult<HealthProbeResult> = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "GET", "health")) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(bodyStr, response.code),
                        response.code,
                        parseErrorCode(bodyStr)
                    )
                }
                if (!verifyResponseProof(signed, response.code, response.header("X-Gravity-Server-Response-Proof"))) {
                    return@withContext BridgeResult.Failure("Bridge response HMAC verification failed.", 401, "auth_failed")
                }
                val parsed = healthAdapter.fromJson(bodyStr)
                    ?: return@withContext BridgeResult.Failure("Malformed health JSON from bridge")
                BridgeResult.Success(HealthProbeResult(parsed, elapsedMs))
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Cannot reach ${profile.baseUrl}. Start agy_bridge.py inside Termux PRoot Ubuntu.")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Unexpected probe error")
        }
    }

    suspend fun revokeSession(
        profile: ConnectionProfile,
        sessionToken: String,
        reason: String = "user_revoked"
    ): BridgeResult<RevokeSessionResponse> = withContext(Dispatchers.IO) {
        cancelAllActiveCalls()
        val bodyBytes = revokeReqAdapter.toJson(RevokeSessionRequest(reason)).toByteArray(Charsets.UTF_8)
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "POST", "session/revoke", bodyBytes = bodyBytes)) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(bodyStr, response.code),
                        response.code,
                        parseErrorCode(bodyStr)
                    )
                }
                val parsed = revokeRespAdapter.fromJson(bodyStr) ?: RevokeSessionResponse(ok = true, revoked = true)
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while revoking session (local token cleared).")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to revoke session")
        }
    }

    suspend fun revokeChatToken(
        profile: ConnectionProfile,
        sessionToken: String,
        reason: String = "operator_yanked_chat"
    ): BridgeResult<RevokeSessionResponse> = withContext(Dispatchers.IO) {
        val bodyBytes = revokeReqAdapter.toJson(RevokeSessionRequest(reason)).toByteArray(Charsets.UTF_8)
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "POST", "session/revoke-chat", bodyBytes = bodyBytes)) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(bodyStr, response.code),
                        response.code,
                        parseErrorCode(bodyStr)
                    )
                }
                val parsed = revokeRespAdapter.fromJson(bodyStr) ?: RevokeSessionResponse(ok = true, revoked = true)
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while revoking chat token.")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to revoke chat token")
        }
    }

    suspend fun resetCircuitBreaker(
        profile: ConnectionProfile,
        sessionToken: String
    ): BridgeResult<SimpleStatusResponse> = withContext(Dispatchers.IO) {
        val bodyBytes = "{}".toByteArray(Charsets.UTF_8)
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "POST", "session/reset-breaker", bodyBytes = bodyBytes)) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(bodyStr, response.code),
                        response.code,
                        parseErrorCode(bodyStr)
                    )
                }
                val parsed = simpleStatusAdapter.fromJson(bodyStr) ?: SimpleStatusResponse(ok = true)
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while resetting circuit breaker.")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to reset circuit breaker")
        }
    }

    suspend fun cancelBridgeProcesses(
        profile: ConnectionProfile,
        sessionToken: String
    ): BridgeResult<SimpleStatusResponse> = withContext(Dispatchers.IO) {
        val bodyBytes = "{}".toByteArray(Charsets.UTF_8)
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "POST", "exec/cancel", bodyBytes = bodyBytes)) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(parseErrorMessage(bodyStr, response.code), response.code)
                }
                BridgeResult.Success(simpleStatusAdapter.fromJson(bodyStr) ?: SimpleStatusResponse(ok = true))
            }
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to cancel remote processes")
        }
    }

    suspend fun listFiles(
        profile: ConnectionProfile,
        sessionToken: String,
        path: String
    ): BridgeResult<DirectoryResponse> = withContext(Dispatchers.IO) {
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "GET", "files", mapOf("path" to path))) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(parseErrorMessage(bodyStr, response.code), response.code, parseErrorCode(bodyStr))
                }
                if (!verifyResponseProof(signed, response.code, response.header("X-Gravity-Server-Response-Proof"))) {
                    return@withContext BridgeResult.Failure("Bridge response HMAC verification failed.", 401, "auth_failed")
                }
                val parsed = dirAdapter.fromJson(bodyStr)
                    ?: return@withContext BridgeResult.Failure("Invalid directory payload")
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while listing $path")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to list directory")
        }
    }

    suspend fun fetchTree(
        profile: ConnectionProfile,
        sessionToken: String,
        rootPath: String,
        depth: Int = 2
    ): BridgeResult<TreeResponse> = withContext(Dispatchers.IO) {
        val signed = when (
            val s = buildSignedRequest(
                profile,
                sessionToken,
                "GET",
                "tree",
                mapOf("path" to rootPath, "depth" to depth.coerceIn(1, 4).toString())
            )
        ) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    if (!verifyResponseProof(signed, response.code, response.header("X-Gravity-Server-Response-Proof"))) {
                        return@withContext BridgeResult.Failure("Bridge response HMAC verification failed.", 401, "auth_failed")
                    }
                    val parsed = treeAdapter.fromJson(bodyStr)
                    if (parsed != null) {
                        return@withContext BridgeResult.Success(parsed)
                    }
                }
                BridgeResult.Failure(parseErrorMessage(bodyStr, response.code), response.code, parseErrorCode(bodyStr))
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while loading workspace tree at $rootPath")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to load workspace tree")
        }
    }

    suspend fun readFile(
        profile: ConnectionProfile,
        sessionToken: String,
        path: String
    ): BridgeResult<FileContentResponse> = withContext(Dispatchers.IO) {
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "GET", "file", mapOf("path" to path))) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(parseErrorMessage(bodyStr, response.code), response.code, parseErrorCode(bodyStr))
                }
                if (!verifyResponseProof(signed, response.code, response.header("X-Gravity-Server-Response-Proof"))) {
                    return@withContext BridgeResult.Failure("Bridge response HMAC verification failed.", 401, "auth_failed")
                }
                val parsed = fileContentAdapter.fromJson(bodyStr)
                    ?: return@withContext BridgeResult.Failure("Invalid file payload")
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while reading $path")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to read file")
        }
    }

    suspend fun saveFile(
        profile: ConnectionProfile,
        sessionToken: String,
        path: String,
        content: String
    ): BridgeResult<SimpleStatusResponse> = withContext(Dispatchers.IO) {
        val bodyBytes = saveFileAdapter.toJson(SaveFileRequest(path, content)).toByteArray(Charsets.UTF_8)
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "PUT", "file", bodyBytes = bodyBytes)) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(parseErrorMessage(bodyStr, response.code), response.code, parseErrorCode(bodyStr))
                }
                if (!verifyResponseProof(signed, response.code, response.header("X-Gravity-Server-Response-Proof"))) {
                    return@withContext BridgeResult.Failure("Bridge response HMAC verification failed.", 401, "auth_failed")
                }
                val parsed = simpleStatusAdapter.fromJson(bodyStr) ?: SimpleStatusResponse(ok = true, path = path)
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while saving $path")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to save file")
        }
    }

    suspend fun createEntry(
        profile: ConnectionProfile,
        sessionToken: String,
        path: String,
        isDir: Boolean
    ): BridgeResult<SimpleStatusResponse> = withContext(Dispatchers.IO) {
        val bodyBytes = createEntryAdapter.toJson(CreateEntryRequest(path, isDir)).toByteArray(Charsets.UTF_8)
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "POST", "file/create", bodyBytes = bodyBytes)) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(parseErrorMessage(bodyStr, response.code), response.code, parseErrorCode(bodyStr))
                }
                if (!verifyResponseProof(signed, response.code, response.header("X-Gravity-Server-Response-Proof"))) {
                    return@withContext BridgeResult.Failure("Bridge response HMAC verification failed.", 401, "auth_failed")
                }
                val parsed = simpleStatusAdapter.fromJson(bodyStr) ?: SimpleStatusResponse(ok = true, path = path)
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while creating $path")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to create entry")
        }
    }

    suspend fun deleteEntry(
        profile: ConnectionProfile,
        sessionToken: String,
        path: String,
        confirm: Boolean = true
    ): BridgeResult<SimpleStatusResponse> = withContext(Dispatchers.IO) {
        val params = if (confirm) mapOf("path" to path, "confirm" to "true") else mapOf("path" to path)
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "DELETE", "file", params)) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(parseErrorMessage(bodyStr, response.code), response.code, parseErrorCode(bodyStr))
                }
                if (!verifyResponseProof(signed, response.code, response.header("X-Gravity-Server-Response-Proof"))) {
                    return@withContext BridgeResult.Failure("Bridge response HMAC verification failed.", 401, "auth_failed")
                }
                val parsed = simpleStatusAdapter.fromJson(bodyStr) ?: SimpleStatusResponse(ok = true, path = path)
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while deleting $path")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to delete entry")
        }
    }

    suspend fun streamShellCommand(
        profile: ConnectionProfile,
        sessionToken: String,
        command: String,
        cwd: String,
        onEvent: suspend (StreamEvent) -> Unit
    ): BridgeResult<Unit> = streamEndpoint(
        profile = profile,
        sessionToken = sessionToken,
        endpoint = "exec/stream",
        payloadJson = execReqAdapter.toJson(ExecRequest(command = command, cwd = cwd)),
        callSlot = activeShellCall,
        onEvent = onEvent
    )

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
    ): BridgeResult<Unit> = streamEndpoint(
        profile = profile,
        sessionToken = sessionToken,
        endpoint = "agy/stream",
        payloadJson = agyReqAdapter.toJson(
            AgyRunRequest(
                prompt = prompt,
                cwd = cwd,
                agyBin = profile.agyCommand.ifBlank { "agy" },
                mode = mode,
                extraArgs = extraArgs,
                continueThread = continueThread,
                conversationId = conversationId
            )
        ),
        callSlot = activeAgentCall,
        onEvent = onEvent
    )

    private suspend fun streamEndpoint(
        profile: ConnectionProfile,
        sessionToken: String,
        endpoint: String,
        payloadJson: String,
        callSlot: AtomicReference<Call?>,
        onEvent: suspend (StreamEvent) -> Unit
    ): BridgeResult<Unit> = withContext(Dispatchers.IO) {
        val bodyBytes = payloadJson.toByteArray(Charsets.UTF_8)
        val signed = when (
            val s = buildSignedRequest(
                profile = profile,
                sessionToken = sessionToken,
                method = "POST",
                path = endpoint,
                bodyBytes = bodyBytes,
                extraHeaders = mapOf("Accept" to "application/x-ndjson")
            )
        ) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        val call = streamClient.newCall(signed.request)
        callSlot.getAndSet(call)?.cancel()
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val errBody = response.body?.string().orEmpty()
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(errBody, response.code),
                        response.code,
                        parseErrorCode(errBody)
                    )
                }
                if (!verifyResponseProof(signed, response.code, response.header("X-Gravity-Server-Response-Proof"))) {
                    return@withContext BridgeResult.Failure("Bridge response HMAC verification failed.", 401, "auth_failed")
                }
                val source = response.body?.source()
                    ?: return@withContext BridgeResult.Failure("Empty stream from bridge")
                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isBlank()) continue
                    val event = runCatching { streamEventAdapter.fromJson(line) }.getOrNull()
                    if (event != null) {
                        onEvent(event)
                    }
                }
                BridgeResult.Success(Unit)
            }
        } catch (e: IOException) {
            if (call.isCanceled()) {
                BridgeResult.Failure("Execution cancelled by user")
            } else {
                BridgeResult.Failure("Connection dropped: ${e.message ?: "bridge unreachable"}")
            }
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Stream error")
        } finally {
            callSlot.compareAndSet(call, null)
        }
    }

    suspend fun fetchCronStatus(
        profile: ConnectionProfile,
        sessionToken: String
    ): BridgeResult<CronStatusResponse> = withContext(Dispatchers.IO) {
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "GET", "cron/status")) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(bodyStr, response.code),
                        response.code,
                        parseErrorCode(bodyStr)
                    )
                }
                if (!verifyResponseProof(signed, response.code, response.header("X-Gravity-Server-Response-Proof"))) {
                    return@withContext BridgeResult.Failure("Bridge response HMAC verification failed.", 401, "auth_failed")
                }
                val parsed = cronStatusAdapter.fromJson(bodyStr)
                    ?: return@withContext BridgeResult.Failure("Malformed cron status JSON")
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while loading cron status.")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to load cron status")
        }
    }

    suspend fun fetchCronLogs(
        profile: ConnectionProfile,
        sessionToken: String,
        limit: Int = 20
    ): BridgeResult<CronLogsResponse> = withContext(Dispatchers.IO) {
        val signed = when (
            val s = buildSignedRequest(
                profile,
                sessionToken,
                "GET",
                "cron/logs",
                queryParams = mapOf("limit" to limit.coerceIn(1, 100).toString())
            )
        ) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(bodyStr, response.code),
                        response.code,
                        parseErrorCode(bodyStr)
                    )
                }
                if (!verifyResponseProof(signed, response.code, response.header("X-Gravity-Server-Response-Proof"))) {
                    return@withContext BridgeResult.Failure("Bridge response HMAC verification failed.", 401, "auth_failed")
                }
                val parsed = cronLogsAdapter.fromJson(bodyStr)
                    ?: return@withContext BridgeResult.Failure("Malformed cron logs JSON")
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while loading cron logs.")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to load cron logs")
        }
    }

    suspend fun armCron(
        profile: ConnectionProfile,
        sessionToken: String,
        ttlSec: Int = 1200
    ): BridgeResult<CronStatusResponse> = withContext(Dispatchers.IO) {
        val bodyBytes = cronArmReqAdapter.toJson(CronArmRequest(ttlSec)).toByteArray(Charsets.UTF_8)
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "POST", "cron/arm", bodyBytes = bodyBytes)) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(bodyStr, response.code),
                        response.code,
                        parseErrorCode(bodyStr)
                    )
                }
                val parsed = cronStatusAdapter.fromJson(bodyStr)
                    ?: return@withContext BridgeResult.Failure("Malformed cron arm response")
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while arming cron.")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to arm cron")
        }
    }

    suspend fun revokeCron(
        profile: ConnectionProfile,
        sessionToken: String,
        reason: String = "operator_revoked_cron",
        disableJobs: Boolean = true
    ): BridgeResult<RevokeSessionResponse> = withContext(Dispatchers.IO) {
        val bodyBytes = cronRevokeReqAdapter.toJson(CronRevokeRequest(reason, disableJobs)).toByteArray(Charsets.UTF_8)
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "POST", "cron/revoke", bodyBytes = bodyBytes)) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(bodyStr, response.code),
                        response.code,
                        parseErrorCode(bodyStr)
                    )
                }
                val parsed = revokeRespAdapter.fromJson(bodyStr) ?: RevokeSessionResponse(ok = true, revoked = true)
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while revoking cron.")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to revoke cron")
        }
    }

    suspend fun updateCronJob(
        profile: ConnectionProfile,
        sessionToken: String,
        jobId: String,
        enabled: Boolean? = null,
        emergency: Boolean? = null,
        maxTurns: Int? = null,
        timeoutSec: Int? = null
    ): BridgeResult<CronStatusResponse> = withContext(Dispatchers.IO) {
        val bodyBytes = cronJobUpdateReqAdapter.toJson(
            CronJobUpdateRequest(jobId, enabled, emergency, maxTurns, timeoutSec)
        ).toByteArray(Charsets.UTF_8)
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "POST", "cron/job", bodyBytes = bodyBytes)) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            probeClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(bodyStr, response.code),
                        response.code,
                        parseErrorCode(bodyStr)
                    )
                }
                val parsed = cronStatusAdapter.fromJson(bodyStr)
                    ?: return@withContext BridgeResult.Failure("Malformed cron job response")
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while updating cron job.")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to update cron job")
        }
    }

    suspend fun runCronJob(
        profile: ConnectionProfile,
        sessionToken: String,
        jobId: String
    ): BridgeResult<CronRunResponse> = withContext(Dispatchers.IO) {
        val bodyBytes = cronRunReqAdapter.toJson(CronRunRequest(jobId)).toByteArray(Charsets.UTF_8)
        val signed = when (val s = buildSignedRequest(profile, sessionToken, "POST", "cron/run", bodyBytes = bodyBytes)) {
            is BridgeResult.Success -> s.data
            is BridgeResult.Failure -> return@withContext s
        }
        try {
            streamClient.newCall(signed.request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(bodyStr, response.code),
                        response.code,
                        parseErrorCode(bodyStr)
                    )
                }
                val parsed = cronRunRespAdapter.fromJson(bodyStr)
                    ?: return@withContext BridgeResult.Failure("Malformed cron run response")
                BridgeResult.Success(parsed)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while running cron job.")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to run cron job")
        }
    }

    private fun parseErrorCode(body: String): String? =
        runCatching { simpleStatusAdapter.fromJson(body)?.error?.ifBlank { null } }.getOrNull()

    private fun parseErrorMessage(body: String, code: Int): String {
        val parsed = runCatching { simpleStatusAdapter.fromJson(body) }.getOrNull()
        if (parsed != null && parsed.message.isNotBlank()) return parsed.message
        return when (code) {
            401 -> "Unauthorized or session revoked — verify ephemeral session key"
            403 -> "Forbidden (outside workspace jail)"
            404 -> "Not found on PRoot Ubuntu filesystem"
            429 -> "Circuit breaker tripped — execution paused to prevent runaway agent loop"
            else -> "Bridge HTTP $code${if (body.isNotBlank()) ": ${body.take(120)}" else ""}"
        }
    }
}
