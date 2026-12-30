package dev.clawfs.android.data

data class ConnectionConfig(
    val registryHost: String = InfernoRegistry.DEFAULT_HOST,
    val registryPort: Int = InfernoRegistry.DEFAULT_PORT,
    val directAddress: String = "",
    val username: String = "android",
    val autoConnect: Boolean = true
)

enum class ConnectionPhase {
    DISCONNECTED,
    DISCOVERING,
    CONNECTING,
    CONNECTED,
    ERROR
}

data class ClawCtl(
    val status: String = "Idle",
    val model: String = "",
    val llmConn: String = "",
    val dbPath: String = "",
    val session: Int = 0,
    val turns: Int = 0,
    val ctx: Int = 0,
    val maxContext: Int = 0,
    val cost: Double = 0.0,
    val jobs: Int = 0,
    val raw: String = ""
) {
    val contextPercent: Int
        get() = if (maxContext > 0) ((ctx * 100L) / maxContext).toInt().coerceIn(0, 100) else 0

    companion object {
        fun parse(text: String): ClawCtl {
            val kv = mutableMapOf<String, String>()
            for (line in text.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val sp = trimmed.indexOf(' ')
                if (sp > 0) {
                    kv[trimmed.substring(0, sp)] = trimmed.substring(sp + 1).trim()
                }
            }
            return ClawCtl(
                status = kv["status"] ?: "Idle",
                model = kv["model"] ?: "",
                llmConn = kv["llmconn"] ?: "",
                dbPath = kv["db"] ?: "",
                session = kv["session"]?.toIntOrNull() ?: 0,
                turns = kv["turns"]?.toIntOrNull() ?: 0,
                ctx = kv["ctx"]?.toIntOrNull() ?: 0,
                maxContext = kv["max_context"]?.toIntOrNull() ?: 0,
                cost = kv["cost"]?.toDoubleOrNull() ?: 0.0,
                jobs = kv["jobs"]?.toIntOrNull() ?: 0,
                raw = text
            )
        }
    }
}

data class ClawMeter(
    val raw: String = "",
    val turns: Int = 0,
    val ctxTokens: Int = 0,
    val maxContext: Int = 0,
    val ctxPercent: Int = 0,
    val inTokens: Int = 0,
    val outTokens: Int = 0,
    val cost: Double = 0.0,
    val elapsedSec: Double = 0.0
) {
    companion object {
        private val REGEX = Regex(
            """\[turn=(\d+)\s+ctx=~(\d+)/(\d+)\s+\((\d+)%\)\s+tok=~(\d+)in\+(\d+)out\s+cost=~\$([0-9.]+)\s+elapsed=([0-9.]+)s\]"""
        )

        fun parse(text: String): ClawMeter {
            val trimmed = text.trim()
            val m = REGEX.find(trimmed) ?: return ClawMeter(raw = trimmed)
            return ClawMeter(
                raw = trimmed,
                turns = m.groupValues[1].toIntOrNull() ?: 0,
                ctxTokens = m.groupValues[2].toIntOrNull() ?: 0,
                maxContext = m.groupValues[3].toIntOrNull() ?: 0,
                ctxPercent = m.groupValues[4].toIntOrNull() ?: 0,
                inTokens = m.groupValues[5].toIntOrNull() ?: 0,
                outTokens = m.groupValues[6].toIntOrNull() ?: 0,
                cost = m.groupValues[7].toDoubleOrNull() ?: 0.0,
                elapsedSec = m.groupValues[8].toDoubleOrNull() ?: 0.0
            )
        }
    }
}

data class ClawJob(
    val id: String,
    val name: String,
    val intervalSec: Int,
    val oneshot: Boolean,
    val enabled: Boolean,
    val runs: Int,
    val nextInSec: Int,
    val status: String,
    val prompt: String = "",
    val output: String = ""
) {
    companion object {
        fun parse(id: String, ctlText: String, prompt: String, output: String, statusText: String?): ClawJob {
            val kv = mutableMapOf<String, String>()
            for (line in ctlText.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val sp = trimmed.indexOf(' ')
                if (sp > 0) {
                    kv[trimmed.substring(0, sp)] = trimmed.substring(sp + 1).trim()
                }
            }
            return ClawJob(
                id = kv["id"] ?: id,
                name = kv["name"] ?: "job$id",
                intervalSec = kv["interval"]?.toIntOrNull() ?: 0,
                oneshot = kv["oneshot"] == "1",
                enabled = kv["enabled"] == "1",
                runs = kv["runs"]?.toIntOrNull() ?: 0,
                nextInSec = kv["next_in"]?.toIntOrNull() ?: 0,
                status = statusText?.trim()?.takeIf { it.isNotEmpty() } ?: kv["status"] ?: "Idle",
                prompt = prompt.trim(),
                output = output.trim()
            )
        }
    }
}

data class MemoryMatch(
    val rowId: Int,
    val role: String,
    val snippet: String
) {
    companion object {
        fun parseLines(text: String): List<MemoryMatch> {
            val matches = mutableListOf<MemoryMatch>()
            for (line in text.lineSequence()) {
                if (line.isBlank()) continue
                val parts = line.split('\t', limit = 3)
                if (parts.size == 3) {
                    val rid = parts[0].trim().toIntOrNull() ?: continue
                    matches.add(MemoryMatch(rid, parts[1].trim(), parts[2]))
                }
            }
            return matches
        }
    }
}

enum class FeedItemKind {
    USER_PROMPT,
    ASSISTANT_REPLY,
    SHELL_TOOL,
    JOB_PROMPT,
    JOB_REPLY,
    METER,
    META,
    ERROR
}

data class FeedItem(
    val id: Long,
    val kind: FeedItemKind,
    val sourceTag: String,
    val text: String,
    val isLocalSlot: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)
