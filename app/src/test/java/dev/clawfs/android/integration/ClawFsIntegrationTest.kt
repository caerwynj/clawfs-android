package dev.clawfs.android.integration

import dev.clawfs.android.data.ClawFsClient
import dev.clawfs.android.data.InfernoRegistry
import dev.clawfs.android.styx.Qid
import dev.clawfs.android.styx.Rmsg
import dev.clawfs.android.styx.Stat
import dev.clawfs.android.styx.StyxCodec
import dev.clawfs.android.styx.StyxConstants
import dev.clawfs.android.styx.Tmsg
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end TCP integration test exercising:
 * 1. Inferno registry discovery over Styx/9P2000 (`/index`)
 * 2. ClawFS connection, `/clone`, concurrent `/stream` tailing + `/req/<N>/prompt` (clunk-submit) + blocking `/req/<N>/reply`
 * 3. `/status`, `/meter`, `/ctl` (read, model, trim, reset)
 * 4. `/memory` FTS5 query + read
 * 5. `/jobs/` directory Stat listing, `/jobs/clone`, create/update/toggle/run/delete
 */
class ClawFsIntegrationTest {

    @Test
    fun fullEndToEndRegistryDiscoveryAndClawFsOperations() = runBlocking {
        MockClawFsServer().use { mockClaw ->
            val indexContent = buildString {
                appendLine("tcp!127.0.0.1!9999 resource camera model c930e proto styx auth none")
                appendLine("tcp!127.0.0.1!${mockClaw.port} resource claw description 'persistent clawfs agent' proto styx auth none persist 1")
            }

            MockRegistryServer(indexContent).use { mockRegistry ->
                // 1. Discover clawfs via Inferno registry over real TCP Styx
                val (clawSvc, allServices) = InfernoRegistry.discoverClawFs(
                    registryHost = "127.0.0.1",
                    registryPort = mockRegistry.port
                )
                assertEquals(2, allServices.size)
                assertEquals("claw", clawSvc.resource)
                assertEquals(mockClaw.port, clawSvc.resolvedEndpoint!!.port)

                // 2. Connect ClawFsClient to the discovered endpoint
                val ep = clawSvc.resolvedEndpoint!!
                ClawFsClient.connectDirect(ep.host, ep.port, dialAddress = clawSvc.dialAddress).use { client ->
                    val reqId = client.cloneRequestSlot()
                    assertEquals("1", reqId)

                    // 3. Start tailing /stream concurrently over the same multiplexed TCP connection
                    val receivedStream = Collections.synchronizedList(mutableListOf<String>())
                    val streamJob = launch {
                        client.streamLines().collect { line ->
                            receivedStream.add(line)
                        }
                    }

                    // Give stream fid a brief moment to open & enter blocking read
                    delay(100)

                    // Toggle voice mode on req/1/ctl
                    client.setRequestMode(reqId, voiceMode = true)
                    assertEquals(true, mockClaw.voiceModes[1])

                    // Submit prompt while stream is actively blocked on the same TCP connection
                    val replyDeferred = async { client.ask(reqId, "check registry") }

                    // Concurrently read /status and /meter while reply is in flight
                    val status = client.readStatus()
                    assertTrue(status.isNotEmpty())
                    val meter = client.readMeter()
                    assertTrue(meter.raw.contains("[turn="))

                    val reply = replyDeferred.await()
                    assertEquals("Found 2 services\nAll healthy.", reply)

                    // Wait briefly for stream events to arrive
                    delay(150)
                    assertTrue(
                        "Expected prompt in stream: $receivedStream",
                        receivedStream.any { it.contains("[req/1] > check registry") }
                    )
                    assertTrue(
                        "Expected shell tool in stream: $receivedStream",
                        receivedStream.any { it.contains("[req/1][shell] cat /mnt/registry/index") }
                    )
                    assertTrue(
                        "Expected reply in stream: $receivedStream",
                        receivedStream.any { it.contains("[req/1] < Found 2 services") }
                    )

                    // 4. Test /memory FTS5 search
                    val (matches, _) = client.searchMemory("registry")
                    assertEquals(1, matches.size)
                    assertEquals(10, matches[0].rowId)
                    assertEquals("assistant", matches[0].role)
                    assertTrue(matches[0].snippet.contains("[registry]"))

                    // 5. Test /jobs CRUD + 9P2000 directory listing
                    val jobId = client.createJob(
                        name = "healthcheck",
                        prompt = "Check nodes",
                        intervalSec = 300,
                        oneshot = false,
                        enabled = true
                    )
                    assertEquals("0", jobId)

                    val jobsAfterCreate = client.listJobs()
                    assertEquals(1, jobsAfterCreate.size)
                    assertEquals("healthcheck", jobsAfterCreate[0].name)
                    assertEquals(300, jobsAfterCreate[0].intervalSec)
                    assertTrue(jobsAfterCreate[0].enabled)
                    assertEquals("Check nodes", jobsAfterCreate[0].prompt)

                    client.sendJobCommand(jobId, "disable")
                    assertFalse(client.listJobs()[0].enabled)

                    client.sendJobCommand(jobId, "run")
                    val jobAfterRun = client.listJobs()[0]
                    assertEquals("Done", jobAfterRun.status)
                    assertEquals("Job ran ok", jobAfterRun.output)

                    client.sendJobCommand(jobId, "remove")
                    assertEquals(0, client.listJobs().size)

                    // 6. Test /ctl model switch, trim, reset
                    client.switchModel("anthropic/claude-sonnet-4")
                    client.trimContext("keep 8")
                    val ctl = client.readCtl()
                    assertEquals("anthropic/claude-sonnet-4", ctl.model)

                    client.resetContext()
                    assertEquals(0, client.readCtl().turns)

                    // 7. Cancel blocked /stream cleanly (exercises Tflush + Tclunk)
                    streamJob.cancelAndJoin()
                }
            }
        }
    }
}

