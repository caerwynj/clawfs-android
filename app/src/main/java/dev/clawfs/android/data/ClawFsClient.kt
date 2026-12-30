package dev.clawfs.android.data

import dev.clawfs.android.styx.StyxClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.Closeable

/**
 * High-level client for `clawfs(4)` over Styx/9P2000.
 *
 * Maps the clawfs synthetic filesystem hierarchy:
 * - `/ctl`, `/status`, `/meter`, `/stream`, `/memory`, `/clone`
 * - `/req/<N>/{ctl, prompt, reply}`
 * - `/jobs/clone`, `/jobs/<J>/{ctl, prompt, output, status}`
 */
class ClawFsClient(
    private val styx: StyxClient,
    val endpoint: HostPort,
    val dialAddress: String
) : Closeable {

    private val memoryMutex = Mutex()

    val isConnected: Boolean get() = styx.isConnected

    /**
     * Allocates a private request slot `/req/<N>` by reading `/clone`.
     */
    suspend fun cloneRequestSlot(): String = styx.readFileText("/clone").trim()

    /**
     * Sets request mode (`"voice"` or `"text"`) on `/req/<reqId>/ctl`.
     */
    suspend fun setRequestMode(reqId: String, voiceMode: Boolean) {
        val mode = if (voiceMode) "voice" else "text"
        styx.writeFileText("/req/$reqId/ctl", "mode $mode")
    }

    suspend fun resetRequestSlot(reqId: String) {
        styx.writeFileText("/req/$reqId/ctl", "reset")
    }

    /**
     * Submits [prompt] on `/req/<reqId>/prompt` (closing the writer fid enqueues it on the
     * clawfs worker) and blocks reading `/req/<reqId>/reply` until the assistant responds.
     */
    suspend fun ask(reqId: String, prompt: String): String {
        styx.writeFileText("/req/$reqId/prompt", prompt)
        return styx.readFileText("/req/$reqId/reply", flushOnCancel = true)
    }

    suspend fun readStatus(): String = styx.readFileText("/status").trim()

    suspend fun readMeter(): ClawMeter = ClawMeter.parse(styx.readFileText("/meter"))

    suspend fun readCtl(): ClawCtl = ClawCtl.parse(styx.readFileText("/ctl"))

    suspend fun resetContext() {
        styx.writeFileText("/ctl", "reset")
    }

    suspend fun switchModel(modelId: String) {
        styx.writeFileText("/ctl", "model ${modelId.trim()}")
    }

    suspend fun trimContext(command: String) {
        val trimmed = command.trim()
        val payload = if (trimmed.startsWith("trim")) trimmed else "trim $trimmed"
        styx.writeFileText("/ctl", payload)
    }

    /**
     * Writes an FTS5 query to `/memory` and reads back up to 20 ranked matches.
     * Serialized with [memoryMutex] because `/memory` stores a single server-side query buffer.
     */
    suspend fun searchMemory(query: String): Pair<List<MemoryMatch>, String> = memoryMutex.withLock {
        val q = query.trim()
        if (q.isEmpty()) return emptyList<MemoryMatch>() to ""
        styx.writeFileText("/memory", q)
        val raw = styx.readFileText("/memory")
        MemoryMatch.parseLines(raw) to raw
    }

    /**
     * Lists all active scheduled jobs under `/jobs/`.
     */
    suspend fun listJobs(): List<ClawJob> {
        val entries = styx.listDir("/jobs")
        val ids = entries
            .map { it.name }
            .filter { it != "clone" && it.all { ch -> ch.isDigit() } }
            .sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }

        val jobs = mutableListOf<ClawJob>()
        for (id in ids) {
            runCatching {
                val ctl = styx.readFileText("/jobs/$id/ctl")
                val prompt = styx.readFileText("/jobs/$id/prompt")
                val output = styx.readFileText("/jobs/$id/output")
                val status = styx.readFileText("/jobs/$id/status")
                jobs.add(ClawJob.parse(id, ctl, prompt, output, status))
            }
        }
        return jobs
    }

    suspend fun createJob(
        name: String,
        prompt: String,
        intervalSec: Int,
        oneshot: Boolean,
        enabled: Boolean
    ): String {
        val jobId = styx.readFileText("/jobs/clone").trim()
        styx.writeFileText("/jobs/$jobId/prompt", prompt)
        val cmds = buildString {
            if (name.isNotBlank()) appendLine("name ${name.trim().replace(Regex("\\s+"), "_")}")
            if (intervalSec > 0) {
                if (oneshot) {
                    appendLine("once $intervalSec")
                } else {
                    appendLine("every $intervalSec")
                    appendLine(if (enabled) "enable" else "disable")
                }
            } else if (!enabled) {
                appendLine("disable")
            }
        }
        if (cmds.isNotEmpty()) {
            styx.writeFileText("/jobs/$jobId/ctl", cmds)
        }
        return jobId
    }

    suspend fun updateJob(
        jobId: String,
        name: String,
        prompt: String,
        intervalSec: Int,
        oneshot: Boolean,
        enabled: Boolean
    ) {
        styx.writeFileText("/jobs/$jobId/prompt", prompt)
        val cmds = buildString {
            if (name.isNotBlank()) appendLine("name ${name.trim().replace(Regex("\\s+"), "_")}")
            if (intervalSec > 0) {
                if (oneshot) {
                    appendLine("once $intervalSec")
                    if (!enabled) appendLine("disable")
                } else {
                    appendLine("every $intervalSec")
                    appendLine(if (enabled) "enable" else "disable")
                }
            } else {
                appendLine(if (enabled) "enable" else "disable")
            }
        }
        if (cmds.isNotEmpty()) {
            styx.writeFileText("/jobs/$jobId/ctl", cmds)
        }
    }

    suspend fun sendJobCommand(jobId: String, command: String) {
        styx.writeFileText("/jobs/$jobId/ctl", command)
    }

    /**
     * Streams newline-delimited lines from `/stream`, safely reassembling partial lines
     * and multi-byte UTF-8 characters split across 9P read chunks.
     */
    fun streamLines(): Flow<String> = flow {
        val lineBuffer = ByteArrayOutputStream()
        styx.streamFile("/stream").collect { chunk ->
            for (b in chunk) {
                if (b == '\n'.code.toByte()) {
                    val line = lineBuffer.toByteArray().toString(Charsets.UTF_8).trimEnd('\r')
                    lineBuffer.reset()
                    emit(line)
                } else {
                    lineBuffer.write(b.toInt() and 0xFF)
                }
            }
        }
        if (lineBuffer.size() > 0) {
            emit(lineBuffer.toByteArray().toString(Charsets.UTF_8).trimEnd('\r'))
        }
    }

    override fun close() {
        styx.close()
    }

    companion object {
        suspend fun connectDirect(
            host: String,
            port: Int,
            uname: String = "android",
            dialAddress: String = "tcp!$host!$port",
            connectTimeoutMs: Int = 8000
        ): ClawFsClient {
            val styx = StyxClient.connect(
                host = host,
                port = port,
                uname = uname,
                aname = "",
                connectTimeoutMs = connectTimeoutMs
            )
            return ClawFsClient(styx, HostPort(host, port), dialAddress)
        }
    }
}
