package dev.clawfs.android.styx

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Standard 9P2000 / Inferno Styx wire protocol constants, data structures, and codec.
 *
 * All integers on the wire are little-endian. Strings are 16-bit byte length followed by UTF-8 bytes.
 */
object StyxConstants {
    const val VERSION_9P2000 = "9P2000"
    const val NOTAG = 0xFFFF
    const val NOFID = -1 // 0xFFFFFFFF unsigned
    const val DEFAULT_MSIZE = 32768
    const val IOHDRSZ = 24
    const val MAXWELEM = 16

    // Open modes
    const val OREAD: Byte = 0
    const val OWRITE: Byte = 1
    const val ORDWR: Byte = 2
    const val OEXEC: Byte = 3
    const val OTRUNC: Byte = 0x10
    const val ORCLOSE: Byte = 0x40

    // Qid types
    const val QTDIR: Int = 0x80
    const val QTAPPEND: Int = 0x40
    const val QTEXCL: Int = 0x20
    const val QTAUTH: Int = 0x08
    const val QTTMP: Int = 0x04
    const val QTFILE: Int = 0x00

    // Dir mode bits
    const val DMDIR: Int = 0x80000000.toInt()

    // Message types
    const val TVERSION: Byte = 100
    const val RVERSION: Byte = 101
    const val TAUTH: Byte = 102
    const val RAUTH: Byte = 103
    const val TATTACH: Byte = 104
    const val RATTACH: Byte = 105
    const val RERROR: Byte = 107
    const val TFLUSH: Byte = 108
    const val RFLUSH: Byte = 109
    const val TWALK: Byte = 110
    const val RWALK: Byte = 111
    const val TOPEN: Byte = 112
    const val ROPEN: Byte = 113
    const val TCREATE: Byte = 114
    const val RCREATE: Byte = 115
    const val TREAD: Byte = 116
    const val RREAD: Byte = 117
    const val TWRITE: Byte = 118
    const val RWRITE: Byte = 119
    const val TCLUNK: Byte = 120
    const val RCLUNK: Byte = 121
    const val TREMOVE: Byte = 122
    const val RREMOVE: Byte = 123
    const val TSTAT: Byte = 124
    const val RSTAT: Byte = 125
    const val TWSTAT: Byte = 126
    const val RWSTAT: Byte = 127
}

data class Qid(
    val type: Int,
    val version: Int,
    val path: Long
) {
    val isDir: Boolean get() = (type and StyxConstants.QTDIR) != 0
}

data class Stat(
    val type: Int,
    val dev: Int,
    val qid: Qid,
    val mode: Int,
    val atime: Int,
    val mtime: Int,
    val length: Long,
    val name: String,
    val uid: String,
    val gid: String,
    val muid: String
) {
    val isDir: Boolean get() = qid.isDir || (mode and StyxConstants.DMDIR) != 0
}

open class StyxException(message: String, cause: Throwable? = null) : IOException(message, cause)

class StyxRemoteError(val ename: String) : StyxException(ename)

class StyxDisconnectedException(message: String = "Styx connection closed", cause: Throwable? = null) :
    StyxException(message, cause)

sealed class Tmsg(val type: Byte, val tag: Int) {
    class Version(tag: Int, val msize: Int, val version: String = StyxConstants.VERSION_9P2000) :
        Tmsg(StyxConstants.TVERSION, tag)

    class Attach(
        tag: Int,
        val fid: Int,
        val afid: Int = StyxConstants.NOFID,
        val uname: String,
        val aname: String = ""
    ) : Tmsg(StyxConstants.TATTACH, tag)

    class Flush(tag: Int, val oldTag: Int) : Tmsg(StyxConstants.TFLUSH, tag)

    class Walk(tag: Int, val fid: Int, val newFid: Int, val wnames: List<String>) :
        Tmsg(StyxConstants.TWALK, tag)

    class Open(tag: Int, val fid: Int, val mode: Byte) : Tmsg(StyxConstants.TOPEN, tag)

    class Read(tag: Int, val fid: Int, val offset: Long, val count: Int) :
        Tmsg(StyxConstants.TREAD, tag)

    class Write(tag: Int, val fid: Int, val offset: Long, val data: ByteArray) :
        Tmsg(StyxConstants.TWRITE, tag)

    class Clunk(tag: Int, val fid: Int) : Tmsg(StyxConstants.TCLUNK, tag)

    class Remove(tag: Int, val fid: Int) : Tmsg(StyxConstants.TREMOVE, tag)

