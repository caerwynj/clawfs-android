package dev.clawfs.android.styx

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tag-multiplexed asynchronous 9P2000 / Inferno Styx client over TCP.
 *
 * Supports concurrent blocking reads (e.g., `/stream` and `/req/<N>/reply`) alongside
 * short-lived reads/writes (`/status`, `/meter`, `/ctl`, `/memory`, `/jobs/...`) on a
 * single TCP socket, with clean `Tflush` cancellation and fid lifecycle management.
 */
class StyxClient private constructor(
    val host: String,
    val port: Int,
    private val socket: Socket,
    private val input: DataInputStream,
    private val output: OutputStream
) : Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<Rmsg>>()
    private val nextTag = AtomicInteger(1)
    private val nextFid = AtomicInteger(1) // fid 0 is reserved for root
    private val closed = AtomicBoolean(false)

    @Volatile
    var msize: Int = StyxConstants.DEFAULT_MSIZE
        private set

    private val rootFid: Int = 0
    private var readerJob: Job? = null

    val isConnected: Boolean
        get() = !closed.get() && !socket.isClosed && socket.isConnected

    private fun startReader() {
        readerJob = scope.launch {
            try {
                while (isActive && !closed.get()) {
                    val rmsg = StyxCodec.readRmsg(input)
                    val waiter = pending.remove(rmsg.tag)
                    waiter?.complete(rmsg)
                }
            } catch (t: Throwable) {
                if (!closed.get()) {
                    failAllPending(StyxDisconnectedException("Connection lost: ${t.message}", t))
                    closeInternal()
                }
            }
        }
    }

    private fun allocateTag(): Int {
        repeat(65534) {
            val candidate = (nextTag.getAndIncrement() and 0x7FFFFFFF) % 65534 + 1
            if (candidate != StyxConstants.NOTAG && !pending.containsKey(candidate)) {
                return candidate
            }
        }
        throw StyxException("No free 9P tags available")
    }

    private fun allocateFid(): Int {
        while (true) {
            val f = nextFid.getAndIncrement()
            if (f != 0 && f != StyxConstants.NOFID) return f
        }
    }

    private suspend fun rpc(flushOnCancel: Boolean = false, build: (tag: Int) -> Tmsg): Rmsg {
        if (closed.get()) throw StyxDisconnectedException()
        val tag = allocateTag()
        val deferred = CompletableDeferred<Rmsg>()
        pending[tag] = deferred
        try {
            val frame = StyxCodec.encode(build(tag))
            writeMutex.withLock {
                if (closed.get()) throw StyxDisconnectedException()
                output.write(frame)
                output.flush()
            }
            val reply = deferred.await()
            if (reply is Rmsg.Error) {
                throw StyxRemoteError(reply.ename)
            }
            return reply
        } catch (ce: CancellationException) {
            if (flushOnCancel && !closed.get()) {
                withContext(NonCancellable) {
                    runCatching { sendFlush(tag) }
                }
            }
            pending.remove(tag)
            throw ce
        } catch (t: Throwable) {
            pending.remove(tag)
            throw t
        }
    }

    private suspend fun sendFlush(oldTag: Int) {
        if (closed.get()) return
        val flushTag = allocateTag()
        val deferred = CompletableDeferred<Rmsg>()
        pending[flushTag] = deferred
        try {
            val frame = StyxCodec.encode(Tmsg.Flush(flushTag, oldTag))
            writeMutex.withLock {
                if (closed.get()) return
                output.write(frame)
                output.flush()
            }
            deferred.await()
        } finally {
            pending.remove(flushTag)
        }
    }

    private suspend fun handshake(uname: String, aname: String) {
        val verDeferred = CompletableDeferred<Rmsg>()
        pending[StyxConstants.NOTAG] = verDeferred
        try {
            val verFrame = StyxCodec.encode(
                Tmsg.Version(StyxConstants.NOTAG, StyxConstants.DEFAULT_MSIZE, StyxConstants.VERSION_9P2000)
            )
            writeMutex.withLock {
                output.write(verFrame)
                output.flush()
            }
            val verReply = verDeferred.await()
            if (verReply is Rmsg.Error) throw StyxRemoteError(verReply.ename)
            if (verReply !is Rmsg.Version) throw StyxException("Expected Rversion, got $verReply")
            if (!verReply.version.startsWith("9P2000")) {
                throw StyxException("Unsupported 9P version negotiated: ${verReply.version}")
            }
            msize = verReply.msize.coerceAtLeast(128)
        } finally {
            pending.remove(StyxConstants.NOTAG)
        }

        val attReply = rpc { tag ->
            Tmsg.Attach(tag, rootFid, StyxConstants.NOFID, uname, aname)
        }
        if (attReply !is Rmsg.Attach) {
            throw StyxException("Expected Rattach, got $attReply")
        }
    }

    /**
     * Walks from the root fid to [path] and returns a newly allocated fid.
     * Caller MUST call [clunk] on the returned fid.
     */
    suspend fun walk(path: String): Int = withContext(Dispatchers.IO) {
        val elements = path.split('/').filter { it.isNotEmpty() && it != "." }
        val newFid = allocateFid()

        if (elements.isEmpty()) {
            val reply = rpc { tag -> Tmsg.Walk(tag, rootFid, newFid, emptyList()) }
            if (reply !is Rmsg.Walk) throw StyxException("Expected Rwalk, got $reply")
            return@withContext newFid
        }

        var currentFid = rootFid
        var allocated = false
        var idx = 0
        try {
            while (idx < elements.size) {
                val end = minOf(idx + StyxConstants.MAXWELEM, elements.size)
                val chunk = elements.subList(idx, end)
                val reply = rpc { tag -> Tmsg.Walk(tag, currentFid, newFid, chunk) }
                if (reply !is Rmsg.Walk) throw StyxException("Expected Rwalk, got $reply")
                if (reply.qids.size < chunk.size) {
                    throw StyxRemoteError("file not found: $path")
                }
                currentFid = newFid
                allocated = true
                idx = end
            }
            newFid
        } catch (t: Throwable) {
            if (allocated) {
                withContext(NonCancellable) { runCatching { clunk(newFid) } }
            }
            throw t
        }
    }

    suspend fun open(fid: Int, mode: Byte): Rmsg.Open = withContext(Dispatchers.IO) {
        val reply = rpc { tag -> Tmsg.Open(tag, fid, mode) }
        if (reply !is Rmsg.Open) throw StyxException("Expected Ropen, got $reply")
        reply
    }

    suspend fun readChunk(
        fid: Int,
        offset: Long,
        count: Int,
        flushOnCancel: Boolean = false
    ): ByteArray = withContext(Dispatchers.IO) {
        val maxRead = (msize - StyxConstants.IOHDRSZ).coerceAtLeast(1)
        val capped = count.coerceIn(1, maxRead)
        val reply = rpc(
            build = { tag -> Tmsg.Read(tag, fid, offset, capped) },
            flushOnCancel = flushOnCancel
        )
        if (reply !is Rmsg.Read) throw StyxException("Expected Rread, got $reply")
        reply.data
    }

    suspend fun writeChunk(fid: Int, offset: Long, data: ByteArray): Int = withContext(Dispatchers.IO) {
        val reply = rpc { tag -> Tmsg.Write(tag, fid, offset, data) }
        if (reply !is Rmsg.Write) throw StyxException("Expected Rwrite, got $reply")
        reply.count
    }

    suspend fun clunk(fid: Int) = withContext(Dispatchers.IO) {
        if (closed.get()) return@withContext
        rpc { tag -> Tmsg.Clunk(tag, fid) }
    }

    suspend fun stat(path: String): Stat = withContext(Dispatchers.IO) {
        val fid = walk(path)
        try {
            val reply = rpc { tag -> Tmsg.StatMsg(tag, fid) }
            if (reply !is Rmsg.StatMsg) throw StyxException("Expected Rstat, got $reply")
            reply.stat
        } finally {
            withContext(NonCancellable) { runCatching { clunk(fid) } }
        }
    }

    private fun effectiveIoUnit(openReply: Rmsg.Open): Int {
        val fallback = (msize - StyxConstants.IOHDRSZ).coerceAtLeast(1)
        return if (openReply.iounit > 0) minOf(openReply.iounit, fallback) else fallback
    }

    /**
     * Opens [path] for reading, reads all bytes until EOF (0-byte read), and clunks the fid.
     * Supports blocking files like `/req/<N>/reply` cleanly via `flushOnCancel = true`.
     */
    suspend fun readFileBytes(path: String, flushOnCancel: Boolean = true): ByteArray =
        withContext(Dispatchers.IO) {
            val fid = walk(path)
            try {
                val ropen = open(fid, StyxConstants.OREAD)
                val ioUnit = effectiveIoUnit(ropen)
                val out = ByteArrayOutputStream()
                var offset = 0L
                while (true) {
                    val chunk = readChunk(fid, offset, ioUnit, flushOnCancel = flushOnCancel)
                    if (chunk.isEmpty()) break
                    out.write(chunk)
                    offset += chunk.size
                }
                out.toByteArray()
            } finally {
                withContext(NonCancellable) { runCatching { clunk(fid) } }
            }
        }

    suspend fun readFileText(path: String, flushOnCancel: Boolean = true): String =
        readFileBytes(path, flushOnCancel).toString(Charsets.UTF_8)

    /**
     * Opens [path] for writing, writes all bytes starting at offset 0, and clunks the fid.
     * Note: in clawfs(4), clunking `/req/<N>/prompt` or `/ask` is what submits the turn!
     */
    suspend fun writeFileBytes(path: String, data: ByteArray) = withContext(Dispatchers.IO) {
        val fid = walk(path)
        try {
            val ropen = open(fid, StyxConstants.OWRITE)
            val ioUnit = effectiveIoUnit(ropen)
            var offset = 0
            while (offset < data.size) {
                val len = minOf(ioUnit, data.size - offset)
                val slice = data.copyOfRange(offset, offset + len)
                val written = writeChunk(fid, offset.toLong(), slice)
                if (written <= 0) {
                    throw StyxException("Short write on $path (wrote $written bytes)")
                }
                offset += written
            }
            if (data.isEmpty()) {
                writeChunk(fid, 0L, ByteArray(0))
            }
        } finally {
            withContext(NonCancellable) { runCatching { clunk(fid) } }
        }
    }

    suspend fun writeFileText(path: String, text: String) =
        writeFileBytes(path, text.toByteArray(Charsets.UTF_8))

    /**
     * Lists directory entries at [path] by reading and decoding concatenated 9P2000 Stat structures.
     */
    suspend fun listDir(path: String): List<Stat> = withContext(Dispatchers.IO) {
        val raw = readFileBytes(path, flushOnCancel = true)
        StyxCodec.decodeDirEntries(raw)
    }

    /**
     * Streams chunks from a blocking read-only file such as `/stream`.
     * Keeps the fid open across sequential reads (clawfs tracks stream offset per fid)
     * and flushes + clunks cleanly when the collecting coroutine is cancelled.
     */
    fun streamFile(path: String): Flow<ByteArray> = flow {
        val fid = walk(path)
        try {
            val ropen = open(fid, StyxConstants.OREAD)
            val ioUnit = effectiveIoUnit(ropen).coerceAtMost(4096)
            while (true) {
                val chunk = readChunk(fid, 0L, ioUnit, flushOnCancel = true)
                if (chunk.isEmpty()) break
                emit(chunk)
            }
        } finally {
            withContext(NonCancellable) { runCatching { clunk(fid) } }
        }
    }.flowOn(Dispatchers.IO)

    private fun failAllPending(error: Throwable) {
        val keys = pending.keys.toList()
        for (tag in keys) {
            pending.remove(tag)?.completeExceptionally(error)
        }
    }

    private fun closeInternal() {
        if (closed.compareAndSet(false, true)) {
            failAllPending(StyxDisconnectedException())
            runCatching { socket.close() }
            scope.cancel()
        }
    }

    override fun close() {
        closeInternal()
    }

    companion object {
        suspend fun connect(
            host: String,
            port: Int,
            uname: String = "android",
            aname: String = "",
            connectTimeoutMs: Int = 8000
        ): StyxClient = withContext(Dispatchers.IO) {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val output = socket.getOutputStream()
                val client = StyxClient(host, port, socket, input, output)
                client.startReader()
                client.handshake(uname, aname)
                client
            } catch (t: Throwable) {
                runCatching { socket.close() }
                if (t is StyxException) throw t
                throw StyxException("Failed to connect to $host:$port — ${t.message}", t)
            }
        }
    }
}
