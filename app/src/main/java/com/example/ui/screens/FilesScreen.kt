package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.NoteAdd
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SubdirectoryArrowLeft
import androidx.compose.material.icons.rounded.UnfoldLess
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.network.FileEntry
import com.example.ui.CodeEditorState
import com.example.ui.ConnectionStatus
import com.example.ui.FileTreeState
import com.example.ui.SourceFileClassifier
import com.example.ui.TreeRowNode
import com.example.ui.buildVisibleTreeRows
import com.example.ui.components.OfflineBridgeBanner
import com.example.ui.theme.CodeSmallTextStyle
import com.example.ui.theme.CodeTextStyle

private data class CreateTarget(val parentDir: String, val isDir: Boolean)

@Composable
fun FilesScreen(
    connectionStatus: ConnectionStatus,
    treeState: FileTreeState,
    editorState: CodeEditorState,
    onLoadTree: (String?) -> Unit,
    onToggleDirectory: (String) -> Unit,
    onRefreshDirectoryNode: (String) -> Unit,
    onExpandAll: () -> Unit,
    onCollapseAll: () -> Unit,
    onSearchChange: (String) -> Unit,
    onToggleHidden: () -> Unit,
    onToggleSourceOnly: () -> Unit,
    onTogglePinFile: (String) -> Unit,
    onClearPinnedFiles: () -> Unit,
    onSendPinnedToAgent: () -> Unit,
    onOpenEntry: (FileEntry) -> Unit,
    onCreateEntry: (parentDir: String, name: String, isDir: Boolean) -> Unit,
    onDeleteEntry: (FileEntry) -> Unit,
    onEditorContentChange: (String) -> Unit,
    onSaveFile: () -> Unit,
    onCloseEditor: () -> Unit,
    onAskAgentAboutFile: (String) -> Unit,
    onGoToConnect: () -> Unit,
    modifier: Modifier = Modifier
) {
    LaunchedEffect(connectionStatus) {
        if (
            connectionStatus is ConnectionStatus.Connected &&
            treeState.childrenByPath.isEmpty() &&
            !treeState.isLoadingRoot
        ) {
            onLoadTree(null)
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isSplitPane = maxWidth >= 720.dp

        if (isSplitPane) {
            Row(modifier = Modifier.fillMaxSize()) {
                FileTreeExplorerPane(
                    connectionStatus = connectionStatus,
                    treeState = treeState,
                    onLoadTree = onLoadTree,
                    onToggleDirectory = onToggleDirectory,
                    onRefreshDirectoryNode = onRefreshDirectoryNode,
                    onExpandAll = onExpandAll,
                    onCollapseAll = onCollapseAll,
                    onSearchChange = onSearchChange,
                    onToggleHidden = onToggleHidden,
                    onToggleSourceOnly = onToggleSourceOnly,
                    onTogglePinFile = onTogglePinFile,
                    onClearPinnedFiles = onClearPinnedFiles,
                    onSendPinnedToAgent = onSendPinnedToAgent,
                    onOpenEntry = onOpenEntry,
                    onCreateEntry = onCreateEntry,
                    onDeleteEntry = onDeleteEntry,
                    onAskAgentAboutFile = onAskAgentAboutFile,
                    onGoToConnect = onGoToConnect,
                    modifier = Modifier
                        .width(330.dp)
                        .fillMaxHeight()
                )
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.outline)
                )
                if (editorState.isOpen) {
                    CodeEditorPane(
                        editorState = editorState,
                        showBackButton = false,
                        onContentChange = onEditorContentChange,
                        onSave = onSaveFile,
                        onClose = onCloseEditor,
                        onAskAgent = { onAskAgentAboutFile(editorState.filePath) },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                } else {
                    EmptyEditorPlaceholder(modifier = Modifier.weight(1f))
                }
            }
        } else {
            if (editorState.isOpen) {
                BackHandler(onBack = onCloseEditor)
                CodeEditorPane(
                    editorState = editorState,
                    showBackButton = true,
                    onContentChange = onEditorContentChange,
                    onSave = onSaveFile,
                    onClose = onCloseEditor,
                    onAskAgent = { onAskAgentAboutFile(editorState.filePath) }
                )
            } else {
                FileTreeExplorerPane(
                    connectionStatus = connectionStatus,
                    treeState = treeState,
                    onLoadTree = onLoadTree,
                    onToggleDirectory = onToggleDirectory,
                    onRefreshDirectoryNode = onRefreshDirectoryNode,
                    onExpandAll = onExpandAll,
                    onCollapseAll = onCollapseAll,
                    onSearchChange = onSearchChange,
                    onToggleHidden = onToggleHidden,
                    onToggleSourceOnly = onToggleSourceOnly,
                    onTogglePinFile = onTogglePinFile,
                    onClearPinnedFiles = onClearPinnedFiles,
                    onSendPinnedToAgent = onSendPinnedToAgent,
                    onOpenEntry = onOpenEntry,
                    onCreateEntry = onCreateEntry,
                    onDeleteEntry = onDeleteEntry,
                    onAskAgentAboutFile = onAskAgentAboutFile,
                    onGoToConnect = onGoToConnect
                )
            }
        }
    }
}

