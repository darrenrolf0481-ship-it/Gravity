package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "connection_profiles")
data class ConnectionProfile(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val host: String = "127.0.0.1",
    val port: Int = 8787,
    val useHttps: Boolean = false,
    val authToken: String,
    val distroName: String = "ubuntu",
    val workspacePath: String = "/root/workspace",
    val agyCommand: String = "agy",
    val isActive: Boolean = false,
    val lastConnectedAt: Long? = null
) {
    val baseUrl: String
        get() {
            val scheme = if (useHttps) "https" else "http"
            val trimmedHost = host.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
            return "$scheme://$trimmedHost:$port"
        }
}

@Entity(tableName = "agent_messages")
data class AgentMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val profileId: Long,
    val role: String, // "user", "agent", "system"
    val promptMode: String = "code",
    val content: String,
    val commandExecuted: String = "",
    val stderr: String = "",
    val exitCode: Int? = null,
    val durationMs: Long = 0,
    val workingDir: String = "",
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "terminal_logs")
data class TerminalLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val profileId: Long,
    val command: String,
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val workingDir: String,
    val durationMs: Long,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "command_snippets")
data class CommandSnippetEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val label: String,
    val command: String,
    val category: String = "Ubuntu"
)
