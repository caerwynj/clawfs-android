package dev.clawfs.android.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.clawfs.android.data.ClawCtl
import dev.clawfs.android.data.ClawFsClient
import dev.clawfs.android.data.ClawJob
import dev.clawfs.android.data.ClawMeter
import dev.clawfs.android.data.ConnectionConfig
import dev.clawfs.android.data.ConnectionPhase
import dev.clawfs.android.data.FeedItem
import dev.clawfs.android.data.FeedItemKind
import dev.clawfs.android.data.HostPort
import dev.clawfs.android.data.InfernoRegistry
import dev.clawfs.android.data.MemoryMatch
import dev.clawfs.android.data.RegistryService
import dev.clawfs.android.data.SettingsStore
import dev.clawfs.android.data.StreamLineParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

data class ClawUiState(
    val config: ConnectionConfig = ConnectionConfig(),
    val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val statusDetail: String = "Not connected",
    val resolvedEndpoint: HostPort? = null,
    val dialAddress: String? = null,
    val reqId: String? = null,
    val brainStatus: String = "Disconnected",
    val meter: ClawMeter = ClawMeter(),
    val ctl: ClawCtl = ClawCtl(),
    val voiceMode: Boolean = false,
    val showLiveStream: Boolean = true,
    val isSending: Boolean = false,
    val streamItems: List<FeedItem> = emptyList(),
    val privateItems: List<FeedItem> = emptyList(),
    val jobs: List<ClawJob> = emptyList(),
    val isLoadingJobs: Boolean = false,
    val memoryQuery: String = "",
    val memoryMatches: List<MemoryMatch> = emptyList(),
    val memoryRawNote: String = "",
    val isSearchingMemory: Boolean = false,
    val registryServices: List<RegistryService> = emptyList(),
    val isLoadingRegistry: Boolean = false,
    val snackbarMessage: String? = null
)

class ClawViewModel(application: Application) : AndroidViewModel(application) {
    private val settingsStore = SettingsStore(application)
    private val itemIdGen = AtomicLong(1L)

    private val _uiState = MutableStateFlow(ClawUiState(config = settingsStore.load()))
    val uiState: StateFlow<ClawUiState> = _uiState.asStateFlow()

    @Volatile
    private var client: ClawFsClient? = null
    private var connectJob: Job? = null
    private var streamJob: Job? = null
    private var pollJob: Job? = null

    init {
        if (_uiState.value.config.autoConnect) {
            connect()
        }
    }

    fun updateConfig(newConfig: ConnectionConfig, reconnectNow: Boolean = true) {
        settingsStore.save(newConfig)
        _uiState.update { it.copy(config = newConfig) }
        if (reconnectNow) {
            connect()
        }
    }

