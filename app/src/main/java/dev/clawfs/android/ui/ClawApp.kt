package dev.clawfs.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.clawfs.android.data.ConnectionPhase
import dev.clawfs.android.ui.theme.AmberStatus
import dev.clawfs.android.ui.theme.EmeraldStatus
import dev.clawfs.android.ui.theme.RoseError

private enum class ClawTab(val label: String, val icon: ImageVector) {
    CHAT("Chat", Icons.AutoMirrored.Filled.Chat),
    JOBS("Jobs", Icons.Default.Schedule),
    MEMORY("Memory", Icons.Default.Memory),
    DAEMON("Daemon", Icons.Default.Dns)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClawApp(viewModel: ClawViewModel = viewModel()) {
    val state by viewModel.uiState.collectAsState()
    var selectedTab by rememberSaveable { mutableStateOf(ClawTab.CHAT) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(state.snackbarMessage) {
        val msg = state.snackbarMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.consumeSnackbar()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    ),
                    title = {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "ClawFS",
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                StatusPill(phase = state.phase, brainStatus = state.brainStatus)
                            }
                            Text(
                                text = state.resolvedEndpoint?.let { ep ->
                                    val slot = state.reqId?.let { " · req/$it" } ?: ""
                                    "styx://$ep$slot"
                                } ?: "${state.config.registryHost}:${state.config.registryPort}",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    actions = {
                        IconButton(onClick = { viewModel.connect() }) {
                            Icon(
                                imageVector = Icons.Default.CloudSync,
                                contentDescription = "Reconnect via registry"
                            )
                        }
                    }
                )
                if (state.phase == ConnectionPhase.CONNECTED && state.meter.raw.isNotEmpty()) {
                    TelemetryStrip(state)
                }
            }
        },
        bottomBar = {
            NavigationBar {
                ClawTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = {
                            selectedTab = tab
                            if (tab == ClawTab.JOBS) viewModel.refreshJobs()
                            if (tab == ClawTab.DAEMON) viewModel.refreshCtl()
                        },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) }
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                ClawTab.CHAT -> ChatScreen(
                    state = state,
                    onSend = viewModel::sendInput,
                    onToggleStream = viewModel::setShowLiveStream,
                    onToggleVoiceMode = viewModel::toggleVoiceMode,
                    onClearFeed = viewModel::clearFeed,
                    onReconnect = viewModel::connect
                )

                ClawTab.JOBS -> JobsScreen(
                    state = state,
                    onRefresh = viewModel::refreshJobs,
                    onCreateJob = viewModel::createJob,
                    onUpdateJob = viewModel::updateJob,
                    onSendCommand = viewModel::sendJobCommand
                )

                ClawTab.MEMORY -> MemoryScreen(
                    state = state,
                    onSearch = viewModel::searchMemory
                )

                ClawTab.DAEMON -> DaemonScreen(
                    state = state,
                    onRefreshCtl = { viewModel.refreshCtl(false) },
                    onResetContext = viewModel::resetContext,
                    onSwitchModel = viewModel::switchModel,
                    onTrimContext = viewModel::trimContext,
                    onRefreshRegistry = viewModel::refreshRegistry,
                    onSaveConfig = viewModel::updateConfig,
                    onConnectDirect = { dialAddr ->
                        viewModel.updateConfig(
                            state.config.copy(directAddress = dialAddr),
                            reconnectNow = true
                        )
                    },
                    onDisconnect = viewModel::disconnect
                )
            }
        }
    }
}

@Composable
private fun StatusPill(phase: ConnectionPhase, brainStatus: String) {
    val dotColor = when {
        phase == ConnectionPhase.ERROR || brainStatus.startsWith("Error", ignoreCase = true) -> RoseError
        phase == ConnectionPhase.DISCONNECTED -> MaterialTheme.colorScheme.onSurfaceVariant
        phase == ConnectionPhase.DISCOVERING || phase == ConnectionPhase.CONNECTING -> AmberStatus
        brainStatus.equals("Idle", ignoreCase = true) -> EmeraldStatus
        else -> AmberStatus
    }

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = dotColor.copy(alpha = 0.16f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = brainStatus.take(24),
                style = MaterialTheme.typography.labelSmall,
                color = dotColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TelemetryStrip(state: ClawUiState) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Text(
            text = state.meter.raw,
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (state.meter.maxContext > 0) {
            Spacer(modifier = Modifier.height(3.dp))
            LinearProgressIndicator(
                progress = { (state.meter.ctxPercent / 100f).coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
            )
        }
    }
}
