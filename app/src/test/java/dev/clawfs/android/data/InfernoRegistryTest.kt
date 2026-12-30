package dev.clawfs.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InfernoRegistryTest {

    @Test
    fun unquoteInfernoLineHandlesQuotesAndEscapedSingleQuotes() {
        val line = "tcp!192.168.0.201!6673 resource claw description 'persistent ''clawfs'' agent' proto styx auth none persist 1"
        val tokens = InfernoRegistry.unquoteInfernoLine(line)
        assertEquals(
            listOf(
                "tcp!192.168.0.201!6673",
                "resource", "claw",
                "description", "persistent 'clawfs' agent",
                "proto", "styx",
                "auth", "none",
                "persist", "1"
            ),
            tokens
        )
    }

    @Test
    fun parseIndexFindsClawFsAndResolvesWildcardHost() {
        val index = """
            tcp!192.168.0.25!6668 resource projector service worktop size 1360x768 proto styx auth none
            tcp!*!6673 resource claw description 'persistent clawfs agent' proto styx auth none persist 1
            tcp!192.168.0.201!6680 resource llm provider openrouter proto styx
        """.trimIndent()

        val services = InfernoRegistry.parseIndex(index, fallbackHost = "192.168.0.201")
        assertEquals(3, services.size)

        val claw = InfernoRegistry.findClawService(services)
        assertNotNull(claw)
        assertEquals("192.168.0.201", claw!!.resolvedEndpoint!!.host)
        assertEquals(6673, claw.resolvedEndpoint!!.port)
        assertEquals("persistent clawfs agent", claw.description)
    }

    @Test
    fun parseClawCtlMeterMemoryAndMultilineStream() {
        val ctl = ClawCtl.parse(
            """
            status Running ls /n
            model moonshotai/kimi-k2.6
            llmconn 0
            db /usr/inferno/claw.db
            session 4
            turns 18
            ctx 16384
            max_context 65536
            cost 0.02345
            jobs 3
            """.trimIndent()
        )
        assertEquals("Running ls /n", ctl.status)
        assertEquals("moonshotai/kimi-k2.6", ctl.model)
        assertEquals(25, ctl.contextPercent)
        assertEquals(3, ctl.jobs)

        val meter = ClawMeter.parse(
            "[turn=18 ctx=~16384/65536 (25%) tok=~40000in+3200out cost=~\$0.02345 elapsed=142.3s]"
        )
        assertEquals(18, meter.turns)
        assertEquals(25, meter.ctxPercent)
        assertEquals(40000, meter.inTokens)
        assertEquals(3200, meter.outTokens)
        assertEquals(0.02345, meter.cost, 1e-6)

        val matches = MemoryMatch.parseLines("42\tassistant\tFound [registry] on port 6675\n43\tuser\tCheck [registry]\n")
        assertEquals(2, matches.size)
        assertEquals(42, matches[0].rowId)
        assertEquals("assistant", matches[0].role)

        var id = 1L
        var items = emptyList<FeedItem>()
        val lines = listOf(
            "[req/1] > List nodes",
            "[req/1][shell] cat /mnt/registry/index",
            "[req/1] < First line of reply",
            "Second line of reply",
            "[req/1] [turn=2 ctx=~500/65536 (0%) tok=~500in+50out cost=~\$0.00010 elapsed=2.1s]"
        )
        for (l in lines) {
            items = StreamLineParser.appendLine(items, l, "1") { id++ }
        }
        assertEquals(4, items.size)
        assertEquals(FeedItemKind.USER_PROMPT, items[0].kind)
        assertTrue(items[0].isLocalSlot)
        assertEquals(FeedItemKind.SHELL_TOOL, items[1].kind)
        assertEquals("cat /mnt/registry/index", items[1].text)
        assertEquals(FeedItemKind.ASSISTANT_REPLY, items[2].kind)
        assertEquals("First line of reply\nSecond line of reply", items[2].text)
        assertEquals(FeedItemKind.METER, items[3].kind)
    }
}
