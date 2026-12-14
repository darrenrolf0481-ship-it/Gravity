package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.local.CommandSnippetEntity
import com.example.data.local.TerminalLogEntity
import com.example.ui.ConnectionStatus
import com.example.ui.components.ConnectionPulseDot
import com.example.ui.components.OfflineBridgeBanner
import com.example.ui.components.StatusPill
import com.example.ui.components.copyToClipboard
import com.example.ui.theme.CodeSmallTextStyle
import com.example.ui.theme.CodeTextStyle

private val ShellQuickTokens = listOf("agy ", "git ", "ls -la", "cd ..", " | ", " && ", "~/")

@Composable
fun ShellScreen(
    connectionStatus: ConnectionStatus,
    distroName: String,
    currentCwd: String,
    logs: List<TerminalLogEntity>,
    snippets: List<CommandSnippetEntity>,
    isRunning: Boolean,
    onRunCommand: (String) -> Unit,
    onStopRun: () -> Unit,
    onClearLogs: () -> Unit,
    onAddSnippet: (String, String, String) -> Unit,
    onDeleteSnippet: (CommandSnippetEntity) -> Unit,
    onGoToConnect: () -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var commandInput by remember { mutableStateOf("") }
    var showAddSnippet by remember { mutableStateOf(false) }

    LaunchedEffect(logs.size, logs.lastOrNull()?.stdout?.length) {
        if (logs.isNotEmpty()) {
            listState.animateScrollToItem(logs.lastIndex)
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
            // Terminal Header
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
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
                                text = "root@$distroName",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.secondary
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

                    Row {
                        IconButton(
                            onClick = { showAddSnippet = true },
                            modifier = Modifier.testTag("shell_add_snippet_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = "Save new command snippet",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        IconButton(
                            onClick = onClearLogs,
                            enabled = logs.isNotEmpty() && !isRunning,
                            modifier = Modifier.testTag("shell_clear_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteSweep,
                                contentDescription = "Clear shell history",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Saved Snippets Rail
            if (snippets.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.7f))
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.BookmarkBorder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(16.dp)
                    )
                    snippets.forEach { snippet ->
                        AssistChip(
                            onClick = { onRunCommand(snippet.command) },
                            label = {
                                Text(
                                    text = snippet.label,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            modifier = Modifier.testTag("snippet_chip_${snippet.id}")
                        )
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

            // Output Scroll Area
            if (logs.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(28.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Terminal,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(40.dp)
                        )
                        Text(
                            text = "PRoot Ubuntu Shell Ready",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = "Tap a saved snippet above or run any bash, git, python, or agy command directly in $currentCwd.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.background),
                    contentPadding = PaddingValues(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(logs, key = { it.id }) { entry ->
                        TerminalEntryCard(
                            entry = entry,
                            isStreaming = isRunning && entry.id == logs.lastOrNull()?.id,
                            onCopy = {
                                val text = buildString {
                                    append("$ ${entry.command}\n")
                                    if (entry.stdout.isNotBlank()) append(entry.stdout)
                                    if (entry.stderr.isNotBlank()) append("\n${entry.stderr}")
                                }
                                copyToClipboard(context, "Shell output", text)
                                onShowMessage("Copied terminal output")
                            }
                        )
                    }
                }
            }

            // Programmer Accessory Tokens
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ShellQuickTokens.forEachIndexed { idx, token ->
                    Surface(
                        modifier = Modifier
                            .clip(MaterialTheme.shapes.small)
                            .clickable { commandInput += token }
                            .testTag("shell_token_$idx"),
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Text(
                            text = token.trim(),
                            style = CodeSmallTextStyle,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            // Shell Command Composer
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = commandInput,
                        onValueChange = { commandInput = it },
                        prefix = {
                            Text(
                                text = "$ ",
                                style = CodeTextStyle,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        },
                        placeholder = {
                            Text(
                                text = "bash command…",
                                style = CodeTextStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        textStyle = CodeTextStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                if (commandInput.isNotBlank() && !isRunning) {
                                    onRunCommand(commandInput)
                                    commandInput = ""
                                }
                            }
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("shell_command_input")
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
                                .testTag("shell_stop_button")
                        ) {
                            Icon(Icons.Rounded.Stop, contentDescription = "Stop running command")
                        }
                    } else {
                        FilledIconButton(
                            onClick = {
                                if (commandInput.isNotBlank()) {
                                    onRunCommand(commandInput)
                                    commandInput = ""
                                }
                            },
                            enabled = commandInput.isNotBlank(),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.secondary,
                                contentColor = MaterialTheme.colorScheme.onSecondary
                            ),
                            modifier = Modifier
                                .size(52.dp)
                                .testTag("shell_run_button")
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = "Execute command")
                        }
                    }
                }
            }
        }
    }

    if (showAddSnippet) {
        var label by remember { mutableStateOf("") }
        var cmd by remember { mutableStateOf(commandInput) }
        AlertDialog(
            onDismissRequest = { showAddSnippet = false },
            title = { Text("Save Quick Command") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = label,
                        onValueChange = { label = it },
                        label = { Text("Label (e.g. Run Tests)") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("snippet_label_input")
                    )
                    OutlinedTextField(
                        value = cmd,
                        onValueChange = { cmd = it },
                        label = { Text("Bash Command") },
                        textStyle = CodeTextStyle,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("snippet_command_input")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onAddSnippet(label, cmd, "Custom")
                        showAddSnippet = false
                    },
                    enabled = label.isNotBlank() && cmd.isNotBlank(),
                    modifier = Modifier.testTag("save_snippet_button")
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddSnippet = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun TerminalEntryCard(
    entry: TerminalLogEntity,
    isStreaming: Boolean,
    onCopy: () -> Unit
) {
    val ok = entry.exitCode == 0
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (isStreaming) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    } else {
                        Text(
                            text = "$",
                            style = CodeTextStyle,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                    Text(
                        text = entry.command,
                        style = CodeTextStyle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (!isStreaming) {
                        StatusPill(
                            text = if (ok) "0 • ${entry.durationMs}ms" else "ERR ${entry.exitCode}",
                            containerColor = if (ok) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.errorContainer
                            },
                            contentColor = if (ok) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.error
                            }
                        )
                    }
                    IconButton(
                        onClick = onCopy,
                        modifier = Modifier
                            .size(34.dp)
                            .testTag("copy_shell_log_${entry.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = "Copy command output",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }

            if (entry.stdout.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = entry.stdout.trimEnd(),
                    style = CodeSmallTextStyle,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.92f)
                )
            }

            if (entry.stderr.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = entry.stderr.trimEnd(),
                    style = CodeSmallTextStyle,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}
