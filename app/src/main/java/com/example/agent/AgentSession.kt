package com.example.agent

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.GppGood
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.example.ui.GravityViewModel
import java.util.WeakHashMap
import com.example.ui.components.StatusPill
import com.example.ui.components.copyToClipboard
import com.example.ui.theme.CodeSmallTextStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

private val activeGravitySessions = WeakHashMap<GravityViewModel, AgentSession>()

@Composable
internal fun rememberAgentSession(vm: GravityViewModel): AgentSession {
    val context = LocalContext.current.applicationContext
    return remember(vm) {
        synchronized(activeGravitySessions) {
            activeGravitySessions.getOrPut(vm) {
                val created = AgentSession(context, vm, vm.viewModelScope)
                vm.addCloseable(java.io.Closeable { created.disable("viewmodel_cleared") })
                created
            }
        }
    }
}

internal class AgentSession(
    private val context: Context,
    private val vm: GravityViewModel,
    private val scope: CoroutineScope,
    private val defaultTtlSeconds: Long = LocalAgentServer.DEFAULT_TTL_SECONDS
) {
    private var server by mutableStateOf<LocalAgentServer?>(null)
    private var running by mutableStateOf<Job?>(null)
    private var failed by mutableStateOf(false)
    var lastNotice by mutableStateOf("")
        private set
    var lastIncidentLogPath by mutableStateOf("")
        private set
    var allowShell by mutableStateOf(false)
        private set

    val breaker = AgentCircuitBreaker(
        onTrip = {
            // Frequency spike / failure streak tripwire:
            // hard-revoke chat token, dump incident review log, cancel active runs, and close gateway!
            val active = server
            vm.cancelAllActiveRuns()
            if (active != null) {
                val logPath = active.revokeAll("tripwire_auto_close", closeListener = false)
                scope.launch(Dispatchers.Main) {
                    lastIncidentLogPath = logPath
                    lastNotice = "Tripwire fired — gateway closed & incident log saved"
                    disable("tripwire_auto_close", dumpLog = false)
                }
            }
        }
    )

    fun setAllowShellEnabled(enabled: Boolean) {
        allowShell = enabled
    }

    fun enable() {
        if (running != null) return
        failed = false
        lastNotice = ""
        breaker.reset()
        val incidentDir = File(context.filesDir, "gravity_incidents")
        running = scope.launch(Dispatchers.IO) {
            try {
                LocalAgentServer(
                    ttlSeconds = defaultTtlSeconds,
                    incidentDir = incidentDir,
                    onAutoShutdown = { reason, logPath ->
                        vm.cancelAllActiveRuns()
                        scope.launch(Dispatchers.Main) {
                            lastIncidentLogPath = logPath
                            lastNotice = reason
                            running = null
                            server = null
                        }
                    }
                ).use { listener ->
                    withContext(Dispatchers.Main) {
                        val workspace = AgentWorkspace(
                            backend = ViewModelGatewayBackend(vm),
                            breaker = breaker,
                            isShellAllowed = { allowShell },
                            onRevokeChatToken = { reason ->
                                val logPath = listener.revokeChatToken(reason)
                                scope.launch(Dispatchers.Main) {
                                    lastIncidentLogPath = logPath
                                    lastNotice = "Bridged chat_read token revoked ($reason)"
                                }
                                logPath
                            },
                            ttlRemainingProvider = { listener.ttlRemainingSeconds() },
                            lastIncidentLogProvider = { listener.lastIncidentLog.value }
                        )
                        listener.start(workspace::dispatch)
                        server = listener
                        awaitCancellation()
                    }
                }
            } catch (_: IOException) {
                withContext(Dispatchers.Main) {
                    failed = true
                    disable("socket_error", dumpLog = false)
                }
            }
        }
    }

    /** Hard-revokes ONLY the bridged chat_read token while keeping admin_cli operator token live. */
    fun revokeChatTokenOnly(reason: String = "user_yanked_chat") {
        val active = server ?: return
        val logPath = active.revokeChatToken(reason)
        if (logPath.isNotBlank()) lastIncidentLogPath = logPath
        lastNotice = "Bridged chat_read token hard-revoked (401)"
        vm.cancelAllActiveRuns()
    }

    /** Instant kill switch: hard-revokes ALL tokens, dumps incident log, closes sockets, cancels active runs. */
    fun disable(reason: String = "user_revoked", dumpLog: Boolean = true) {
        val active = server
        if (active != null && dumpLog && !active.sessionRevoked) {
            val logPath = active.revokeAll(reason, closeListener = false)
            if (logPath.isNotBlank()) lastIncidentLogPath = logPath
        }
        running?.cancel()
        running = null
        active?.close()
        server = null
        vm.cancelAllActiveRuns()
    }

    fun resetBreaker() {
        breaker.reset()
    }

    @Composable
    fun Panel(onShowMessage: (String) -> Unit) {
        val ctx = LocalContext.current
        val active = server
        val breakerState by breaker.state.collectAsStateWithLifecycle()
        val chatRevoked = active?.chatTokenRevoked?.collectAsStateWithLifecycle()?.value ?: false
        var ttlRemaining by remember(active) { mutableLongStateOf(active?.ttlRemainingSeconds() ?: 0L) }

        LaunchedEffect(active) {
            while (active != null) {
                ttlRemaining = active.ttlRemainingSeconds()
                delay(1000)
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(
                width = 1.dp,
                color = when {
                    breakerState.tripped -> MaterialTheme.colorScheme.error
                    active != null -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.7f)
                    else -> MaterialTheme.colorScheme.outline
                }
            )
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (active != null) Icons.Rounded.GppGood else Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = if (active != null) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "Local Agent Gateway (MCP / CLI)",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    StatusPill(
                        text = when {
                            breakerState.tripped -> "TRIPWIRE"
                            active != null -> "ACTIVE"
                            else -> "LOCKED"
                        },
                        containerColor = when {
                            breakerState.tripped -> MaterialTheme.colorScheme.errorContainer
                            active != null -> MaterialTheme.colorScheme.secondaryContainer
                            else -> MaterialTheme.colorScheme.surfaceVariant
                        },
                        contentColor = when {
                            breakerState.tripped -> MaterialTheme.colorScheme.error
                            active != null -> MaterialTheme.colorScheme.secondary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }

                Text(
                    text = "Hardened loopback gateway (127.0.0.1, mutual HMAC-SHA256) with privilege-separated tokens, hard 401 middleware revocation, and manual kill switch (no auto-disconnect).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Allow operator shell execution (admin_cli only)",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Off by default. Bridged chat_read tokens can NEVER call shell or file mutations.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = allowShell,
                        onCheckedChange = { setAllowShellEnabled(it) },
                        modifier = Modifier.testTag("gateway_allow_shell_switch")
                    )
                }

                if (active != null) {
                    val mins = ttlRemaining / 60
                    val secs = ttlRemaining % 60
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(MaterialTheme.colorScheme.background)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "127.0.0.1:${active.port}",
                                style = CodeSmallTextStyle,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Timer,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = if (ttlRemaining < 0L) {
                                        "Manual Kill • %d/%d".format(breakerState.turnsUsed, breakerState.maxTurns)
                                    } else {
                                        "TTL %02d:%02d • %d/%d".format(mins, secs, breakerState.turnsUsed, breakerState.maxTurns)
                                    },
                                    style = CodeSmallTextStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        // 1. Bridged chat_read token (least-privilege)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (chatRevoked) "Bridged Chat Token (REVOKED — 401)" else "Bridged Chat Token (chat_read — no shell)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (chatRevoked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
                                )
                                if (!chatRevoked) {
                                    SelectionContainer {
                                        Text(
                                            text = active.chatToken,
                                            style = CodeSmallTextStyle,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                            if (!chatRevoked) {
                                IconButton(
                                    onClick = {
                                        val exports = "export GRAVITY_PORT=${active.port} GRAVITY_TOKEN=${active.chatToken}"
                                        copyToClipboard(ctx, "GravityLink Chat Token", exports)
                                        onShowMessage("Copied read/chat-only GRAVITY_PORT & GRAVITY_TOKEN")
                                    },
                                    modifier = Modifier.testTag("copy_gateway_chat_token_button")
                                ) {
                                    Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy chat token", modifier = Modifier.size(18.dp))
                                }
                            }
                        }

                        if (!chatRevoked) {
                            OutlinedButton(
                                onClick = {
                                    revokeChatTokenOnly("user_yanked_chat")
                                    onShowMessage("Bridged chat_read token revoked (instant 401)")
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("yank_chat_token_button")
                            ) {
                                Icon(Icons.Rounded.Block, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Yank Bridged Chat Token Only", color = MaterialTheme.colorScheme.error)
                            }
                        }

                        // 2. Operator admin_cli token
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Operator Admin Token (admin_cli — hold privately)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                                SelectionContainer {
                                    Text(
                                        text = active.adminToken,
                                        style = CodeSmallTextStyle,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                            IconButton(
                                onClick = {
                                    val exports = "export GRAVITY_PORT=${active.port} GRAVITY_TOKEN=${active.adminToken}"
                                    copyToClipboard(ctx, "GravityLink Admin Token", exports)
                                    onShowMessage("Copied operator admin_cli GRAVITY_PORT & GRAVITY_TOKEN")
                                },
                                modifier = Modifier.testTag("copy_gateway_token_button")
                            ) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy admin token", modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }

                if (lastNotice.isNotBlank() || breakerState.tripped) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(MaterialTheme.colorScheme.errorContainer)
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error
                            )
                            Column {
                                Text(
                                    text = lastNotice.ifBlank { breakerState.tripReason.ifBlank { "Tripwire triggered." } },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                if (lastIncidentLogPath.isNotBlank()) {
                                    Text(
                                        text = "Review log: ${File(lastIncidentLogPath).name}",
                                        style = CodeSmallTextStyle,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                        }
                        if (breakerState.tripped) {
                            TextButton(
                                onClick = {
                                    resetBreaker()
                                    lastNotice = ""
                                    onShowMessage("Loop guard circuit breaker reset")
                                },
                                modifier = Modifier.testTag("reset_gateway_breaker_button")
                            ) {
                                Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Reset")
                            }
                        }
                    }
                }

                if (failed) {
                    Text(
                        text = "Could not open loopback gateway socket.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                if (active == null) {
                    OutlinedButton(
                        onClick = { enable() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("toggle_gateway_button")
                    ) {
                        Icon(Icons.Rounded.Shield, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Enable Local Agent Gateway")
                    }
                } else {
                    Button(
                        onClick = {
                            disable("user_revoked")
                            onShowMessage("Local Agent Gateway hard-revoked and incident log saved")
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("toggle_gateway_button")
                    ) {
                        Icon(Icons.Rounded.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Revoke All & Disable Gateway")
                    }
                }
            }
        }
    }
}
