package dev.clawfs.android.data

/**
 * Stateful parser for `/stream` lines emitted by `clawfs(4)`.
 *
 * Recognizes:
 * - `[req/N] > prompt` / `[job/J] > prompt`
 * - `[req/N][shell] cmd` / `[job/J][shell] cmd`
 * - `[req/N] < reply` / `[job/J] < reply`
 * - `[req/N] ERROR: msg`
 * - `[req/N] [turn=...]`
 * - `[clawfs] ...`
 *
 * Continuation lines (for multi-line prompts or assistant replies) are cleanly merged
 * onto the preceding [FeedItem] instead of splitting replies into fragmented rows.
 */
object StreamLineParser {
    private val SHELL_RE = Regex("""^\[((?:req|job)/\d+)]\[shell]\s*(.*)$""")
    private val PROMPT_RE = Regex("""^\[((?:req|job)/\d+)]\s*>\s?(.*)$""")
    private val REPLY_RE = Regex("""^\[((?:req|job)/\d+)]\s*<\s?(.*)$""")
    private val ERROR_RE = Regex("""^\[((?:req|job)/\d+)]\s*ERROR:\s*(.*)$""")
    private val METER_RE = Regex("""^\[((?:req|job)/\d+)]\s*(\[turn=.*])$""")
    private val META_RE = Regex("""^\[clawfs]\s*(.*)$""")

    /**
     * Applies a single line from `/stream` to [currentItems] and returns the updated list.
     */
    fun appendLine(
        currentItems: List<FeedItem>,
        line: String,
        localReqId: String?,
        nextId: () -> Long
    ): List<FeedItem> {
        val localTag = localReqId?.let { "req/$it" }

        SHELL_RE.matchEntire(line)?.let { m ->
            val tag = m.groupValues[1]
            return currentItems + FeedItem(
                id = nextId(),
                kind = FeedItemKind.SHELL_TOOL,
                sourceTag = tag,
                text = m.groupValues[2],
                isLocalSlot = tag == localTag
            )
        }

        PROMPT_RE.matchEntire(line)?.let { m ->
            val tag = m.groupValues[1]
            val isJob = tag.startsWith("job/")
            return currentItems + FeedItem(
                id = nextId(),
                kind = if (isJob) FeedItemKind.JOB_PROMPT else FeedItemKind.USER_PROMPT,
                sourceTag = tag,
                text = m.groupValues[2],
                isLocalSlot = tag == localTag
            )
        }

        REPLY_RE.matchEntire(line)?.let { m ->
            val tag = m.groupValues[1]
            val isJob = tag.startsWith("job/")
            return currentItems + FeedItem(
                id = nextId(),
                kind = if (isJob) FeedItemKind.JOB_REPLY else FeedItemKind.ASSISTANT_REPLY,
                sourceTag = tag,
                text = m.groupValues[2],
                isLocalSlot = tag == localTag
            )
        }

        ERROR_RE.matchEntire(line)?.let { m ->
            val tag = m.groupValues[1]
            return currentItems + FeedItem(
                id = nextId(),
                kind = FeedItemKind.ERROR,
                sourceTag = tag,
                text = m.groupValues[2],
                isLocalSlot = tag == localTag
            )
        }

        METER_RE.matchEntire(line)?.let { m ->
            val tag = m.groupValues[1]
            return currentItems + FeedItem(
                id = nextId(),
                kind = FeedItemKind.METER,
                sourceTag = tag,
                text = m.groupValues[2],
                isLocalSlot = tag == localTag
            )
        }

        META_RE.matchEntire(line)?.let { m ->
            return currentItems + FeedItem(
                id = nextId(),
                kind = FeedItemKind.META,
                sourceTag = "clawfs",
                text = m.groupValues[1],
                isLocalSlot = true
            )
        }

        // Continuation line for multi-line reply / prompt / error
        val last = currentItems.lastOrNull()
        if (last != null && last.kind in setOf(
                FeedItemKind.ASSISTANT_REPLY,
                FeedItemKind.JOB_REPLY,
                FeedItemKind.USER_PROMPT,
                FeedItemKind.JOB_PROMPT,
                FeedItemKind.ERROR
            )
        ) {
            val merged = last.copy(text = last.text + "\n" + line)
            return currentItems.dropLast(1) + merged
        }

        if (line.isBlank()) return currentItems
        return currentItems + FeedItem(
            id = nextId(),
            kind = FeedItemKind.META,
            sourceTag = "stream",
            text = line,
            isLocalSlot = false
        )
    }
}