private class MockRegistryServer(private val indexText: String) : Closeable {
    private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.localPort
    private val pool = Executors.newCachedThreadPool()

    init {
        pool.submit {
            while (!serverSocket.isClosed) {
                val sock = runCatching { serverSocket.accept() }.getOrNull() ?: break
                pool.submit { handleClient(sock) }
            }
        }
    }

    private fun handleClient(sock: Socket) {
        sock.use { s ->
            val input = DataInputStream(BufferedInputStream(s.getInputStream()))
            val out = s.getOutputStream()
            val fids = mutableMapOf<Int, String>()
            while (true) {
                val tmsg = runCatching { StyxCodec.readTmsg(input) }.getOrNull() ?: break
                val rmsg: Rmsg = when (tmsg) {
                    is Tmsg.Version -> Rmsg.Version(tmsg.tag, minOf(tmsg.msize, 8216), "9P2000")
                    is Tmsg.Attach -> {
                        fids[tmsg.fid] = "/"
                        Rmsg.Attach(tmsg.tag, Qid(StyxConstants.QTDIR, 0, 1L))
                    }
                    is Tmsg.Walk -> {
                        val base = fids[tmsg.fid] ?: "/"
                        if (tmsg.wnames == listOf("index")) {
                            fids[tmsg.newFid] = "/index"
                            Rmsg.Walk(tmsg.tag, listOf(Qid(StyxConstants.QTFILE, 0, 2L)))
                        } else if (tmsg.wnames.isEmpty()) {
                            fids[tmsg.newFid] = base
                            Rmsg.Walk(tmsg.tag, emptyList())
                        } else {
                            Rmsg.Error(tmsg.tag, "file not found")
                        }
                    }
                    is Tmsg.Open -> Rmsg.Open(tmsg.tag, Qid(StyxConstants.QTFILE, 0, 2L), 8192)
                    is Tmsg.Read -> {
                        val data = indexText.toByteArray(Charsets.UTF_8)
                        val off = tmsg.offset.toInt()
                        val slice = if (off >= data.size) ByteArray(0)
                        else data.copyOfRange(off, minOf(off + tmsg.count, data.size))
                        Rmsg.Read(tmsg.tag, slice)
                    }
                    is Tmsg.Clunk -> {
                        fids.remove(tmsg.fid)
                        Rmsg.Clunk(tmsg.tag)
                    }
                    else -> Rmsg.Error(tmsg.tag, "unsupported")
                }
                out.write(StyxCodec.encodeRmsg(rmsg))
                out.flush()
            }
        }
    }

    override fun close() {
        runCatching { serverSocket.close() }
        pool.shutdownNow()
    }
}

private class MockClawFsServer : Closeable {
    private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.localPort
    private val pool = Executors.newCachedThreadPool()

    private val reqCounter = AtomicInteger(1)
    private val jobCounter = AtomicInteger(0)

    private val reqPrompts = ConcurrentHashMap<Int, String>()
    private val reqReplies = ConcurrentHashMap<Int, String>()
    val voiceModes = ConcurrentHashMap<Int, Boolean>()