    fun connect() {
        connectJob?.cancel()
        teardownConnection(resetPhase = false)

        val cfg = _uiState.value.config
        connectJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val targetEndpoint: HostPort
                val targetDialAddr: String

                if (cfg.directAddress.isNotBlank()) {
                    val parsed = InfernoRegistry.parseDialAddress(cfg.directAddress, cfg.registryHost)
                        ?: throw IllegalArgumentException("Invalid address: ${cfg.directAddress}")
                    targetEndpoint = parsed
                    targetDialAddr = cfg.directAddress.trim()
                } else {
                    _uiState.update {
                        it.copy(
                            phase = ConnectionPhase.DISCOVERING,
                            statusDetail = "Querying registry ${cfg.registryHost}:${cfg.registryPort}...",
                            brainStatus = "Discovering..."
                        )
                    }
                    val (clawService, allServices) = InfernoRegistry.discoverClawFs(
                        registryHost = cfg.registryHost,
                        registryPort = cfg.registryPort,
                        uname = cfg.username
                    )
                    targetEndpoint = clawService.resolvedEndpoint!!
                    targetDialAddr = clawService.dialAddress
                    _uiState.update { it.copy(registryServices = allServices) }
                }

                _uiState.update {
                    it.copy(
                        phase = ConnectionPhase.CONNECTING,
                        resolvedEndpoint = targetEndpoint,
                        dialAddress = targetDialAddr,
                        statusDetail = "Connecting to $targetEndpoint...",
                        brainStatus = "Connecting..."
                    )
                }

                val clawClient = ClawFsClient.connectDirect(
                    host = targetEndpoint.host,
                    port = targetEndpoint.port,
                    uname = cfg.username,
                    dialAddress = targetDialAddr
                )
                client = clawClient

                val reqId = clawClient.cloneRequestSlot()
                val ctl = runCatching { clawClient.readCtl() }.getOrDefault(ClawCtl())
                val status = runCatching { clawClient.readStatus() }.getOrDefault(ctl.status)
                val meter = runCatching { clawClient.readMeter() }.getOrDefault(ClawMeter())
                val jobs = runCatching { clawClient.listJobs() }.getOrDefault(emptyList())

                _uiState.update { state ->
                    val notice = FeedItem(
                        id = itemIdGen.getAndIncrement(),
                        kind = FeedItemKind.META,
                        sourceTag = "clawfs",
                        text = "Connected to $targetDialAddr ($targetEndpoint) · slot req/$reqId",
                        isLocalSlot = true
                    )
                    state.copy(
                        phase = ConnectionPhase.CONNECTED,
                        statusDetail = "Connected ($targetEndpoint · req/$reqId)",
                        resolvedEndpoint = targetEndpoint,
                        dialAddress = targetDialAddr,
                        reqId = reqId,
                        brainStatus = status,
                        meter = meter,
                        ctl = ctl,
                        jobs = jobs,
                        voiceMode = false,
                        streamItems = (state.streamItems + notice).takeLast(MAX_FEED_ITEMS),
                        privateItems = (state.privateItems + notice).takeLast(MAX_FEED_ITEMS)
                    )
                }

                startStreamReader(clawClient, reqId)
                startStatusPoller(clawClient)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                teardownConnection(resetPhase = false)
                val msg = t.message ?: t.javaClass.simpleName
                _uiState.update { state ->
                    val errItem = FeedItem(
                        id = itemIdGen.getAndIncrement(),
                        kind = FeedItemKind.ERROR,
                        sourceTag = "connect",
                        text = msg,
                        isLocalSlot = true
                    )
                    state.copy(
                        phase = ConnectionPhase.ERROR,
                        statusDetail = msg,
                        brainStatus = "Disconnected",
                        streamItems = (state.streamItems + errItem).takeLast(MAX_FEED_ITEMS),
                        privateItems = (state.privateItems + errItem).takeLast(MAX_FEED_ITEMS)
                    )
                }
            }
        }
    }

    fun disconnect() {
        connectJob?.cancel()
        teardownConnection(resetPhase = true)
    }

    private fun teardownConnection(resetPhase: Boolean) {
        streamJob?.cancel()
        streamJob = null
        pollJob?.cancel()
        pollJob = null
        val old = client
        client = null
        runCatching { old?.close() }
        if (resetPhase) {
            _uiState.update {
                it.copy(
                    phase = ConnectionPhase.DISCONNECTED,
                    statusDetail = "Disconnected",
                    brainStatus = "Disconnected",
                    reqId = null,
                    isSending = false
                )
            }
        }
    }

    private fun startStreamReader(clawClient: ClawFsClient, localReqId: String) {
        streamJob?.cancel()
        streamJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                clawClient.streamLines().collect { line ->
                    _uiState.update { state ->
                        val updated = StreamLineParser.appendLine(
                            currentItems = state.streamItems,
                            line = line,
                            localReqId = localReqId,
                            nextId = { itemIdGen.getAndIncrement() }
                        ).takeLast(MAX_FEED_ITEMS)
                        val latestMeter = if (line.contains("[turn=")) {
                            ClawMeter.parse(line)
                        } else {
                            state.meter
                        }
                        state.copy(streamItems = updated, meter = latestMeter)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (client === clawClient) {
                    _uiState.update { state ->
                        state.copy(
                            phase = ConnectionPhase.ERROR,
                            statusDetail = "Stream closed: ${t.message}",
                            brainStatus = "Disconnected"
                        )
                    }
                }
            }
        }
    }

    private fun startStatusPoller(clawClient: ClawFsClient) {
        pollJob?.cancel()
        pollJob = viewModelScope.launch(Dispatchers.IO) {
            var ticks = 0
            while (isActive && client === clawClient && clawClient.isConnected) {
                delay(1500)
                ticks++
                val status = runCatching { clawClient.readStatus() }.getOrNull()
                val meter = runCatching { clawClient.readMeter() }.getOrNull()
                val ctl = if (ticks % 4 == 0) runCatching { clawClient.readCtl() }.getOrNull() else null
                if (status != null || meter != null || ctl != null) {
                    _uiState.update { state ->
                        state.copy(
                            brainStatus = status ?: state.brainStatus,
                            meter = meter ?: state.meter,
                            ctl = ctl ?: state.ctl
                        )
                    }
                }
            }
        }
    }

    fun setShowLiveStream(show: Boolean) {
        _uiState.update { it.copy(showLiveStream = show) }
    }

    fun clearFeed() {
        _uiState.update { it.copy(streamItems = emptyList(), privateItems = emptyList()) }
    }

    fun toggleVoiceMode() {
        val clawClient = client ?: return
        val reqId = _uiState.value.reqId ?: return
        val target = !_uiState.value.voiceMode
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                clawClient.setRequestMode(reqId, target)
            }.onSuccess {
                _uiState.update {
                    it.copy(
                        voiceMode = target,
                        snackbarMessage = if (target) "Voice mode enabled (concise spoken replies)" else "Text mode enabled"
                    )
                }
            }.onFailure { err ->
                showMessage("Failed to set mode: ${err.message}")
            }
        }
    }

    fun sendInput(rawInput: String) {
        val input = rawInput.trim()
        if (input.isEmpty()) return

        if (input.startsWith("/")) {
            handleSlashCommand(input)
            return
        }

        val clawClient = client
        val reqId = _uiState.value.reqId
        if (clawClient == null || reqId == null) {
            showMessage("Not connected to clawfs")
            return
        }
        if (_uiState.value.isSending) {
            showMessage("Still waiting for previous reply...")
            return
        }

        val promptItem = FeedItem(
            id = itemIdGen.getAndIncrement(),
            kind = FeedItemKind.USER_PROMPT,
            sourceTag = "req/$reqId",
            text = input,
            isLocalSlot = true
        )

        _uiState.update {
            it.copy(
                isSending = true,
                brainStatus = "Thinking",
                privateItems = (it.privateItems + promptItem).takeLast(MAX_FEED_ITEMS)
            )
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val reply = clawClient.ask(reqId, input).trim()
                val replyItem = FeedItem(
                    id = itemIdGen.getAndIncrement(),
                    kind = FeedItemKind.ASSISTANT_REPLY,
                    sourceTag = "req/$reqId",
                    text = reply.ifEmpty { "(empty reply)" },
                    isLocalSlot = true
                )
                val status = runCatching { clawClient.readStatus() }.getOrDefault("Idle")
                val meter = runCatching { clawClient.readMeter() }.getOrDefault(_uiState.value.meter)
                val ctl = runCatching { clawClient.readCtl() }.getOrDefault(_uiState.value.ctl)
                _uiState.update {
                    it.copy(
                        isSending = false,
                        brainStatus = status,
                        meter = meter,
                        ctl = ctl,
                        privateItems = (it.privateItems + replyItem).takeLast(MAX_FEED_ITEMS)
                    )
                }
            } catch (ce: CancellationException) {
                _uiState.update { it.copy(isSending = false) }
                throw ce
            } catch (t: Throwable) {
                val errItem = FeedItem(
                    id = itemIdGen.getAndIncrement(),
                    kind = FeedItemKind.ERROR,
                    sourceTag = "req/$reqId",
                    text = t.message ?: "Request failed",
                    isLocalSlot = true
                )
                _uiState.update {
                    it.copy(
                        isSending = false,
                        privateItems = (it.privateItems + errItem).takeLast(MAX_FEED_ITEMS),
                        snackbarMessage = "Error: ${t.message}"
                    )
                }
            }
        }
    }

    private fun handleSlashCommand(line: String) {
        val parts = line.substring(1).trim().split(Regex("\\s+"), limit = 2)
        val cmd = parts[0].lowercase()
        val arg = parts.getOrElse(1) { "" }.trim()
        when (cmd) {
            "clear" -> clearFeed()
            "reconnect" -> connect()
            "reset" -> resetContext()
            "model" -> if (arg.isNotEmpty()) switchModel(arg) else showMessage("Usage: /model <model_id>")
            "trim" -> if (arg.isNotEmpty()) trimContext(arg) else showMessage("Usage: /trim keep <k> or /trim <n>")
            "memory" -> if (arg.isNotEmpty()) searchMemory(arg) else showMessage("Usage: /memory <fts5 query>")
            "status" -> refreshCtl(appendToFeed = true)
            "jobs" -> refreshJobs()
            else -> showMessage("Unknown command /$cmd. Try /status /reset /model /trim /memory /clear /reconnect")
        }
    }

    fun refreshCtl(appendToFeed: Boolean = false) {
        val clawClient = client ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val ctl = clawClient.readCtl()
                val meter = clawClient.readMeter()
                ctl to meter
            }.onSuccess { (ctl, meter) ->
                _uiState.update { state ->
                    val extra = if (appendToFeed) {
                        listOf(
                            FeedItem(
                                id = itemIdGen.getAndIncrement(),
                                kind = FeedItemKind.META,
                                sourceTag = "ctl",
                                text = ctl.raw.trim(),
                                isLocalSlot = true
                            )
                        )
                    } else {
                        emptyList()
                    }
                    state.copy(
                        ctl = ctl,
                        brainStatus = ctl.status,
                        meter = meter,
                        streamItems = (state.streamItems + extra).takeLast(MAX_FEED_ITEMS),
                        privateItems = (state.privateItems + extra).takeLast(MAX_FEED_ITEMS)
                    )
                }
            }.onFailure { err ->
                showMessage("Failed to read /ctl: ${err.message}")
            }
        }
    }

    fun resetContext() {
        val clawClient = client ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                clawClient.resetContext()
                delay(250)
                clawClient.readCtl() to clawClient.readMeter()
            }.onSuccess { (ctl, meter) ->
                _uiState.update {
                    it.copy(
                        ctl = ctl,
                        meter = meter,
                        brainStatus = ctl.status,
                        snackbarMessage = "Claw conversation context reset"
                    )
                }
            }.onFailure { err ->
                showMessage("Reset failed: ${err.message}")
            }
        }
    }

    fun switchModel(modelId: String) {
        val clawClient = client ?: return
        if (modelId.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                clawClient.switchModel(modelId)
                delay(250)
                clawClient.readCtl()
            }.onSuccess { ctl ->
                _uiState.update {
                    it.copy(ctl = ctl, snackbarMessage = "Model switched to ${modelId.trim()}")
                }
            }.onFailure { err ->
                showMessage("Model switch failed: ${err.message}")
            }
        }
    }

    fun trimContext(trimArg: String) {
        val clawClient = client ?: return
        if (trimArg.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                clawClient.trimContext(trimArg)
                delay(200)
                clawClient.readCtl() to clawClient.readMeter()
            }.onSuccess { (ctl, meter) ->
                _uiState.update {
                    it.copy(
                        ctl = ctl,
                        meter = meter,
                        snackbarMessage = "Trimmed context ($trimArg)"
                    )
                }
            }.onFailure { err ->
                showMessage("Trim failed: ${err.message}")
            }
        }
    }

    fun refreshJobs() {
        val clawClient = client ?: return
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isLoadingJobs = true) }
            runCatching { clawClient.listJobs() }
                .onSuccess { list ->
                    _uiState.update { it.copy(jobs = list, isLoadingJobs = false) }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(isLoadingJobs = false, snackbarMessage = "Failed to load jobs: ${err.message}")
                    }
                }
        }
    }

    fun createJob(name: String, prompt: String, intervalSec: Int, oneshot: Boolean, enabled: Boolean) {
        val clawClient = client ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val id = clawClient.createJob(name, prompt, intervalSec, oneshot, enabled)
                id to clawClient.listJobs()
            }.onSuccess { (id, list) ->
                _uiState.update {
                    it.copy(jobs = list, snackbarMessage = "Created job #$id ($name)")
                }
            }.onFailure { err ->
                showMessage("Create job failed: ${err.message}")
            }
        }
    }

    fun updateJob(jobId: String, name: String, prompt: String, intervalSec: Int, oneshot: Boolean, enabled: Boolean) {
        val clawClient = client ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                clawClient.updateJob(jobId, name, prompt, intervalSec, oneshot, enabled)
                clawClient.listJobs()
            }.onSuccess { list ->
                _uiState.update {
                    it.copy(jobs = list, snackbarMessage = "Updated job #$jobId")
                }
            }.onFailure { err ->
                showMessage("Update job failed: ${err.message}")
            }
        }
    }

    fun sendJobCommand(jobId: String, cmd: String) {
        val clawClient = client ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                clawClient.sendJobCommand(jobId, cmd)
                clawClient.listJobs()
            }.onSuccess { list ->
                _uiState.update {
                    it.copy(jobs = list, snackbarMessage = "Job #$jobId: $cmd")
                }
            }.onFailure { err ->
                showMessage("Job #$jobId $cmd failed: ${err.message}")
            }
        }
    }

    fun searchMemory(query: String) {
        val clawClient = client
        _uiState.update { it.copy(memoryQuery = query) }
        if (clawClient == null) {
            showMessage("Not connected to clawfs")
            return
        }
        if (query.isBlank()) {
            _uiState.update { it.copy(memoryMatches = emptyList(), memoryRawNote = "") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isSearchingMemory = true) }
            runCatching { clawClient.searchMemory(query) }
                .onSuccess { (matches, raw) ->
                    val note = if (matches.isEmpty() && raw.isNotBlank()) raw.trim() else ""
                    _uiState.update {
                        it.copy(
                            memoryMatches = matches,
                            memoryRawNote = note,
                            isSearchingMemory = false
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isSearchingMemory = false,
                            snackbarMessage = "Memory search failed: ${err.message}"
                        )
                    }
                }
        }
    }

    fun refreshRegistry() {
        val cfg = _uiState.value.config
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isLoadingRegistry = true) }
            runCatching {
                InfernoRegistry.listServices(
                    registryHost = cfg.registryHost,
                    registryPort = cfg.registryPort,
                    uname = cfg.username
                )
            }.onSuccess { services ->
                _uiState.update {
                    it.copy(registryServices = services, isLoadingRegistry = false)
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isLoadingRegistry = false,
                        snackbarMessage = "Registry query failed: ${err.message}"
                    )
                }
            }
        }
    }

    fun consumeSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    private fun showMessage(msg: String) {
        _uiState.update { it.copy(snackbarMessage = msg) }
    }

    override fun onCleared() {
        super.onCleared()
        teardownConnection(resetPhase = false)
    }

    companion object {
        private const val MAX_FEED_ITEMS = 500
    }
}