    class StatMsg(tag: Int, val fid: Int) : Tmsg(StyxConstants.TSTAT, tag)
}

sealed class Rmsg(val type: Byte, val tag: Int) {
    class Version(tag: Int, val msize: Int, val version: String) :
        Rmsg(StyxConstants.RVERSION, tag)

    class Attach(tag: Int, val qid: Qid) : Rmsg(StyxConstants.RATTACH, tag)

    class Error(tag: Int, val ename: String) : Rmsg(StyxConstants.RERROR, tag)

    class Flush(tag: Int) : Rmsg(StyxConstants.RFLUSH, tag)

    class Walk(tag: Int, val qids: List<Qid>) : Rmsg(StyxConstants.RWALK, tag)

    class Open(tag: Int, val qid: Qid, val iounit: Int) : Rmsg(StyxConstants.ROPEN, tag)

    class Read(tag: Int, val data: ByteArray) : Rmsg(StyxConstants.RREAD, tag)

    class Write(tag: Int, val count: Int) : Rmsg(StyxConstants.RWRITE, tag)

    class Clunk(tag: Int) : Rmsg(StyxConstants.RCLUNK, tag)

    class Remove(tag: Int) : Rmsg(StyxConstants.RREMOVE, tag)

    class StatMsg(tag: Int, val stat: Stat) : Rmsg(StyxConstants.RSTAT, tag)
}

object StyxCodec {
    fun encode(msg: Tmsg): ByteArray {
        val body = ByteArrayOutputStream(64)
        when (msg) {
            is Tmsg.Version -> {
                body.writeIntLE(msg.msize)
                body.writeString9P(msg.version)
            }
            is Tmsg.Attach -> {
                body.writeIntLE(msg.fid)
                body.writeIntLE(msg.afid)
                body.writeString9P(msg.uname)
                body.writeString9P(msg.aname)
            }
            is Tmsg.Flush -> {
                body.writeShortLE(msg.oldTag)
            }
            is Tmsg.Walk -> {
                require(msg.wnames.size <= StyxConstants.MAXWELEM) {
                    "Too many walk elements: ${msg.wnames.size}"
                }
                body.writeIntLE(msg.fid)
                body.writeIntLE(msg.newFid)
                body.writeShortLE(msg.wnames.size)
                for (name in msg.wnames) {
                    body.writeString9P(name)
                }
            }
            is Tmsg.Open -> {
                body.writeIntLE(msg.fid)
                body.write(msg.mode.toInt() and 0xFF)
            }
            is Tmsg.Read -> {
                body.writeIntLE(msg.fid)
                body.writeLongLE(msg.offset)
                body.writeIntLE(msg.count)
            }
            is Tmsg.Write -> {
                body.writeIntLE(msg.fid)
                body.writeLongLE(msg.offset)
                body.writeIntLE(msg.data.size)
                body.write(msg.data)
            }
            is Tmsg.Clunk -> {
                body.writeIntLE(msg.fid)
            }
            is Tmsg.Remove -> {
                body.writeIntLE(msg.fid)
            }
            is Tmsg.StatMsg -> {
                body.writeIntLE(msg.fid)
            }
        }
        val payload = body.toByteArray()
        val totalSize = 4 + 1 + 2 + payload.size
        val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(totalSize)
        out.put(msg.type)
        out.putShort((msg.tag and 0xFFFF).toShort())
        out.put(payload)
        return out.array()
    }

    fun encodeRmsg(msg: Rmsg): ByteArray {
        val body = ByteArrayOutputStream(64)
        when (msg) {
            is Rmsg.Version -> {
                body.writeIntLE(msg.msize)
                body.writeString9P(msg.version)
            }
            is Rmsg.Attach -> {
                body.writeQid(msg.qid)
            }
            is Rmsg.Error -> {
                body.writeString9P(msg.ename)
            }
            is Rmsg.Flush -> Unit
            is Rmsg.Walk -> {
                body.writeShortLE(msg.qids.size)
                for (q in msg.qids) body.writeQid(q)
            }
            is Rmsg.Open -> {
                body.writeQid(msg.qid)
                body.writeIntLE(msg.iounit)
            }
            is Rmsg.Read -> {
                body.writeIntLE(msg.data.size)
                body.write(msg.data)
            }
            is Rmsg.Write -> {
                body.writeIntLE(msg.count)
            }
            is Rmsg.Clunk -> Unit
            is Rmsg.Remove -> Unit
            is Rmsg.StatMsg -> {
                val encodedStat = encodeStat(msg.stat)
                body.writeShortLE(encodedStat.size)
                body.write(encodedStat)
            }
        }
        val payload = body.toByteArray()
        val totalSize = 4 + 1 + 2 + payload.size
        val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(totalSize)
        out.put(msg.type)
        out.putShort((msg.tag and 0xFFFF).toShort())
        out.put(payload)
        return out.array()
    }

