package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.agent.rememberAgentSession
import com.example.ui.GravityViewModel
import com.example.ui.screens.AgentScreen
import com.example.ui.screens.ConnectScreen
import com.example.ui.screens.FilesScreen
import com.example.ui.screens.ShellScreen
import com.example.ui.theme.GravityLinkTheme

private enum class GravityDestination(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    CONNECT("connect", "Connect", Icons.Rounded.Hub, Icons.Outlined.Hub),
    AGENT("agent", "Agent", Icons.Rounded.AutoAwesome, Icons.Outlined.AutoAwesome),
    FILES("files", "Files", Icons.Rounded.Folder, Icons.Outlined.Folder),
    SHELL("shell", "Shell", Icons.Rounded.Terminal, Icons.Outlined.Terminal)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            GravityLinkTheme(darkTheme = true) {
                GravityLinkApp()
            }
        }
    }
}

@Composable
fun GravityLinkApp(
    viewModel: GravityViewModel = viewModel()
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: GravityDestination.CONNECT.route

    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val activeProfile by viewModel.activeProfile.collectAsStateWithLifecycle()
    val bridgeSessionToken by viewModel.bridgeSessionToken.collectAsStateWithLifecycle()
    val connectionStatus by viewModel.connectionStatus.collectAsStateWithLifecycle()
    val cronStatus by viewModel.cronStatus.collectAsStateWithLifecycle()
    val cronLogs by viewModel.cronLogs.collectAsStateWithLifecycle()
    val isCronBusy by viewModel.isCronBusy.collectAsStateWithLifecycle()
    val agentSession = rememberAgentSession(viewModel)
    val currentCwd by viewModel.currentCwd.collectAsStateWithLifecycle()
    val agentMessages by viewModel.agentMessages.collectAsStateWithLifecycle()
    val selectedMode by viewModel.selectedAgentMode.collectAsStateWithLifecycle()
    val continueAgentThread by viewModel.continueAgentThread.collectAsStateWithLifecycle()
    val agentExtraArgs by viewModel.agentExtraArgs.collectAsStateWithLifecycle()
    val agentDraftPrompt by viewModel.agentDraftPrompt.collectAsStateWithLifecycle()
    val isAgentRunning by viewModel.isAgentRunning.collectAsStateWithLifecycle()
    val fileTree by viewModel.fileTree.collectAsStateWithLifecycle()
    val codeEditor by viewModel.codeEditor.collectAsStateWithLifecycle()
    val terminalLogs by viewModel.terminalLogs.collectAsStateWithLifecycle()
    val isShellRunning by viewModel.isShellRunning.collectAsStateWithLifecycle()
    val snippets by viewModel.snippets.collectAsStateWithLifecycle()
    val snackbarMessage by viewModel.snackbarMessage.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(snackbarMessage) {
        val msg = snackbarMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.consumeSnackbar()
        }
    }

    fun navigateTo(destination: GravityDestination) {
        navController.navigate(destination.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useNavigationRail && !codeEditor.isOpen) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 0.dp
                    ) {
                        GravityDestination.entries.forEach { dest ->
                            val selected = currentRoute == dest.route
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateTo(dest) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = dest.label
                                    )
                                },
                                label = { Text(dest.label) },
                                modifier = Modifier.testTag("nav_${dest.route}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavigationRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        GravityDestination.entries.forEach { dest ->
                            val selected = currentRoute == dest.route
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTo(dest) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = dest.label
                                    )
                                },
                                label = { Text(dest.label) },
                                modifier = Modifier.testTag("rail_${dest.route}")
                            )
                        }
                    }
                }

                NavHost(
                    navController = navController,
                    startDestination = GravityDestination.CONNECT.route,
                    modifier = Modifier.weight(1f)
                ) {
                    composable(GravityDestination.CONNECT.route) {
                        ConnectScreen(
                            profiles = profiles,
                            activeProfile = activeProfile,
                            bridgeSessionToken = bridgeSessionToken,
                            connectionStatus = connectionStatus,
                            onBridgeSessionTokenChange = viewModel::setBridgeSessionToken,
                            onProbeConnection = viewModel::probeConnection,
                            onRevokeBridgeSession = { viewModel.revokeBridgeSession("user_revoked") },
                            onResetBridgeBreaker = viewModel::resetBridgeCircuitBreaker,
                            onSelectProfile = viewModel::selectProfile,
                            onSaveProfile = { viewModel.saveProfile(it, setAsActive = true) },
                            onDeleteProfile = viewModel::deleteProfile,
                            onShowMessage = viewModel::showMessage,
                            onOpenAgentTab = { navigateTo(GravityDestination.AGENT) },
                            cronStatus = cronStatus,
                            cronLogs = cronLogs,
                            isCronBusy = isCronBusy,
                            onArmCron = { viewModel.armCron(1200) },
                            onRevokeAllCron = { viewModel.revokeAllCron("operator_one_tap_revoke") },
                            onToggleCronJob = viewModel::toggleCronJob,
                            onToggleCronEmergency = viewModel::toggleCronJobEmergency,
                            onRunCronJob = viewModel::runCronJobNow,
                            onRefreshCron = viewModel::refreshCron,
                            agentGatewayPanel = {
                                agentSession.Panel(onShowMessage = viewModel::showMessage)
                            }
                        )
                    }

                    composable(GravityDestination.AGENT.route) {
                        AgentScreen(
                            connectionStatus = connectionStatus,
                            currentCwd = currentCwd,
                            messages = agentMessages,
                            selectedMode = selectedMode,
                            continueThread = continueAgentThread,
                            extraArgs = agentExtraArgs,
                            draftPrompt = agentDraftPrompt,
                            isRunning = isAgentRunning,
                            onDraftChange = viewModel::setAgentDraftPrompt,
                            onModeChange = viewModel::setAgentMode,
                            onContinueThreadChange = viewModel::setContinueAgentThread,
                            onExtraArgsChange = viewModel::setAgentExtraArgs,
                            onSendPrompt = viewModel::sendAgentPrompt,
                            onStopRun = viewModel::stopAgentRun,
                            onClearHistory = viewModel::clearAgentHistory,
                            onGoToConnect = { navigateTo(GravityDestination.CONNECT) },
                            onShowMessage = viewModel::showMessage
                        )
                    }

                    composable(GravityDestination.FILES.route) {
                        FilesScreen(
                            connectionStatus = connectionStatus,
                            treeState = fileTree,
                            editorState = codeEditor,
                            onLoadTree = viewModel::loadWorkspaceTree,
                            onToggleDirectory = viewModel::toggleDirectoryExpanded,
                            onRefreshDirectoryNode = viewModel::refreshDirectoryNode,
                            onExpandAll = viewModel::expandAllLoaded,
                            onCollapseAll = viewModel::collapseAll,
                            onSearchChange = viewModel::setTreeSearchQuery,
                            onToggleHidden = viewModel::toggleShowHiddenFiles,
                            onToggleSourceOnly = viewModel::toggleSourceCodeOnly,
                            onTogglePinFile = viewModel::togglePinFileForAgent,
                            onClearPinnedFiles = viewModel::clearPinnedFiles,
                            onSendPinnedToAgent = {
                                if (viewModel.prepareAskAgentWithPinnedFiles()) {
                                    navigateTo(GravityDestination.AGENT)
                                }
                            },
                            onOpenEntry = viewModel::openFile,
                            onCreateEntry = viewModel::createFileOrFolder,
                            onDeleteEntry = viewModel::deleteEntry,
                            onEditorContentChange = viewModel::updateEditorContent,
                            onSaveFile = viewModel::saveOpenFile,
                            onCloseEditor = viewModel::closeEditor,
                            onAskAgentAboutFile = { path ->
                                viewModel.prepareAskAgentAboutFile(path)
                                navigateTo(GravityDestination.AGENT)
                            },
                            onGoToConnect = { navigateTo(GravityDestination.CONNECT) }
                        )
                    }

                    composable(GravityDestination.SHELL.route) {
                        ShellScreen(
                            connectionStatus = connectionStatus,
                            distroName = activeProfile?.distroName ?: "ubuntu",
                            currentCwd = currentCwd,
                            logs = terminalLogs,
                            snippets = snippets,
                            isRunning = isShellRunning,
                            onRunCommand = viewModel::runShellCommand,
                            onStopRun = viewModel::stopShellRun,
                            onClearLogs = viewModel::clearShellLogs,
                            onAddSnippet = viewModel::addSnippet,
                            onDeleteSnippet = viewModel::deleteSnippet,
                            onGoToConnect = { navigateTo(GravityDestination.CONNECT) },
                            onShowMessage = viewModel::showMessage
                        )
                    }
                }
            }
        }
    }
}
