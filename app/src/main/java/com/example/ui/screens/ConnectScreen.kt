package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Launch
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.local.ConnectionProfile
import com.example.data.network.BridgeScriptGenerator
import com.example.ui.ConnectionStatus
import com.example.ui.components.CommandCopyBox
import com.example.ui.components.ConnectionPulseDot
import com.example.ui.components.StatusPill
import com.example.ui.components.copyToClipboard
import com.example.ui.components.launchTermux
import com.example.ui.theme.CodeSmallTextStyle

@Composable
fun ConnectScreen(
    profiles: List<ConnectionProfile>,
    activeProfile: ConnectionProfile?,
    connectionStatus: ConnectionStatus,
    onProbeConnection: () -> Unit,
    onSelectProfile: (ConnectionProfile) -> Unit,
    onSaveProfile: (ConnectionProfile) -> Unit,
    onDeleteProfile: (ConnectionProfile) -> Unit,
    onRotateToken: (ConnectionProfile) -> Unit,
    onShowMessage: (String) -> Unit,
    onOpenAgentTab: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showScriptDialog by remember { mutableStateOf(false) }
    var editingProfile by remember { mutableStateOf<ConnectionProfile?>(null) }
    var isCreatingProfile by remember { mutableStateOf(false) }
    var setupTabIndex by remember { mutableIntStateOf(0) }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 840.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item(key = "hero") {
                ConnectionHeroCard(
                    activeProfile = activeProfile,
                    status = connectionStatus,
                    onProbe = onProbeConnection,
                    onOpenTermux = {
                        val launched = launchTermux(context)
                        if (!launched) {
                            onShowMessage("Termux not found — install Termux from F-Droid first")
                        }
                    },
                    onOpenAgent = onOpenAgentTab
                )
            }

            if (activeProfile != null) {
                item(key = "bridge_setup") {
                    BridgeSetupCard(
                        profile = activeProfile,
                        selectedTab = setupTabIndex,
                        onSelectTab = { setupTabIndex = it },
                        onCopy = { label, text ->
                            copyToClipboard(context, label, text)
                            onShowMessage("Copied $label to clipboard")
                        },
                        onInspectScript = { showScriptDialog = true },
                        onRotateToken = { onRotateToken(activeProfile) }
                    )
                }
            }

            item(key = "profiles_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "Connection Profiles",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = "Switch between local PRoot Ubuntu instances or LAN hosts",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    FilledTonalButton(
                        onClick = { isCreatingProfile = true },
                        modifier = Modifier.testTag("add_profile_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("New")
                    }
                }
            }

            items(profiles, key = { it.id }) { profile ->
                ProfileCard(
                    profile = profile,
                    canDelete = profiles.size > 1,
                    onSelect = { onSelectProfile(profile) },
                    onEdit = { editingProfile = profile },
                    onDelete = { onDeleteProfile(profile) }
                )
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }

    if (showScriptDialog) {
        val scriptText = remember { BridgeScriptGenerator.pythonBridgeScript() }
        AlertDialog(
            onDismissRequest = { showScriptDialog = false },
            title = {
                Text(
                    text = "agy_bridge.py (Python 3 Stdlib)",
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.background)
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState())
                        .padding(12.dp)
                ) {
                    Text(
                        text = scriptText,
                        style = CodeSmallTextStyle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        copyToClipboard(context, "agy_bridge.py", scriptText)
                        onShowMessage("Copied full agy_bridge.py script")
                        showScriptDialog = false
                    },
                    modifier = Modifier.testTag("copy_full_script_button")
                ) {
                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Copy Script")
                }
            },
            dismissButton = {
                TextButton(onClick = { showScriptDialog = false }) {
                    Text("Close")
                }
            }
        )
    }

    if (isCreatingProfile || editingProfile != null) {
        ProfileEditorDialog(
            initial = editingProfile,
            onDismiss = {
                isCreatingProfile = false
                editingProfile = null
            },
            onSave = { updated ->
                onSaveProfile(updated)
                isCreatingProfile = false
                editingProfile = null
            }
        )
    }
}

