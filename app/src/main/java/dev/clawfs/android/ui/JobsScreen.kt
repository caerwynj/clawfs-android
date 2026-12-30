package dev.clawfs.android.ui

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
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
import androidx.compose.runtime.LaunchedEffect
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
import dev.clawfs.android.data.ClawJob
import dev.clawfs.android.data.ConnectionPhase
import dev.clawfs.android.ui.theme.AmberStatus
import dev.clawfs.android.ui.theme.EmeraldStatus
import dev.clawfs.android.ui.theme.RoseError
import dev.clawfs.android.ui.theme.VioletJob

@Composable
fun JobsScreen(
    state: ClawUiState,
    onRefresh: () -> Unit,
    onCreateJob: (name: String, prompt: String, intervalSec: Int, oneshot: Boolean, enabled: Boolean) -> Unit,
    onUpdateJob: (id: String, name: String, prompt: String, intervalSec: Int, oneshot: Boolean, enabled: Boolean) -> Unit,
    onSendCommand: (id: String, cmd: String) -> Unit
) {
    var showCreateDialog by remember { mutableStateOf(false) }
    var editingJob by remember { mutableStateOf<ClawJob?>(null) }
    var deletingJob by remember { mutableStateOf<ClawJob?>(null) }

    LaunchedEffect(state.phase) {
        if (state.phase == ConnectionPhase.CONNECTED) {
            onRefresh()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "Scheduled Jobs",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "/jobs/ · ${state.jobs.size} active",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontFamily = FontFamily.Monospace
                    )
                }
                IconButton(
                    onClick = onRefresh,
                    enabled = state.phase == ConnectionPhase.CONNECTED && !state.isLoadingJobs
                ) {
                    if (state.isLoadingJobs) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh jobs")
                    }
                }
            }

            if (state.phase != ConnectionPhase.CONNECTED) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "Connect to clawfs to inspect and manage scheduled jobs.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else if (state.jobs.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "No scheduled jobs",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Tap + to allocate a slot via /jobs/clone",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 88.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(state.jobs, key = { it.id }) { job ->
                        JobCard(
                            job = job,
                            onToggleEnabled = { enable ->
                                onSendCommand(job.id, if (enable) "enable" else "disable")
                            },
                            onRunNow = { onSendCommand(job.id, "run") },
                            onEdit = { editingJob = job },
                            onDelete = { deletingJob = job }
                        )
                    }
                }
            }
        }

        if (state.phase == ConnectionPhase.CONNECTED) {
            FloatingActionButton(
                onClick = { showCreateDialog = true },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp),
                containerColor = MaterialTheme.colorScheme.primary
            ) {
                Icon(Icons.Default.Add, contentDescription = "New job")
            }
        }
    }

    if (showCreateDialog) {
        JobEditorDialog(
            title = "New Scheduled Job",
            initialJob = null,
            onDismiss = { showCreateDialog = false },
            onSave = { name, prompt, intervalSec, oneshot, enabled ->
                showCreateDialog = false
                onCreateJob(name, prompt, intervalSec, oneshot, enabled)
            }
        )
    }

    editingJob?.let { job ->
        JobEditorDialog(
            title = "Edit Job #${job.id}",
            initialJob = job,
            onDismiss = { editingJob = null },
            onSave = { name, prompt, intervalSec, oneshot, enabled ->
                editingJob = null
                onUpdateJob(job.id, name, prompt, intervalSec, oneshot, enabled)
            }
        )
    }

    deletingJob?.let { job ->
        AlertDialog(
            onDismissRequest = { deletingJob = null },
            title = { Text("Delete job '${job.name}'?") },
            text = { Text("Removes /jobs/${job.id} from clawfs memory and SQLite persistence.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deletingJob = null
                        onSendCommand(job.id, "remove")
                    }
                ) {
                    Text("Delete", color = RoseError)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingJob = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun JobCard(
    job: ClawJob,
    onToggleEnabled: (Boolean) -> Unit,
    onRunNow: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var showOutput by remember(job.id) { mutableStateOf(false) }

    val statusColor = when {
        job.status.startsWith("Error", ignoreCase = true) -> RoseError
        job.status.equals("Running", ignoreCase = true) ||
            job.status.equals("Queued", ignoreCase = true) -> AmberStatus
        job.status.equals("Done", ignoreCase = true) -> EmeraldStatus
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = VioletJob.copy(alpha = 0.2f)
                    ) {
                        Text(
                            text = "#${job.id}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = VioletJob,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = job.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Switch(
                    checked = job.enabled,
                    onCheckedChange = onToggleEnabled
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            val scheduleDesc = when {
                job.intervalSec <= 0 -> "manual only"
                job.oneshot -> "once in ${job.intervalSec}s"
                else -> "every ${job.intervalSec}s"
            }
            val nextDesc = if (job.enabled && job.nextInSec > 0) " · next in ${job.nextInSec}s" else ""
            Text(
                text = "$scheduleDesc · runs: ${job.runs}$nextDesc · ${job.status}",
                style = MaterialTheme.typography.labelSmall,
                color = statusColor,
                fontFamily = FontFamily.Monospace
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = job.prompt.ifEmpty { "(no prompt)" },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )

            if (job.output.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                TextButton(
                    onClick = { showOutput = !showOutput },
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Text(if (showOutput) "Hide last output" else "Show last output")
                }
                if (showOutput) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = job.output,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = onRunNow,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Run")
                }
                Spacer(modifier = Modifier.width(6.dp))
                IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = "Edit job")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete job", tint = RoseError)
                }
            }
        }
    }
}

@Composable
private fun JobEditorDialog(
    title: String,
    initialJob: ClawJob?,
    onDismiss: () -> Unit,
    onSave: (name: String, prompt: String, intervalSec: Int, oneshot: Boolean, enabled: Boolean) -> Unit
) {
    var name by remember { mutableStateOf(initialJob?.name ?: "") }
    var prompt by remember { mutableStateOf(initialJob?.prompt ?: "") }
    var intervalText by remember { mutableStateOf((initialJob?.intervalSec ?: 300).toString()) }
    var oneshot by remember { mutableStateOf(initialJob?.oneshot ?: false) }
    var enabled by remember { mutableStateOf(initialJob?.enabled ?: true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Job name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text("Prompt") },
                    minLines = 3,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = intervalText,
                    onValueChange = { intervalText = it.filter { c -> c.isDigit() } },
                    label = { Text("Interval (seconds)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = oneshot, onCheckedChange = { oneshot = it })
                    Text("One-shot (once)")
                    Spacer(modifier = Modifier.width(12.dp))
                    Checkbox(checked = enabled, onCheckedChange = { enabled = it })
                    Text("Enabled")
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val secs = intervalText.toIntOrNull() ?: 0
                    onSave(name.ifBlank { "job" }, prompt, secs, oneshot, enabled)
                },
                enabled = prompt.isNotBlank()
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
