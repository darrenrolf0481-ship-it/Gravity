package com.example.data.network

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class HealthResponse(
    val status: String = "ok",
    val distro: String = "ubuntu",
    @Json(name = "ubuntu_version") val ubuntuVersion: String = "",
    @Json(name = "agy_available") val agyAvailable: Boolean = false,
    @Json(name = "agy_version") val agyVersion: String = "",
    @Json(name = "agy_path") val agyPath: String = "",
    val workspace: String = "/root/workspace",
    val hostname: String = "",
    @Json(name = "uptime_seconds") val uptimeSeconds: Long = 0,
    @Json(name = "python_version") val pythonVersion: String = ""
)

data class HealthProbeResult(
    val health: HealthResponse,
    val latencyMs: Long
)

@JsonClass(generateAdapter = true)
data class FileEntry(
    val name: String,
    val path: String,
    @Json(name = "is_dir") val isDir: Boolean,
    val size: Long = 0,
    val modified: Long = 0
)

@JsonClass(generateAdapter = true)
data class DirectoryResponse(
    val path: String,
    val parent: String? = null,
    val entries: List<FileEntry> = emptyList()
)

@JsonClass(generateAdapter = true)
data class TreeResponse(
    val root: String,
    val parent: String? = null,
    val directories: Map<String, List<FileEntry>> = emptyMap()
)

@JsonClass(generateAdapter = true)
data class FileContentResponse(
    val path: String,
    val content: String = "",
    val size: Long = 0,
    val language: String = "text"
)

@JsonClass(generateAdapter = true)
data class SaveFileRequest(
    val path: String,
    val content: String
)

@JsonClass(generateAdapter = true)
data class CreateEntryRequest(
    val path: String,
    @Json(name = "is_dir") val isDir: Boolean = false
)

@JsonClass(generateAdapter = true)
data class SimpleStatusResponse(
    val ok: Boolean = true,
    val message: String = "",
    val path: String = ""
)

@JsonClass(generateAdapter = true)
data class ExecRequest(
    val command: String,
    val cwd: String,
    @Json(name = "timeout_sec") val timeoutSec: Int = 120
)

@JsonClass(generateAdapter = true)
data class AgyRunRequest(
    val prompt: String,
    val cwd: String,
    @Json(name = "agy_bin") val agyBin: String = "agy",
    val mode: String = "code",
    @Json(name = "extra_args") val extraArgs: String = ""
)

@JsonClass(generateAdapter = true)
data class StreamEvent(
    val type: String = "", // "meta", "stdout", "stderr", "done", "error"
    val data: String = "",
    val command: String = "",
    @Json(name = "exit_code") val exitCode: Int? = null,
    @Json(name = "duration_ms") val durationMs: Long = 0,
    val cwd: String? = null
)

sealed interface BridgeResult<out T> {
    data class Success<T>(val data: T) : BridgeResult<T>
    data class Failure(val message: String, val code: Int? = null) : BridgeResult<Nothing>
}