@Composable
private fun ConnectionHeroCard(
    activeProfile: ConnectionProfile?,
    status: ConnectionStatus,
    onProbe: () -> Unit,
    onOpenTermux: () -> Unit,
    onOpenAgent: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = when (status) {
                is ConnectionStatus.Connected -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f)
                is ConnectionStatus.Connecting -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.6f)
                is ConnectionStatus.Offline -> MaterialTheme.colorScheme.outline
            }
        )
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            Image(
                painter = painterResource(id = R.drawable.img_workspace_hero_1796857613264),
                contentDescription = stringResource(R.string.cd_hero_banner),
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .matchParentSize()
                    .clip(MaterialTheme.shapes.large)
            )
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(
                                MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                                MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
                                MaterialTheme.colorScheme.surface.copy(alpha = 0.55f)
                            )
                        )
                    )
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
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
                        ConnectionPulseDot(status = status)
                        Text(
                            text = when (status) {
                                is ConnectionStatus.Connected -> "PRoot Bridge Online"
                                is ConnectionStatus.Connecting -> "Probing Loopback…"
                                is ConnectionStatus.Offline -> "Bridge Offline"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = when (status) {
                                is ConnectionStatus.Connected -> MaterialTheme.colorScheme.secondary
                                is ConnectionStatus.Connecting -> MaterialTheme.colorScheme.tertiary
                                is ConnectionStatus.Offline -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }

                    if (status is ConnectionStatus.Connected) {
                        StatusPill(
                            text = "${status.latencyMs} ms",
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.secondary
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = activeProfile?.name ?: "GravityLink",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = activeProfile?.let { "${it.baseUrl}  •  ${it.workspacePath}" }
                            ?: "No active profile",
                        style = CodeSmallTextStyle,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                when (status) {
                    is ConnectionStatus.Connected -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            StatusPill(
                                text = status.health.ubuntuVersion.ifBlank { "PRoot ${status.health.distro}" },
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.tertiary,
                                icon = Icons.Rounded.Memory
                            )
                            StatusPill(
                                text = if (status.health.agyAvailable) {
                                    "agy ${status.health.agyVersion.take(18)}"
                                } else {
                                    "agy CLI not found"
                                },
                                containerColor = if (status.health.agyAvailable) {
                                    MaterialTheme.colorScheme.secondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.errorContainer
                                },
                                contentColor = if (status.health.agyAvailable) {
                                    MaterialTheme.colorScheme.secondary
                                } else {
                                    MaterialTheme.colorScheme.error
                                },
                                icon = Icons.Rounded.AutoAwesome
                            )
                            if (status.health.pythonVersion.isNotBlank()) {
                                StatusPill(
                                    text = "Python ${status.health.pythonVersion}",
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                    is ConnectionStatus.Offline -> {
                        if (!status.reason.isNullOrBlank()) {
                            Text(
                                text = status.reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    is ConnectionStatus.Connecting -> Unit
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = onProbe,
                        enabled = status !is ConnectionStatus.Connecting,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("probe_connection_button")
                    ) {
                        if (status is ConnectionStatus.Connecting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.NetworkCheck,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(if (status is ConnectionStatus.Connected) "Re-Probe" else "Test Link")
                    }

                    if (status is ConnectionStatus.Connected) {
                        FilledTonalButton(
                            onClick = onOpenAgent,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("hero_open_agent_button"),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.secondary
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Open Agent")
                        }
                    } else {
                        OutlinedButton(
                            onClick = onOpenTermux,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("open_termux_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Launch,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Termux")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BridgeSetupCard(
    profile: ConnectionProfile,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    onCopy: (String, String) -> Unit,
    onInspectScript: () -> Unit,
    onRotateToken: () -> Unit
) {
    val termuxStartCmd = remember(profile) {
        BridgeScriptGenerator.oneLineTermuxStartCommand(profile)
    }
    val ubuntuStartCmd = remember(profile) {
        BridgeScriptGenerator.oneLineInsideUbuntuStartCommand(profile)
    }
    val prereqCmd = remember(profile.distroName) {
        BridgeScriptGenerator.termuxPrereqCommand(profile.distroName)
    }
    val installAgyCmd = remember(profile.distroName) {
        BridgeScriptGenerator.installAntigravityCommand(profile.distroName)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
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
                        imageVector = Icons.Rounded.Terminal,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "PRoot Ubuntu Bridge Launcher",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                TextButton(
                    onClick = onInspectScript,
                    modifier = Modifier.testTag("inspect_script_button")
                ) {
                    Icon(Icons.Rounded.Code, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Script")
                }
            }

            Text(
                text = "Paste this single command into Termux to start the authenticated Python 3 loopback bridge (zero extra packages required), then tap Test Link above.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = selectedTab == 0,
                    onClick = { onSelectTab(0) },
                    label = { Text("From Termux") },
                    modifier = Modifier.testTag("setup_tab_termux")
                )
                FilterChip(
                    selected = selectedTab == 1,
                    onClick = { onSelectTab(1) },
                    label = { Text("Inside Ubuntu") },
                    modifier = Modifier.testTag("setup_tab_ubuntu")
                )
                FilterChip(
                    selected = selectedTab == 2,
                    onClick = { onSelectTab(2) },
                    label = { Text("Install PRoot & agy") },
                    modifier = Modifier.testTag("setup_tab_install")
                )
            }

            when (selectedTab) {
                0 -> {
                    CommandCopyBox(
                        label = "Run in Termux (auto-enters proot-distro ${profile.distroName})",
                        command = termuxStartCmd,
                        onCopy = { onCopy("Termux bridge command", termuxStartCmd) },
                        testTag = "copy_termux_bridge_cmd"
                    )
                }
                1 -> {
                    CommandCopyBox(
                        label = "Run inside existing PRoot Ubuntu shell",
                        command = ubuntuStartCmd,
                        onCopy = { onCopy("Ubuntu bridge command", ubuntuStartCmd) },
                        testTag = "copy_ubuntu_bridge_cmd"
                    )
                }
                else -> {
                    CommandCopyBox(
                        label = "1. Install proot-distro & ${profile.distroName} (in Termux)",
                        command = prereqCmd,
                        onCopy = { onCopy("PRoot install command", prereqCmd) },
                        testTag = "copy_prereq_cmd"
                    )
                    CommandCopyBox(
                        label = "2. Install Python 3, Git & Antigravity CLI (agy)",
                        command = installAgyCmd,
                        onCopy = { onCopy("Antigravity install command", installAgyCmd) },
                        testTag = "copy_install_agy_cmd"
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Key,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = "Bearer: ${profile.authToken.take(8)}••••••••",
                        style = CodeSmallTextStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                TextButton(
                    onClick = onRotateToken,
                    modifier = Modifier.testTag("rotate_token_button")
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Rotate Token")
                }
            }
        }
    }
}

@Composable
private fun ProfileCard(
    profile: ConnectionProfile,
    canDelete: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onSelect)
            .testTag("profile_card_${profile.id}"),
        shape = MaterialTheme.shapes.medium,
        color = if (profile.isActive) {
            MaterialTheme.colorScheme.surfaceContainerHigh
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = BorderStroke(
            width = if (profile.isActive) 1.5.dp else 1.dp,
            color = if (profile.isActive) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outline
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = if (profile.isActive) Icons.Rounded.CheckCircle else Icons.Rounded.Dns,
                    contentDescription = if (profile.isActive) "Active profile" else "Saved profile",
                    tint = if (profile.isActive) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "${profile.baseUrl} • ${profile.distroName}",
                        style = CodeSmallTextStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "cwd: ${profile.workspacePath}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onEdit,
                    modifier = Modifier.testTag("edit_profile_${profile.id}")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = "Edit ${profile.name}",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (canDelete) {
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.testTag("delete_profile_${profile.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "Delete ${profile.name}",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileEditorDialog(
    initial: ConnectionProfile?,
    onDismiss: () -> Unit,
    onSave: (ConnectionProfile) -> Unit
) {
    var name by remember { mutableStateOf(initial?.name ?: "Termux PRoot Ubuntu") }
    var host by remember { mutableStateOf(initial?.host ?: "127.0.0.1") }
    var portText by remember { mutableStateOf((initial?.port ?: 8787).toString()) }
    var distro by remember { mutableStateOf(initial?.distroName ?: "ubuntu") }
    var workspace by remember { mutableStateOf(initial?.workspacePath ?: "/root/workspace") }
    var agyCmd by remember { mutableStateOf(initial?.agyCommand ?: "agy") }
    var token by remember {
        mutableStateOf(initial?.authToken ?: BridgeScriptGenerator.generateSecureToken())
    }
    var useHttps by remember { mutableStateOf(initial?.useHttps ?: false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (initial == null) "New Bridge Profile" else "Edit Bridge Profile",
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Profile Name") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("profile_name_input")
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = { Text("Host / IP") },
                        singleLine = true,
                        modifier = Modifier
                            .weight(2f)
                            .testTag("profile_host_input")
                    )
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                        label = { Text("Port") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("profile_port_input")
                    )
                }
                OutlinedTextField(
                    value = distro,
                    onValueChange = { distro = it },
                    label = { Text("proot-distro Name") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("profile_distro_input")
                )
                OutlinedTextField(
                    value = workspace,
                    onValueChange = { workspace = it },
                    label = { Text("Ubuntu Workspace Path") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("profile_workspace_input")
                )
                OutlinedTextField(
                    value = agyCmd,
                    onValueChange = { agyCmd = it },
                    label = { Text("Antigravity CLI Binary") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("profile_agy_input")
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("Bearer Auth Token") },
                    singleLine = true,
                    trailingIcon = {
                        IconButton(onClick = { token = BridgeScriptGenerator.generateSecureToken() }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Generate token")
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("profile_token_input")
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Use HTTPS (for tunneled/remote hosts)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Switch(
                        checked = useHttps,
                        onCheckedChange = { useHttps = it },
                        modifier = Modifier.testTag("profile_https_switch")
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val parsedPort = portText.toIntOrNull()?.coerceIn(1, 65535) ?: 8787
                    onSave(
                        ConnectionProfile(
                            id = initial?.id ?: 0L,
                            name = name.trim().ifBlank { "PRoot Ubuntu" },
                            host = host.trim().ifBlank { "127.0.0.1" },
                            port = parsedPort,
                            useHttps = useHttps,
                            authToken = token.trim(),
                            distroName = distro.trim().ifBlank { "ubuntu" },
                            workspacePath = workspace.trim().ifBlank { "/root/workspace" },
                            agyCommand = agyCmd.trim().ifBlank { "agy" },
                            isActive = initial?.isActive ?: true,
                            lastConnectedAt = initial?.lastConnectedAt
                        )
                    )
                },
                modifier = Modifier.testTag("save_profile_button")
            ) {
                Text("Save Profile")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
