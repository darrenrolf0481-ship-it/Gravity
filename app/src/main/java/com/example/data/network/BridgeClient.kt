package com.example.data.network

import com.example.data.local.ConnectionProfile
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class BridgeClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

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

    fun cancelActiveAgentCall() {
        activeAgentCall.getAndSet(null)?.cancel()
    }

    fun cancelActiveShellCall() {
        activeShellCall.getAndSet(null)?.cancel()
    }

    private fun buildRequest(
        profile: ConnectionProfile,
        path: String,
        queryParams: Map<String, String> = emptyMap()
    ): Request.Builder? {
        val baseUrl = profile.baseUrl.toHttpUrlOrNull() ?: return null
        val urlBuilder = baseUrl.newBuilder().addPathSegments(path.trimStart('/'))
        queryParams.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
        val builder = Request.Builder().url(urlBuilder.build())
        if (profile.authToken.isNotBlank()) {
            builder.header("Authorization", "Bearer ${profile.authToken.trim()}")
        }
        return builder
    }

    suspend fun probeHealth(profile: ConnectionProfile): BridgeResult<HealthProbeResult> =
        withContext(Dispatchers.IO) {
            val reqBuilder = buildRequest(profile, "health")
                ?: return@withContext BridgeResult.Failure("Invalid host or port: ${profile.baseUrl}")
            val startNs = System.nanoTime()
            try {
                probeClient.newCall(reqBuilder.get().build()).execute().use { response ->
                    val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                    val bodyStr = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val hint = when (response.code) {
                            401, 403 -> "Authentication failed (check Bearer token)"
                            else -> "Bridge HTTP ${response.code}: ${bodyStr.take(140)}"
                        }
                        return@withContext BridgeResult.Failure(hint, response.code)
                    }
                    val parsed = healthAdapter.fromJson(bodyStr)
                        ?: return@withContext BridgeResult.Failure("Malformed health JSON from bridge")
                    BridgeResult.Success(HealthProbeResult(parsed, elapsedMs))
                }
            } catch (e: IOException) {
                BridgeResult.Failure(
                    "Cannot reach ${profile.baseUrl}. Start agy_bridge.py inside Termux PRoot Ubuntu."
                )
            } catch (e: Exception) {
                BridgeResult.Failure(e.message ?: "Unexpected probe error")
            }
        }

    suspend fun listFiles(profile: ConnectionProfile, path: String): BridgeResult<DirectoryResponse> =
        withContext(Dispatchers.IO) {
            val reqBuilder = buildRequest(profile, "files", mapOf("path" to path))
                ?: return@withContext BridgeResult.Failure("Invalid bridge URL")
            try {
                probeClient.newCall(reqBuilder.get().build()).execute().use { response ->
                    val bodyStr = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext BridgeResult.Failure(
                            parseErrorMessage(bodyStr, response.code),
                            response.code
                        )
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
        rootPath: String,
        depth: Int = 2
    ): BridgeResult<TreeResponse> = withContext(Dispatchers.IO) {
        val reqBuilder = buildRequest(
            profile,
            "tree",
            mapOf("path" to rootPath, "depth" to depth.coerceIn(1, 4).toString())
        ) ?: return@withContext BridgeResult.Failure("Invalid bridge URL")
        try {
            probeClient.newCall(reqBuilder.get().build()).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val parsed = treeAdapter.fromJson(bodyStr)
                    if (parsed != null) {
                        return@withContext BridgeResult.Success(parsed)
                    }
                }
                // Fallback to /files if an older agy_bridge.py instance is running
                if (response.code == 404) {
                    return@withContext when (val dirRes = listFiles(profile, rootPath)) {
                        is BridgeResult.Success -> BridgeResult.Success(
                            TreeResponse(
                                root = dirRes.data.path,
                                parent = dirRes.data.parent,
                                directories = mapOf(dirRes.data.path to dirRes.data.entries)
                            )
                        )
                        is BridgeResult.Failure -> dirRes
                    }
                }
                BridgeResult.Failure(parseErrorMessage(bodyStr, response.code), response.code)
            }
        } catch (e: IOException) {
            BridgeResult.Failure("Bridge unreachable while loading workspace tree at $rootPath")
        } catch (e: Exception) {
            BridgeResult.Failure(e.message ?: "Failed to load workspace tree")
        }
    }

    suspend fun readFile(profile: ConnectionProfile, path: String): BridgeResult<FileContentResponse> =
        withContext(Dispatchers.IO) {
            val reqBuilder = buildRequest(profile, "file", mapOf("path" to path))
                ?: return@withContext BridgeResult.Failure("Invalid bridge URL")
            try {
                probeClient.newCall(reqBuilder.get().build()).execute().use { response ->
                    val bodyStr = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext BridgeResult.Failure(
                            parseErrorMessage(bodyStr, response.code),
                            response.code
                        )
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
        path: String,
        content: String
    ): BridgeResult<SimpleStatusResponse> = withContext(Dispatchers.IO) {
        val reqBuilder = buildRequest(profile, "file")
            ?: return@withContext BridgeResult.Failure("Invalid bridge URL")
        val body = saveFileAdapter.toJson(SaveFileRequest(path, content)).toRequestBody(jsonMediaType)
        try {
            probeClient.newCall(reqBuilder.put(body).build()).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(bodyStr, response.code),
                        response.code
                    )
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
        path: String,
        isDir: Boolean
    ): BridgeResult<SimpleStatusResponse> = withContext(Dispatchers.IO) {
        val reqBuilder = buildRequest(profile, "file/create")
            ?: return@withContext BridgeResult.Failure("Invalid bridge URL")
        val body = createEntryAdapter.toJson(CreateEntryRequest(path, isDir)).toRequestBody(jsonMediaType)
        try {
            probeClient.newCall(reqBuilder.post(body).build()).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(bodyStr, response.code),
                        response.code
                    )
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

    suspend fun deleteEntry(profile: ConnectionProfile, path: String): BridgeResult<SimpleStatusResponse> =
        withContext(Dispatchers.IO) {
            val reqBuilder = buildRequest(profile, "file", mapOf("path" to path))
                ?: return@withContext BridgeResult.Failure("Invalid bridge URL")
            try {
                probeClient.newCall(reqBuilder.delete().build()).execute().use { response ->
                    val bodyStr = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext BridgeResult.Failure(
                            parseErrorMessage(bodyStr, response.code),
                            response.code
                        )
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
        command: String,
        cwd: String,
        onEvent: suspend (StreamEvent) -> Unit
    ): BridgeResult<Unit> = streamEndpoint(
        profile = profile,
        endpoint = "exec/stream",
        payloadJson = execReqAdapter.toJson(ExecRequest(command = command, cwd = cwd)),
        callSlot = activeShellCall,
        onEvent = onEvent
    )

    suspend fun streamAgyPrompt(
        profile: ConnectionProfile,
        prompt: String,
        cwd: String,
        mode: String,
        extraArgs: String,
        onEvent: suspend (StreamEvent) -> Unit
    ): BridgeResult<Unit> = streamEndpoint(
        profile = profile,
        endpoint = "agy/stream",
        payloadJson = agyReqAdapter.toJson(
            AgyRunRequest(
                prompt = prompt,
                cwd = cwd,
                agyBin = profile.agyCommand.ifBlank { "agy" },
                mode = mode,
                extraArgs = extraArgs
            )
        ),
        callSlot = activeAgentCall,
        onEvent = onEvent
    )

    private suspend fun streamEndpoint(
        profile: ConnectionProfile,
        endpoint: String,
        payloadJson: String,
        callSlot: AtomicReference<Call?>,
        onEvent: suspend (StreamEvent) -> Unit
    ): BridgeResult<Unit> = withContext(Dispatchers.IO) {
        val reqBuilder = buildRequest(profile, endpoint)
            ?: return@withContext BridgeResult.Failure("Invalid bridge URL")
        val request = reqBuilder
            .post(payloadJson.toRequestBody(jsonMediaType))
            .header("Accept", "application/x-ndjson")
            .build()
        val call = streamClient.newCall(request)
        callSlot.getAndSet(call)?.cancel()
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val errBody = response.body?.string().orEmpty()
                    return@withContext BridgeResult.Failure(
                        parseErrorMessage(errBody, response.code),
                        response.code
                    )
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

    private fun parseErrorMessage(body: String, code: Int): String {
        val parsed = runCatching { simpleStatusAdapter.fromJson(body) }.getOrNull()
        if (parsed != null && parsed.message.isNotBlank()) return parsed.message
        return when (code) {
            401, 403 -> "Unauthorized: verify Bearer token matches agy_bridge.py"
            404 -> "Not found on PRoot Ubuntu filesystem"
            else -> "Bridge HTTP $code${if (body.isNotBlank()) ": ${body.take(120)}" else ""}"
        }
    }
}