    fun encodeStat(stat: Stat): ByteArray {
        val inner = ByteArrayOutputStream(64)
        inner.writeShortLE(stat.type)
        inner.writeIntLE(stat.dev)
        inner.writeQid(stat.qid)
        inner.writeIntLE(stat.mode)
        inner.writeIntLE(stat.atime)
        inner.writeIntLE(stat.mtime)
        inner.writeLongLE(stat.length)
        inner.writeString9P(stat.name)
        inner.writeString9P(stat.uid)
        inner.writeString9P(stat.gid)
        inner.writeString9P(stat.muid)
        val innerBytes = inner.toByteArray()
        val out = ByteArrayOutputStream(2 + innerBytes.size)
        out.writeShortLE(innerBytes.size)
        out.write(innerBytes)
        return out.toByteArray()
    }

    fun readRmsg(input: InputStream): Rmsg {
        val dis = if (input is DataInputStream) input else DataInputStream(input)
        val sizeBytes = ByteArray(4)
        dis.readFully(sizeBytes)
        val totalSize = ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN).int
        if (totalSize < 7 || totalSize > 16 * 1024 * 1024) {
            throw StyxException("Invalid 9P message size: $totalSize")
        }
        val frame = ByteArray(totalSize - 4)
        dis.readFully(frame)
        return decodeRmsgBody(frame)
    }

    fun readTmsg(input: InputStream): Tmsg {
        val dis = if (input is DataInputStream) input else DataInputStream(input)
        val sizeBytes = ByteArray(4)
        dis.readFully(sizeBytes)
        val totalSize = ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN).int
        if (totalSize < 7 || totalSize > 16 * 1024 * 1024) {
            throw StyxException("Invalid 9P message size: $totalSize")
        }
        val frame = ByteArray(totalSize - 4)
        dis.readFully(frame)
        return decodeTmsgBody(frame)
    }

    fun decodeRmsg(fullFrame: ByteArray): Rmsg {
        if (fullFrame.size < 7) throw StyxException("Truncated 9P frame: ${fullFrame.size}")
        return decodeRmsgBody(fullFrame.copyOfRange(4, fullFrame.size))
    }

    private fun decodeRmsgBody(body: ByteArray): Rmsg {
        val buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        val type = buf.get()
        val tag = buf.short.toInt() and 0xFFFF
        return when (type) {
            StyxConstants.RVERSION -> {
                val msize = buf.int
                val version = buf.readString9P()
                Rmsg.Version(tag, msize, version)
            }
            StyxConstants.RATTACH -> {
                Rmsg.Attach(tag, buf.readQid())
            }
            StyxConstants.RERROR -> {
                Rmsg.Error(tag, buf.readString9P())
            }
            StyxConstants.RFLUSH -> {
                Rmsg.Flush(tag)
            }
            StyxConstants.RWALK -> {
                val nwqid = buf.short.toInt() and 0xFFFF
                val qids = ArrayList<Qid>(nwqid)
                repeat(nwqid) { qids.add(buf.readQid()) }
                Rmsg.Walk(tag, qids)
            }
            StyxConstants.ROPEN -> {
                val qid = buf.readQid()
                val iounit = buf.int
                Rmsg.Open(tag, qid, iounit)
            }
            StyxConstants.RREAD -> {
                val count = buf.int
                if (count < 0 || count > buf.remaining()) {
                    throw StyxException("Invalid Rread count: $count (remaining ${buf.remaining()})")
                }
                val data = ByteArray(count)
                buf.get(data)
                Rmsg.Read(tag, data)
            }
            StyxConstants.RWRITE -> {
                Rmsg.Write(tag, buf.int)
            }
            StyxConstants.RCLUNK -> {
                Rmsg.Clunk(tag)
            }
            StyxConstants.RREMOVE -> {
                Rmsg.Remove(tag)
            }
            StyxConstants.RSTAT -> {
                val outerLen = buf.short.toInt() and 0xFFFF
                if (outerLen > buf.remaining()) {
                    throw StyxException("Truncated Rstat payload")
                }
                Rmsg.StatMsg(tag, buf.readStat())
            }
            else -> throw StyxException("Unsupported 9P Rmsg type: ${type.toInt() and 0xFF}")
        }
    }

    private fun decodeTmsgBody(body: ByteArray): Tmsg {
        val buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        val type = buf.get()
        val tag = buf.short.toInt() and 0xFFFF
        return when (type) {
            StyxConstants.TVERSION -> {
                val msize = buf.int
                val version = buf.readString9P()
                Tmsg.Version(tag, msize, version)
            }
            StyxConstants.TATTACH -> {
                val fid = buf.int
                val afid = buf.int
                val uname = buf.readString9P()
                val aname = buf.readString9P()
                Tmsg.Attach(tag, fid, afid, uname, aname)
            }
            StyxConstants.TFLUSH -> {
                val oldTag = buf.short.toInt() and 0xFFFF
                Tmsg.Flush(tag, oldTag)
            }
            StyxConstants.TWALK -> {
                val fid = buf.int
                val newFid = buf.int
                val nwname = buf.short.toInt() and 0xFFFF
                val wnames = ArrayList<String>(nwname)
                repeat(nwname) { wnames.add(buf.readString9P()) }
                Tmsg.Walk(tag, fid, newFid, wnames)
            }
            StyxConstants.TOPEN -> {
                val fid = buf.int
                val mode = buf.get()
                Tmsg.Open(tag, fid, mode)
            }
            StyxConstants.TREAD -> {
                val fid = buf.int
                val offset = buf.long
                val count = buf.int
                Tmsg.Read(tag, fid, offset, count)
            }
            StyxConstants.TWRITE -> {
                val fid = buf.int
                val offset = buf.long
                val count = buf.int
                val data = ByteArray(count)
                buf.get(data)
                Tmsg.Write(tag, fid, offset, data)
            }
            StyxConstants.TCLUNK -> {
                Tmsg.Clunk(tag, buf.int)
            }
            StyxConstants.TREMOVE -> {
                Tmsg.Remove(tag, buf.int)
            }
            StyxConstants.TSTAT -> {
                Tmsg.StatMsg(tag, buf.int)
            }
            else -> throw StyxException("Unsupported 9P Tmsg type: ${type.toInt() and 0xFF}")
        }
    }

    /**
     * Decodes concatenated 9P2000 Stat records returned by reading a directory.
     */
    fun decodeDirEntries(data: ByteArray): List<Stat> {
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val entries = mutableListOf<Stat>()
        while (buf.hasRemaining()) {
            entries.add(buf.readStat())
        }
        return entries
    }

    private fun ByteBuffer.readQid(): Qid {
        val type = get().toInt() and 0xFF
        val version = int
        val path = long
        return Qid(type, version, path)
    }

    private fun ByteBuffer.readString9P(): String {
        val len = short.toInt() and 0xFFFF
        if (len > remaining()) {
            throw EOFException("Truncated 9P string of length $len (remaining ${remaining()})")
        }
        val bytes = ByteArray(len)
        get(bytes)
        return bytes.toString(Charsets.UTF_8)
    }

    private fun ByteBuffer.readStat(): Stat {
        val statSize = short.toInt() and 0xFFFF
        if (statSize > remaining()) {
            throw EOFException("Truncated 9P stat of size $statSize (remaining ${remaining()})")
        }
        val endPos = position() + statSize
        val type = short.toInt() and 0xFFFF
        val dev = int
        val qid = readQid()
        val mode = int
        val atime = int
        val mtime = int
        val length = long
        val name = readString9P()
        val uid = readString9P()
        val gid = readString9P()
        val muid = readString9P()
        if (position() < endPos) {
            position(endPos)
        }
        return Stat(type, dev, qid, mode, atime, mtime, length, name, uid, gid, muid)
    }

    private fun ByteArrayOutputStream.writeShortLE(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeIntLE(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
        write((v ushr 16) and 0xFF)
        write((v ushr 24) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeLongLE(v: Long) {
        for (shift in 0 until 64 step 8) {
            write(((v ushr shift) and 0xFFL).toInt())
        }
    }

    private fun ByteArrayOutputStream.writeString9P(s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        writeShortLE(bytes.size)
        write(bytes)
    }

    private fun ByteArrayOutputStream.writeQid(qid: Qid) {
        write(qid.type and 0xFF)
        writeIntLE(qid.version)
        writeLongLE(qid.path)
    }
}