    private data class MockJob(
        val id: Int,
        var name: String = "job$id",
        var prompt: String = "",
        var interval: Int = 0,
        var oneshot: Boolean = false,
        var enabled: Boolean = false,
        var runs: Int = 0,
        var status: String = "Idle",
        var output: String = "",
        var deleted: Boolean = false
    )

    private val jobs = ConcurrentHashMap<Int, MockJob>()
    @Volatile private var model = "moonshotai/kimi-k2.6"
    @Volatile private var turns = 4
    @Volatile private var brainStatus = "Idle"
    @Volatile private var memRes = ""

    private val streamLock = Object()
    private val streamBuffer = StringBuilder()

    init {
        pool.submit {
            while (!serverSocket.isClosed) {
                val sock = runCatching { serverSocket.accept() }.getOrNull() ?: break
                pool.submit { handleClient(sock) }
            }
        }
    }

    private fun emitStream(text: String) {
        synchronized(streamLock) {
            streamBuffer.append(text)
            streamLock.notifyAll()
        }
    }

    private fun handleClient(sock: Socket) {
        sock.use { s ->
            val input = DataInputStream(BufferedInputStream(s.getInputStream()))
            val out = s.getOutputStream()
            val outLock = Any()

            fun send(rmsg: Rmsg) {
                val bytes = StyxCodec.encodeRmsg(rmsg)
                synchronized(outLock) {
                    out.write(bytes)
                    out.flush()
                }
            }

            data class FidState(
                val path: String,
                var mode: Byte = 0,
                var opened: Boolean = false,
                var cloneData: ByteArray? = null,
                var streamOff: Int = 0
            )

            val fids = ConcurrentHashMap<Int, FidState>()
            val flushedTags = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())

            while (true) {
                val tmsg = runCatching { StyxCodec.readTmsg(input) }.getOrNull() ?: break
                when (tmsg) {
                    is Tmsg.Version -> send(Rmsg.Version(tmsg.tag, minOf(tmsg.msize, 8216), "9P2000"))
                    is Tmsg.Attach -> {
                        fids[tmsg.fid] = FidState("/")
                        send(Rmsg.Attach(tmsg.tag, Qid(StyxConstants.QTDIR, 0, 1L)))
                    }
                    is Tmsg.Walk -> {
                        val base = fids[tmsg.fid]?.path ?: "/"
                        val newPath = if (tmsg.wnames.isEmpty()) base
                        else (base.trimEnd('/') + "/" + tmsg.wnames.joinToString("/"))
                        fids[tmsg.newFid] = FidState(newPath)
                        val qids = tmsg.wnames.mapIndexed { idx, name ->
                            val isDir = name == "req" || name == "jobs" ||
                                (idx == 1 && (tmsg.wnames[0] == "req" || tmsg.wnames[0] == "jobs") && name != "clone")
                            Qid(if (isDir) StyxConstants.QTDIR else StyxConstants.QTFILE, 0, (idx + 10).toLong())
                        }
                        send(Rmsg.Walk(tmsg.tag, qids))
                    }
                    is Tmsg.Open -> {
                        val fs = fids[tmsg.fid]
                        if (fs == null) {
                            send(Rmsg.Error(tmsg.tag, "bad fid"))
                        } else {
                            fs.mode = tmsg.mode
                            fs.opened = true
                            when (fs.path) {
                                "/clone" -> {
                                    val id = reqCounter.getAndIncrement()
                                    fs.cloneData = id.toString().toByteArray()
                                }
                                "/jobs/clone" -> {
                                    val id = jobCounter.getAndIncrement()
                                    jobs[id] = MockJob(id)
                                    fs.cloneData = id.toString().toByteArray()
                                }
                            }
                            send(Rmsg.Open(tmsg.tag, Qid(StyxConstants.QTFILE, 0, 100L), 4096))
                        }
                    }
                    is Tmsg.Read -> {
                        val fs = fids[tmsg.fid]
                        if (fs == null) {
                            send(Rmsg.Error(tmsg.tag, "bad fid"))
                        } else if (fs.path == "/stream") {
                            pool.submit {
                                val data: ByteArray? = synchronized(streamLock) {
                                    while (fs.streamOff >= streamBuffer.length && !flushedTags.contains(tmsg.tag)) {
                                        runCatching { streamLock.wait(200) }
                                        if (s.isClosed) return@synchronized null
                                    }
                                    if (flushedTags.remove(tmsg.tag)) return@synchronized null
                                    val all = streamBuffer.toString().toByteArray(Charsets.UTF_8)
                                    val end = minOf(fs.streamOff + tmsg.count, all.size)
                                    val chunk = all.copyOfRange(fs.streamOff, end)
                                    fs.streamOff = end
                                    chunk
                                }
                                if (data != null && !s.isClosed) {
                                    runCatching { send(Rmsg.Read(tmsg.tag, data)) }
                                }
                            }
                        } else if (fs.path.matches(Regex("^/req/\\d+/reply$"))) {
                            val reqId = fs.path.split("/")[2].toInt()
                            pool.submit {
                                while (!reqReplies.containsKey(reqId) && !flushedTags.contains(tmsg.tag) && !s.isClosed) {
                                    Thread.sleep(20)
                                }
                                if (flushedTags.remove(tmsg.tag) || s.isClosed) return@submit
                                val bytes = (reqReplies[reqId] ?: "").toByteArray(Charsets.UTF_8)
                                val off = tmsg.offset.toInt()
                                val slice = if (off >= bytes.size) ByteArray(0)
                                else bytes.copyOfRange(off, minOf(off + tmsg.count, bytes.size))
                                runCatching { send(Rmsg.Read(tmsg.tag, slice)) }
                            }
                        } else {
                            val payload: ByteArray = when {
                                fs.cloneData != null -> fs.cloneData!!
                                fs.path == "/status" -> "$brainStatus\n".toByteArray()
                                fs.path == "/meter" ->
                                    "[turn=$turns ctx=~1200/65536 (1%) tok=~1200in+200out cost=~\$0.00120 elapsed=10.5s]\n".toByteArray()
                                fs.path == "/ctl" ->
                                    "status $brainStatus\nmodel $model\nllmconn 0\ndb claw.db\nsession 1\nturns $turns\nctx 1200\nmax_context 65536\ncost 0.00120\njobs ${jobs.values.count { !it.deleted }}\n".toByteArray()
                                fs.path == "/memory" -> memRes.toByteArray()
                                fs.path == "/jobs" -> encodeJobsDir()
                                fs.path.matches(Regex("^/jobs/\\d+/ctl$")) -> {
                                    val j = jobs[fs.path.split("/")[2].toInt()]!!
                                    "id ${j.id}\nname ${j.name}\ninterval ${j.interval}\noneshot ${if (j.oneshot) 1 else 0}\nenabled ${if (j.enabled) 1 else 0}\nruns ${j.runs}\nnext_in ${j.interval}\nstatus ${j.status}\n".toByteArray()
                                }
                                fs.path.matches(Regex("^/jobs/\\d+/prompt$")) ->
                                    jobs[fs.path.split("/")[2].toInt()]!!.prompt.toByteArray()
                                fs.path.matches(Regex("^/jobs/\\d+/output$")) ->
                                    jobs[fs.path.split("/")[2].toInt()]!!.output.toByteArray()
                                fs.path.matches(Regex("^/jobs/\\d+/status$")) ->
                                    "${jobs[fs.path.split("/")[2].toInt()]!!.status}\n".toByteArray()
                                else -> ByteArray(0)
                            }
                            val off = tmsg.offset.toInt()
                            val slice = if (off >= payload.size) ByteArray(0)
                            else payload.copyOfRange(off, minOf(off + tmsg.count, payload.size))
                            send(Rmsg.Read(tmsg.tag, slice))
                        }
                    }
                    is Tmsg.Write -> {
                        val fs = fids[tmsg.fid]
                        val text = tmsg.data.toString(Charsets.UTF_8)
                        when {
                            fs == null -> send(Rmsg.Error(tmsg.tag, "bad fid"))
                            fs.path == "/ctl" -> {
                                val parts = text.trim().split(Regex("\\s+"), limit = 2)
                                when (parts[0]) {
                                    "reset" -> turns = 0
                                    "model" -> model = parts.getOrElse(1) { model }
                                    "trim" -> Unit
                                }
                                send(Rmsg.Write(tmsg.tag, tmsg.data.size))
                            }
                            fs.path == "/memory" -> {
                                memRes = "10\tassistant\tFound [$text] entry in mock db\n"
                                send(Rmsg.Write(tmsg.tag, tmsg.data.size))
                            }
                            fs.path.matches(Regex("^/req/\\d+/ctl$")) -> {
                                val rid = fs.path.split("/")[2].toInt()
                                if (text.trim() == "mode voice") voiceModes[rid] = true
                                if (text.trim() == "mode text") voiceModes[rid] = false
                                send(Rmsg.Write(tmsg.tag, tmsg.data.size))
                            }
                            fs.path.matches(Regex("^/req/\\d+/prompt$")) -> {
                                val rid = fs.path.split("/")[2].toInt()
                                if (tmsg.offset == 0L) {
                                    reqPrompts[rid] = text
                                    reqReplies.remove(rid)
                                } else {
                                    reqPrompts[rid] = (reqPrompts[rid] ?: "") + text
                                }
                                send(Rmsg.Write(tmsg.tag, tmsg.data.size))
                            }
                            fs.path.matches(Regex("^/jobs/\\d+/prompt$")) -> {
                                val j = jobs[fs.path.split("/")[2].toInt()]!!
                                j.prompt = if (tmsg.offset == 0L) text else j.prompt + text
                                send(Rmsg.Write(tmsg.tag, tmsg.data.size))
                            }
                            fs.path.matches(Regex("^/jobs/\\d+/ctl$")) -> {
                                val j = jobs[fs.path.split("/")[2].toInt()]!!
                                for (ln in text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }) {
                                    val tok = ln.split(Regex("\\s+"), limit = 2)
                                    when (tok[0]) {
                                        "name" -> j.name = tok[1]
                                        "every" -> { j.interval = tok[1].toInt(); j.oneshot = false }
                                        "once" -> { j.interval = tok[1].toInt(); j.oneshot = true; j.enabled = true }
                                        "enable" -> j.enabled = true
                                        "disable" -> j.enabled = false
                                        "run" -> { j.runs++; j.status = "Done"; j.output = "Job ran ok" }
                                        "remove", "delete" -> { j.deleted = true; j.enabled = false }
                                    }
                                }
                                send(Rmsg.Write(tmsg.tag, tmsg.data.size))
                            }
                            else -> send(Rmsg.Error(tmsg.tag, "permission denied"))
                        }
                    }
                    is Tmsg.Clunk -> {
                        val fs = fids.remove(tmsg.fid)
                        send(Rmsg.Clunk(tmsg.tag))
                        // Closing a writer on /req/<N>/prompt submits the turn!
                        if (fs != null && fs.opened && fs.mode != StyxConstants.OREAD &&
                            fs.path.matches(Regex("^/req/\\d+/prompt$"))
                        ) {
                            val rid = fs.path.split("/")[2].toInt()
                            val prompt = reqPrompts[rid] ?: ""
                            pool.submit {
                                brainStatus = "Thinking"
                                emitStream("[req/$rid] > $prompt\n")
                                Thread.sleep(60)
                                brainStatus = "Running cat /mnt/registry/index"
                                emitStream("[req/$rid][shell] cat /mnt/registry/index\n")
                                Thread.sleep(60)
                                val reply = "Found 2 services\nAll healthy."
                                turns += 2
                                brainStatus = "Idle"
                                reqReplies[rid] = reply
                                emitStream("[req/$rid] < $reply\n[req/$rid] [turn=$turns ctx=~1200/65536 (1%) tok=~1200in+200out cost=~\$0.00120 elapsed=10.5s]\n")
                            }
                        }
                    }
                    is Tmsg.Flush -> {
                        flushedTags.add(tmsg.oldTag)
                        synchronized(streamLock) { streamLock.notifyAll() }
                        send(Rmsg.Flush(tmsg.tag))
                    }
                    else -> send(Rmsg.Error(tmsg.tag, "unsupported"))
                }
            }
        }
    }

    private fun encodeJobsDir(): ByteArray {
        val baos = ByteArrayOutputStream()
        baos.write(
            StyxCodec.encodeStat(
                Stat(0, 0, Qid(StyxConstants.QTFILE, 0, 500L), 0x124, 0, 0, 0L, "clone", "clawfs", "clawfs", "")
            )
        )
        for (j in jobs.values.filter { !it.deleted }.sortedBy { it.id }) {
            baos.write(
                StyxCodec.encodeStat(
                    Stat(
                        0, 0, Qid(StyxConstants.QTDIR, 0, (600 + j.id).toLong()),
                        StyxConstants.DMDIR or 0x16D, 0, 0, 0L, j.id.toString(), "clawfs", "clawfs", ""
                    )
                )
            )
        }
        return baos.toByteArray()
    }

    override fun close() {
        runCatching { serverSocket.close() }
        synchronized(streamLock) { streamLock.notifyAll() }
        pool.shutdownNow()
    }
}
