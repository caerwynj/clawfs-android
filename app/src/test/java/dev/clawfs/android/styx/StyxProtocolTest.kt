package dev.clawfs.android.styx

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class StyxProtocolTest {

    @Test
    fun encodeAndDecodeTversionWireFormat() {
        val msg = Tmsg.Version(StyxConstants.NOTAG, 8216, "9P2000")
        val bytes = StyxCodec.encode(msg)
        // size[4]=19, type[1]=100, tag[2]=0xFFFF, msize[4]=8216 (0x18,0x20,0,0), len[2]=6, "9P2000"
        val expected = byteArrayOf(
            19, 0, 0, 0,
            100,
            0xFF.toByte(), 0xFF.toByte(),
            0x18, 0x20, 0, 0,
            6, 0,
            '9'.code.toByte(), 'P'.code.toByte(), '2'.code.toByte(), '0'.code.toByte(), '0'.code.toByte(), '0'.code.toByte()
        )
        assertArrayEquals(expected, bytes)

        val decoded = StyxCodec.readTmsg(ByteArrayInputStream(bytes)) as Tmsg.Version
        assertEquals(StyxConstants.NOTAG, decoded.tag)
        assertEquals(8216, decoded.msize)
        assertEquals("9P2000", decoded.version)
    }

    @Test
    fun roundTripRmessagesAndStatDirEntries() {
        val qid = Qid(StyxConstants.QTDIR, 2, 0x123456789ABCDEF0L)
        val stat1 = Stat(0, 0, qid, StyxConstants.DMDIR or 0x1ED, 100, 200, 0L, "jobs", "clawfs", "clawfs", "")
        val stat2 = Stat(
            0, 0, Qid(StyxConstants.QTFILE, 0, 42L), 0x1B6, 100, 200, 128L, "ctl", "clawfs", "clawfs", ""
        )

        val dirBytes = ByteArrayOutputStream().apply {
            write(StyxCodec.encodeStat(stat1))
            write(StyxCodec.encodeStat(stat2))
        }.toByteArray()

        val decodedEntries = StyxCodec.decodeDirEntries(dirBytes)
        assertEquals(2, decodedEntries.size)
        assertEquals("jobs", decodedEntries[0].name)
        assertTrue(decodedEntries[0].isDir)
        assertEquals(0x123456789ABCDEF0L, decodedEntries[0].qid.path)
        assertEquals("ctl", decodedEntries[1].name)
        assertEquals(128L, decodedEntries[1].length)

        val rstatBytes = StyxCodec.encodeRmsg(Rmsg.StatMsg(7, stat2))
        val decodedStat = StyxCodec.readRmsg(ByteArrayInputStream(rstatBytes)) as Rmsg.StatMsg
        assertEquals(7, decodedStat.tag)
        assertEquals("ctl", decodedStat.stat.name)
        assertEquals(42L, decodedStat.stat.qid.path)
    }

    @Test
    fun roundTripTwalkTwriteRerror() {
        val walkBytes = StyxCodec.encode(Tmsg.Walk(5, 0, 3, listOf("req", "1", "prompt")))
        val walk = StyxCodec.readTmsg(ByteArrayInputStream(walkBytes)) as Tmsg.Walk
        assertEquals(5, walk.tag)
        assertEquals(0, walk.fid)
        assertEquals(3, walk.newFid)
        assertEquals(listOf("req", "1", "prompt"), walk.wnames)

        val payload = "hello styx".toByteArray()
        val writeBytes = StyxCodec.encode(Tmsg.Write(9, 3, 12L, payload))
        val write = StyxCodec.readTmsg(ByteArrayInputStream(writeBytes)) as Tmsg.Write
        assertEquals(12L, write.offset)
        assertArrayEquals(payload, write.data)

        val errBytes = StyxCodec.encodeRmsg(Rmsg.Error(9, "permission denied"))
        val err = StyxCodec.readRmsg(ByteArrayInputStream(errBytes)) as Rmsg.Error
        assertEquals(9, err.tag)
        assertEquals("permission denied", err.ename)
    }
}
