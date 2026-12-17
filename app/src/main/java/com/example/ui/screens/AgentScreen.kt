package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.local.AgentMessageEntity
import com.example.ui.AgentMode
import com.example.ui.ConnectionStatus
import com.example.ui.components.ConnectionPulseDot
import com.example.ui.components.OfflineBridgeBanner
import com.example.ui.components.StatusPill
import com.example.ui.components.copyToClipboard
import com.example.ui.theme.CodeSmallTextStyle
import com.example.ui.theme.CodeTextStyle

private val QuickAgentStarters = listOf(
    "Inspect this workspace and summarize the architecture",
    "Find and fix any build or syntax errors in the current project",
    "Write unit tests for the main module",
    "Review uncommitted git changes for edge cases"
)

@Composable
fun AgentScreen(
    connectionStatus: ConnectionStatus,
    currentCwd: String,
    messages: List<AgentMessageEntity>,
    selectedMode: AgentMode,
    continueThread: Boolean = true,
    extraArgs: String,
    draftPrompt: String,
    isRunning: Boolean,
    onDraftChange: (String) -> Unit,
    onModeChange: (AgentMode) -> Unit,
    onContinueThreadChange: (Boolean) -> Unit = {},
    onExtraArgsChange: (String) -> Unit,
    onSendPrompt: (String) -> Unit,
    onStopRun: () -> Unit,
    onClearHistory: () -> Unit,
    onGoToConnect: () -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var showFlagsDialog by remember { mutableStateOf(false) }
    var didInitialScroll by remember { mutableStateOf(false) }

    LaunchedEffect(messages.size, messages.lastOrNull()?.content?.length) {
        if (messages.isNotEmpty()) {
            if (!didInitialScroll) {
                listState.scrollToItem(messages.lastIndex)
                didInitialScroll = true
            } else {
                listState.animateScrollToItem(messages.lastIndex)
            }
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 840.dp)
        ) {
            // Top Agent Context Bar
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            ConnectionPulseDot(status = connectionStatus)
                            Column {
                                Text(
                                    text = "Antigravity CLI (agy)",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.FolderOpen,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Text(
                                        text = currentCwd,
                                        style = CodeSmallTextStyle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        Row {
                            IconButton(
                                onClick = { showFlagsDialog = true },
                                modifier = Modifier.testTag("agent_flags_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Tune,
                                    contentDescription = "CLI flags",
                                    tint = if (extraArgs.isNotBlank()) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                            IconButton(
                                onClick = onClearHistory,
                                enabled = messages.isNotEmpty() && !isRunning,
                                modifier = Modifier.testTag("agent_clear_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteSweep,
                                    contentDescription = "Clear Antigravity history",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AgentMode.entries.forEach { mode ->
                            FilterChip(
                                selected = selectedMode == mode,
                                onClick = { onModeChange(mode) },
                                label = { Text(mode.label) },
                                modifier = Modifier.testTag("agent_mode_${mode.key}")
                            )
                        }
                        if (selectedMode != AgentMode.RAW) {
                            FilterChip(
                                selected = continueThread,
                                onClick = { onContinueThreadChange(!continueThread) },
                                label = { Text(if (continueThread) "Continue Thread" else "New Thread") },
                                modifier = Modifier.testTag("agent_continue_thread")
                            )
                        }
                    }
                }
            }

            if (connectionStatus is ConnectionStatus.Offline) {
                OfflineBridgeBanner(
                    reason = connectionStatus.reason,
                    onGoToConnect = onGoToConnect,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                )
            }

            if (messages.isEmpty()) {
                AgentEmptyState(
                    onPickPrompt = { onDraftChange(it) },
                    modifier = Modifier.weight(1f)
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(messages, key = { it.id }) { msg ->
                        if (msg.role == "user") {
                            UserPromptBubble(message = msg)
                        } else {
                            AgentOutputCard(
                                message = msg,
                                isStreaming = isRunning && msg.id == messages.lastOrNull()?.id && msg.exitCode == null,
                                onCopy = {
                                    val copyPayload = buildString {
                                        if (msg.content.isNotBlank()) append(msg.content)
                                        if (msg.stderr.isNotBlank()) {
                                            if (isNotEmpty()) append("\n\n--- stderr ---\n")
                                            append(msg.stderr)
                                        }
                                    }
                                    copyToClipboard(context, "Antigravity Output", copyPayload)
                                    onShowMessage("Copied output to clipboard")
                                }
                            )
                        }
                    }
                }
            }

            // Prompt Composer Bar
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = draftPrompt,
                        onValueChange = onDraftChange,
                        placeholder = {
                            Text(
                                text = if (selectedMode == AgentMode.RAW) {
                                    "Args passed directly to agy (e.g. --help)"
                                } else {
                                    "Instruct Antigravity in $currentCwd…"
                                },
                                style = MaterialTheme.typography.bodyMedium
                            )
                        },
                        textStyle = CodeTextStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                        maxLines = 4,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("agent_prompt_input")
                    )

                    if (isRunning) {
                        FilledIconButton(
                            onClick = onStopRun,
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ),
                            modifier = Modifier
                                .size(52.dp)
                                .testTag("agent_stop_button")
                        ) {
                            Icon(Icons.Rounded.Stop, contentDescription = "Stop Antigravity run")
                        }
                    } else {
                        FilledIconButton(
                            onClick = { onSendPrompt(draftPrompt) },
                            enabled = draftPrompt.isNotBlank(),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier
                                .size(52.dp)
                                .testTag("agent_send_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.roundedSendOrFallback(),
                                contentDescription = "Run Antigravity prompt"
                            )
                        }
                    }
                }
            }
        }
    }

    if (showFlagsDialog) {
        var tempArgs by remember(extraArgs) { mutableStateOf(extraArgs) }
        AlertDialog(
            onDismissRequest = { showFlagsDialog = false },
            title = { Text("Extra Antigravity CLI Flags") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Optional flags appended when invoking agy inside PRoot Ubuntu (e.g. --model gemini-2.5-pro or --yolo).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = tempArgs,
                        onValueChange = { tempArgs = it },
                        label = { Text("Extra CLI Flags") },
                        singleLine = true,
                        textStyle = CodeTextStyle,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("agent_extra_args_input")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onExtraArgsChange(tempArgs.trim())
                        showFlagsDialog = false
                    },
                    modifier = Modifier.testTag("save_agent_flags_button")
                ) {
                    Text("Apply")
                }
            },
            dismissButton = {
                TextButton(onClick = { showFlagsDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

private fun Icons.AutoMirrored.roundedSendOrFallback() = Icons.AutoMirrored.Rounded.Send

@Composable
private fun AgentEmptyState(
    onPickPrompt: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))
        ) {
            Icon(
                imageVector = Icons.Rounded.AutoAwesome,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(16.dp)
                    .size(32.dp)
            )
        }
        Spacer(modifier = Modifier.height(14.dp))
        Text(
            text = "Drive Antigravity Locally",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Every prompt executes your local agy CLI inside Termux PRoot Ubuntu and streams real-time output directly to this console.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(18.dp))
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            QuickAgentStarters.forEachIndexed { idx, prompt ->
                AssistChip(
                    onClick = { onPickPrompt(prompt) },
                    label = {
                        Text(
                            text = prompt,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("agent_starter_chip_$idx")
                )
            }
        }
    }
}

@Composable
private fun UserPromptBubble(message: AgentMessageEntity) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End
    ) {
        Surface(
            modifier = Modifier.widthIn(max = 560.dp),
            shape = RoundedCornerShape(16.dp, 4.dp, 16.dp, 16.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = message.promptMode.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = message.content,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun AgentOutputCard(
    message: AgentMessageEntity,
    isStreaming: Boolean,
    onCopy: () -> Unit
) {
    val succeeded = message.exitCode == 0
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            when {
                isStreaming -> MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                message.exitCode == null -> MaterialTheme.colorScheme.outline
                succeeded -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.4f)
                else -> MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
            }
        )
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    if (isStreaming) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Text(
                        text = message.commandExecuted.ifBlank { "agy" },
                        style = CodeSmallTextStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (message.exitCode != null) {
                        StatusPill(
                            text = if (succeeded) "EXIT 0 • ${message.durationMs}ms" else "EXIT ${message.exitCode}",
                            containerColor = if (succeeded) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.errorContainer
                            },
                            contentColor = if (succeeded) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.error
                            }
                        )
                    }
                    IconButton(
                        onClick = onCopy,
                        modifier = Modifier
                            .size(36.dp)
                            .testTag("copy_agent_msg_${message.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = "Copy Antigravity output",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            if (message.content.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.background,
                            MaterialTheme.shapes.small
                        )
                        .padding(10.dp)
                ) {
                    Text(
                        text = message.content.trimEnd(),
                        style = CodeTextStyle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            } else if (isStreaming) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Streaming output from PRoot Ubuntu…",
                    style = CodeSmallTextStyle,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (message.stderr.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                            MaterialTheme.shapes.small
                        )
                        .padding(10.dp)
                ) {
                    Text(
                        text = message.stderr.trimEnd(),
                        style = CodeSmallTextStyle,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}