@Composable
private fun FileTreeExplorerPane(
    connectionStatus: ConnectionStatus,
    treeState: FileTreeState,
    onLoadTree: (String?) -> Unit,
    onToggleDirectory: (String) -> Unit,
    onRefreshDirectoryNode: (String) -> Unit,
    onExpandAll: () -> Unit,
    onCollapseAll: () -> Unit,
    onSearchChange: (String) -> Unit,
    onToggleHidden: () -> Unit,
    onToggleSourceOnly: () -> Unit,
    onTogglePinFile: (String) -> Unit,
    onClearPinnedFiles: () -> Unit,
    onSendPinnedToAgent: () -> Unit,
    onOpenEntry: (FileEntry) -> Unit,
    onCreateEntry: (parentDir: String, name: String, isDir: Boolean) -> Unit,
    onDeleteEntry: (FileEntry) -> Unit,
    onAskAgentAboutFile: (String) -> Unit,
    onGoToConnect: () -> Unit,
    modifier: Modifier = Modifier
) {
    val visibleRows = remember(treeState) { buildVisibleTreeRows(treeState) }
    var createTarget by remember { mutableStateOf<CreateTarget?>(null) }
    var deleteCandidate by remember { mutableStateOf<FileEntry?>(null) }
    var showChangeRootDialog by remember { mutableStateOf(false) }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 840.dp)
        ) {
            // Tree Header + Controls
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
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
                            modifier = Modifier
                                .weight(1f)
                                .clip(MaterialTheme.shapes.small)
                                .clickable { showChangeRootDialog = true }
                                .padding(vertical = 2.dp)
                                .testTag("tree_root_selector")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AccountTree,
                                contentDescription = "Workspace root",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Column {
                                Text(
                                    text = "Workspace Tree",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = treeState.rootPath,
                                    style = CodeSmallTextStyle,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { treeState.parentPath?.let { onLoadTree(it) } },
                                enabled = treeState.parentPath != null,
                                modifier = Modifier.testTag("tree_up_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.SubdirectoryArrowLeft,
                                    contentDescription = "Move root up",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(
                                onClick = { createTarget = CreateTarget(treeState.rootPath, false) },
                                enabled = connectionStatus is ConnectionStatus.Connected,
                                modifier = Modifier.testTag("tree_new_file_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.NoteAdd,
                                    contentDescription = "New file in root",
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                            IconButton(
                                onClick = { createTarget = CreateTarget(treeState.rootPath, true) },
                                enabled = connectionStatus is ConnectionStatus.Connected,
                                modifier = Modifier.testTag("tree_new_folder_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CreateNewFolder,
                                    contentDescription = "New folder in root",
                                    tint = MaterialTheme.colorScheme.tertiary
                                )
                            }
                            IconButton(
                                onClick = { onLoadTree(treeState.rootPath) },
                                modifier = Modifier.testTag("tree_refresh_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "Refresh workspace tree",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    // Live Search Filter
                    OutlinedTextField(
                        value = treeState.searchQuery,
                        onValueChange = onSearchChange,
                        placeholder = {
                            Text(
                                text = "Filter files in tree…",
                                style = MaterialTheme.typography.bodySmall
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        trailingIcon = {
                            if (treeState.searchQuery.isNotEmpty()) {
                                IconButton(
                                    onClick = { onSearchChange("") },
                                    modifier = Modifier.testTag("tree_clear_search_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Clear filter",
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        },
                        singleLine = true,
                        textStyle = CodeSmallTextStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("tree_search_input")
                    )

                    // Filter Chips & Expand/Collapse Controls
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = treeState.sourceCodeOnly,
                            onClick = onToggleSourceOnly,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Code,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                            },
                            label = { Text("Source only") },
                            modifier = Modifier.testTag("tree_filter_source_chip")
                        )
                        FilterChip(
                            selected = treeState.showHidden,
                            onClick = onToggleHidden,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Visibility,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                            },
                            label = { Text("Hidden (.*)") },
                            modifier = Modifier.testTag("tree_filter_hidden_chip")
                        )
                        Surface(
                            modifier = Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable(onClick = onExpandAll)
                                .testTag("tree_expand_all_button"),
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.UnfoldMore,
                                    contentDescription = "Expand loaded folders",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(15.dp)
                                )
                                Text("Expand", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Surface(
                            modifier = Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable(onClick = onCollapseAll)
                                .testTag("tree_collapse_all_button"),
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.UnfoldLess,
                                    contentDescription = "Collapse all folders",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(15.dp)
                                )
                                Text("Collapse", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }

            // Pinned Files Context Action Bar
            if (treeState.pinnedContextPaths.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${treeState.pinnedContextPaths.size} source file(s) selected",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = onClearPinnedFiles,
                                modifier = Modifier.testTag("tree_clear_pinned_button")
                            ) {
                                Text("Clear")
                            }
                            Button(
                                onClick = onSendPinnedToAgent,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("tree_send_pinned_agent_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text("Send to agy")
                            }
                        }
                    }
                }
            }

            if (connectionStatus is ConnectionStatus.Offline) {
                OfflineBridgeBanner(
                    reason = connectionStatus.reason,
                    onGoToConnect = onGoToConnect,
                    modifier = Modifier.padding(14.dp)
                )
            }

            if (!treeState.error.isNullOrBlank() && connectionStatus is ConnectionStatus.Connected) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer
                ) {
                    Text(
                        text = treeState.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            // Tree Content
            if (treeState.isLoadingRoot) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                        Text(
                            text = "Scanning ${treeState.rootPath}…",
                            style = CodeSmallTextStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else if (visibleRows.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(28.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AccountTree,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(40.dp)
                        )
                        Text(
                            text = when {
                                connectionStatus is ConnectionStatus.Offline -> "Connect to browse your file tree"
                                treeState.searchQuery.isNotBlank() -> "No files match \"${treeState.searchQuery}\""
                                treeState.sourceCodeOnly -> "No source files in loaded directories"
                                else -> "Workspace directory is empty"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (connectionStatus is ConnectionStatus.Connected) {
                                "Tap the workspace path header to change directory, or create a new source file."
                            } else {
                                "Start agy_bridge.py in Termux PRoot Ubuntu and tap Test Link."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background),
                    contentPadding = PaddingValues(vertical = 6.dp)
                ) {
                    items(visibleRows, key = { it.entry.path }) { node ->
                        FileTreeRow(
                            node = node,
                            onRowClick = {
                                if (node.entry.isDir) {
                                    onToggleDirectory(node.entry.path)
                                } else {
                                    onOpenEntry(node.entry)
                                }
                            },
                            onTogglePin = { onTogglePinFile(node.entry.path) },
                            onCreateInside = { isDir ->
                                createTarget = CreateTarget(node.entry.path, isDir)
                            },
                            onSetAsRoot = { onLoadTree(node.entry.path) },
                            onRefreshDir = { onRefreshDirectoryNode(node.entry.path) },
                            onAskAgent = { onAskAgentAboutFile(node.entry.path) },
                            onDelete = { deleteCandidate = node.entry }
                        )
                    }
                }
            }
        }
    }

    if (showChangeRootDialog) {
        var pathInput by remember(treeState.rootPath) { mutableStateOf(treeState.rootPath) }
        AlertDialog(
            onDismissRequest = { showChangeRootDialog = false },
            title = { Text("Change Workspace Root") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Enter any directory path inside your PRoot Ubuntu container (for example /root/workspace or /sdcard/projects).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = pathInput,
                        onValueChange = { pathInput = it },
                        label = { Text("Ubuntu Directory Path") },
                        singleLine = true,
                        textStyle = CodeTextStyle,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("change_root_path_input")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onLoadTree(pathInput.trim())
                        showChangeRootDialog = false
                    },
                    enabled = pathInput.isNotBlank(),
                    modifier = Modifier.testTag("confirm_change_root_button")
                ) {
                    Text("Open Root")
                }
            },
            dismissButton = {
                TextButton(onClick = { showChangeRootDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (createTarget != null) {
        val target = createTarget!!
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { createTarget = null },
            title = { Text(if (target.isDir) "New Folder" else "New Source File") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Inside ${target.parentDir}",
                        style = CodeSmallTextStyle,
                        color = MaterialTheme.colorScheme.primary
                    )
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(if (target.isDir) "Folder name" else "File name (e.g. App.kt)") },
                        singleLine = true,
                        textStyle = CodeTextStyle,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("create_entry_name_input")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onCreateEntry(target.parentDir, name, target.isDir)
                        createTarget = null
                    },
                    enabled = name.isNotBlank(),
                    modifier = Modifier.testTag("confirm_create_entry_button")
                ) {
                    Text("Create")
                }
            },
            dismissButton = {
                TextButton(onClick = { createTarget = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (deleteCandidate != null) {
        val target = deleteCandidate!!
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            title = { Text("Delete ${target.name}?") },
            text = {
                Text(
                    text = "This permanently removes ${target.path} inside your PRoot Ubuntu container.",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteEntry(target)
                        deleteCandidate = null
                    },
                    modifier = Modifier.testTag("confirm_delete_entry_button")
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteCandidate = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun FileTreeRow(
    node: TreeRowNode,
    onRowClick: () -> Unit,
    onTogglePin: () -> Unit,
    onCreateInside: (Boolean) -> Unit,
    onSetAsRoot: () -> Unit,
    onRefreshDir: () -> Unit,
    onAskAgent: () -> Unit,
    onDelete: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val entry = node.entry
    val langTag = remember(entry.name, entry.isDir) {
        if (entry.isDir) "" else SourceFileClassifier.shortLanguageTag(entry.name)
    }

    val rowBg = when {
        node.isSelected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
        node.isPinnedForAgent -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
        else -> MaterialTheme.colorScheme.background
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .background(rowBg)
            .clickable(onClick = onRowClick)
            .padding(end = 4.dp)
            .testTag("tree_node_${entry.name}"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Active selection indicator bar on far left
        Box(
            modifier = Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(
                    if (node.isSelected) MaterialTheme.colorScheme.primary
                    else rowBg
                )
        )

        Spacer(modifier = Modifier.width(6.dp))

        // Tree hierarchy vertical indentation guides
        for (level in 0 until node.depth) {
            val drawLine = node.ancestorHasNextSibling.getOrNull(level) == true
            Box(
                modifier = Modifier
                    .width(18.dp)
                    .fillMaxHeight(),
                contentAlignment = Alignment.Center
            ) {
                if (drawLine) {
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.outlineVariant)
                    )
                }
            }
        }

        // Expand chevron / loading spinner (for dirs) or language badge (for files)
        if (entry.isDir) {
            Box(
                modifier = Modifier.size(24.dp),
                contentAlignment = Alignment.Center
            ) {
                if (node.isLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    Icon(
                        imageVector = if (node.isExpanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                        contentDescription = if (node.isExpanded) "Collapse folder" else "Expand folder",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                imageVector = if (node.isExpanded) Icons.Rounded.FolderOpen else Icons.Rounded.Folder,
                contentDescription = "Folder",
                tint = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(19.dp)
            )
        } else {
            Spacer(modifier = Modifier.width(6.dp))
            if (langTag.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = languageBadgeContainerColor(langTag),
                    border = BorderStroke(0.5.dp, languageBadgeContentColor(langTag).copy(alpha = 0.45f))
                ) {
                    Text(
                        text = langTag,
                        style = CodeSmallTextStyle.copy(fontWeight = FontWeight.Bold),
                        color = languageBadgeContentColor(langTag),
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                    )
                }
            } else {
                Icon(
                    imageVector = Icons.Rounded.Description,
                    contentDescription = "File",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Spacer(modifier = Modifier.width(8.dp))

        // Name & compact metadata
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.name,
                style = CodeTextStyle.copy(
                    fontWeight = if (entry.isDir || node.isSelected) FontWeight.Medium else FontWeight.Normal
                ),
                color = if (node.isSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (entry.isDir && node.knownChildCount != null) {
            Text(
                text = "${node.knownChildCount}",
                style = CodeSmallTextStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.padding(end = 4.dp)
            )
        } else if (!entry.isDir) {
            Text(
                text = formatTreeBytes(entry.size),
                style = CodeSmallTextStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.padding(end = 2.dp)
            )
            IconButton(
                onClick = onTogglePin,
                modifier = Modifier
                    .size(40.dp)
                    .testTag("pin_file_${entry.name}")
            ) {
                Icon(
                    imageVector = if (node.isPinnedForAgent) {
                        Icons.Rounded.CheckBox
                    } else {
                        Icons.Rounded.CheckBoxOutlineBlank
                    },
                    contentDescription = if (node.isPinnedForAgent) {
                        "Remove ${entry.name} from Antigravity context"
                    } else {
                        "Select ${entry.name} for Antigravity context"
                    },
                    tint = if (node.isPinnedForAgent) {
                        MaterialTheme.colorScheme.secondary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                    },
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Box {
            IconButton(
                onClick = { menuExpanded = true },
                modifier = Modifier
                    .size(40.dp)
                    .testTag("tree_menu_${entry.name}")
            ) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = "Actions for ${entry.name}",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false }
            ) {
                if (entry.isDir) {
                    DropdownMenuItem(
                        text = { Text("New file here") },
                        leadingIcon = { Icon(Icons.Rounded.NoteAdd, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onCreateInside(false)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("New folder here") },
                        leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onCreateInside(true)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Open as workspace root") },
                        leadingIcon = { Icon(Icons.Rounded.AccountTree, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onSetAsRoot()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Refresh folder") },
                        leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onRefreshDir()
                        }
                    )
                } else {
                    DropdownMenuItem(
                        text = { Text("Ask Antigravity about file") },
                        leadingIcon = { Icon(Icons.Rounded.AutoAwesome, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onAskAgent()
                        }
                    )
                }
                DropdownMenuItem(
                    text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                    leadingIcon = {
                        Icon(
                            Icons.Rounded.DeleteOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        onDelete()
                    }
                )
            }
        }
    }
}

@Composable
private fun languageBadgeContainerColor(tag: String) = when (tag) {
    "KT", "TS", "GO", "C", "C++" -> MaterialTheme.colorScheme.primaryContainer
    "PY", "SH", "JS", "RS" -> MaterialTheme.colorScheme.secondaryContainer
    "JSON", "{}", "YML", "TML", "MD" -> MaterialTheme.colorScheme.tertiaryContainer
    else -> MaterialTheme.colorScheme.surfaceContainerHigh
}

@Composable
private fun languageBadgeContentColor(tag: String) = when (tag) {
    "KT", "TS", "GO", "C", "C++" -> MaterialTheme.colorScheme.primary
    "PY", "SH", "JS", "RS" -> MaterialTheme.colorScheme.secondary
    "JSON", "{}", "YML", "TML", "MD" -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun formatTreeBytes(bytes: Long): String {
    if (bytes < 1024) return "${bytes}B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1fK".format(kb)
    return "%.1fM".format(kb / 1024.0)
}
