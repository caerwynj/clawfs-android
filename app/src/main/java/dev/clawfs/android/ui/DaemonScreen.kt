package dev.clawfs.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.clawfs.android.data.ConnectionConfig
import dev.clawfs.android.data.ConnectionPhase
import dev.clawfs.android.data.RegistryService
import dev.clawfs.android.ui.theme.RoseError
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DaemonScreen(
    state: ClawUiState,
    onRefreshCtl: () -> Unit,
    onResetContext: () -> Unit,
    onSwitchModel: (String) -> Unit,
    onTrimContext: (String) -> Unit,
    onRefreshRegistry: () -> Unit,
    onSaveConfig: (ConnectionConfig, Boolean) -> Unit,
    onConnectDirect: (String) -> Unit,
    onDisconnect: () -> Unit
) {
    var modelInput by remember(state.ctl.model) { mutableStateOf(state.ctl.model) }
    var trimInput by remember { mutableStateOf("keep 10") }
    var confirmReset by remember { mutableStateOf(false) }

    var regHost by remember(state.config.registryHost) { mutableStateOf(state.config.registryHost) }
    var regPort by remember(state.config.registryPort) { mutableStateOf(state.config.registryPort.toString()) }
    var directAddr by remember(state.config.directAddress) { mutableStateOf(state.config.directAddress) }
    var username by remember(state.config.username) { mutableStateOf(state.config.username) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Connection Settings Card
        item(key = "connection-card") {
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Connection & Discovery",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Queries Inferno registry (/index) for 'resource claw', or connects directly if an override is set.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = regHost,
                            onValueChange = { regHost = it },
                            label = { Text("Registry Host") },
                            singleLine = true,
                            modifier = Modifier.weight(2f)
                        )
                        OutlinedTextField(
                            value = regPort,
                            onValueChange = { regPort = it.filter { c -> c.isDigit() } },
                            label = { Text("Port") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = directAddr,
                        onValueChange = { directAddr = it },
                        label = { Text("Direct clawfs override (optional, e.g. tcp!192.168.0.201!6673)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Styx uname") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val portInt = regPort.toIntOrNull()?.coerceIn(1, 65535) ?: 6675
                                onSaveConfig(
                                    state.config.copy(
                                        registryHost = regHost.trim().ifEmpty { "192.168.0.201" },
                                        registryPort = portInt,
                                        directAddress = directAddr.trim(),
                                        username = username.trim().ifEmpty { "android" }
                                    ),
                                    true
                                )
                            }
                        ) {
                            Text("Save & Connect")
                        }
                        if (state.phase == ConnectionPhase.CONNECTED) {
                            OutlinedButton(onClick = onDisconnect) {
                                Text("Disconnect")
                            }
                        }
                    }
                }
            }
        }

        // 2. Daemon /ctl Card
        item(key = "daemon-ctl-card") {
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "ClawFS Daemon (/ctl)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        IconButton(
                            onClick = onRefreshCtl,
                            enabled = state.phase == ConnectionPhase.CONNECTED
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh /ctl")
                        }
                    }

                    if (state.phase != ConnectionPhase.CONNECTED) {
                        Text(
                            text = "Not connected to clawfs.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        val ctl = state.ctl
                        KeyValueLine("Endpoint", state.dialAddress ?: state.resolvedEndpoint?.toString() ?: "-")
                        KeyValueLine("Slot", state.reqId?.let { "/req/$it" } ?: "-")
                        KeyValueLine("Status", state.brainStatus)
                        KeyValueLine("Model", ctl.model.ifEmpty { "-" })
                        KeyValueLine("LLM Conn", "/n/llm/${ctl.llmConn}")
                        KeyValueLine("Database", ctl.dbPath.ifEmpty { "-" })
                        KeyValueLine("Session / Turns", "#${ctl.session} · ${ctl.turns} turns")
                        KeyValueLine(
                            "Context",
                            "${ctl.ctx} / ${ctl.maxContext} (${ctl.contextPercent}%)"
                        )
                        LinearProgressIndicator(
                            progress = { ctl.contextPercent / 100f },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                        )
                        KeyValueLine(
                            "Est. Cost / Jobs",
                            String.format(Locale.US, "$%.5f · %d active jobs", ctl.cost, ctl.jobs)
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = modelInput,
                                onValueChange = { modelInput = it },
                                label = { Text("Switch model") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedButton(
                                onClick = { onSwitchModel(modelInput) },
                                enabled = modelInput.isNotBlank()
                            ) {
                                Text("Set")
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = trimInput,
                                onValueChange = { trimInput = it },
                                label = { Text("Trim context (e.g. keep 10)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedButton(
                                onClick = { onTrimContext(trimInput) },
                                enabled = trimInput.isNotBlank()
                            ) {
                                Text("Trim")
                            }
                        }

                        OutlinedButton(
                            onClick = { confirmReset = true },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = RoseError)
                        ) {
                            Icon(Icons.Default.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Reset Live Context")
                        }
                    }
                }
            }
        }

        // 3. Inferno Registry Services Header
        item(key = "registry-header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "Inferno Registry (/index)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "${state.config.registryHost}:${state.config.registryPort} · ${state.registryServices.size} services",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onRefreshRegistry,
                    enabled = !state.isLoadingRegistry
                ) {
                    if (state.isLoadingRegistry) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh registry")
                    }
                }
            }
        }

        if (state.registryServices.isEmpty()) {
            item(key = "registry-empty") {
                Text(
                    text = "Tap refresh to query ${state.config.registryHost}:${state.config.registryPort}/index.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
        } else {
            items(state.registryServices, key = { it.dialAddress + it.resource }) { svc ->
                RegistryServiceCard(
                    service = svc,
                    onConnectIfClaw = if (svc.resource == "claw") {
                        { onConnectDirect(svc.dialAddress) }
                    } else {
                        null
                    }
                )
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Reset Claw context?") },
            text = { Text("Writes 'reset' to /ctl, clearing live llmfs conversation turns and re-applying system prompt.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmReset = false
                        onResetContext()
                    }
                ) {
                    Text("Reset", color = RoseError)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun KeyValueLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RegistryServiceCard(
    service: RegistryService,
    onConnectIfClaw: (() -> Unit)?
) {
    val isClaw = service.resource == "claw"
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isClaw) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
            }
        )
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = service.dialAddress,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = if (isClaw) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                )
                if (onConnectIfClaw != null) {
                    TextButton(
                        onClick = onConnectIfClaw,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text("Connect")
                    }
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                for ((k, v) in service.attributes) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surface
                    ) {
                        Text(
                            text = "$k=$v",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }
        }
    }
}
