package com.jomurgel.pocketcasts.tunnel

import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TunnelDnsTest {
    @Test
    fun queryIsAStandardAQuestion() {
        val q = TunnelDns.buildQuery(0x1234, "media.example.com")
        assertEquals(
            "1234" + "0100" + "0001" + "0000" + "0000" + "0000" +
                "056d65646961" + "076578616d706c65" + "03636f6d" + "00" + "0001" + "0001",
            q.toHex(),
        )
    }

    @Test
    fun parsesAnswersThroughACnameWithCompression() {
        // Answer for media.example.com: a CNAME to cdn.example.net, then two A records.
        val msg = hex(
            "1234" + "8180" + "0001" + "0003" + "0000" + "0000" +
                "056d65646961076578616d706c6503636f6d00" + "0001" + "0001" +
                // CNAME, name is a pointer to offset 12
                "c00c" + "0005" + "0001" + "0000012c" + "0011" + "03636e64076578616d706c65036e657400" +
                // A records, names point at the CNAME target (offset 12+23+12=... use 0xc02f)
                "c02f" + "0001" + "0001" + "0000012c" + "0004" + "c0000201" +
                "c02f" + "0001" + "0001" + "0000012c" + "0004" + "c0000202",
        )
        val addresses = TunnelDns.parseAnswer(msg, "media.example.com")
        assertEquals(listOf("192.0.2.1", "192.0.2.2"), addresses.map { it.hostAddress })
        assertEquals("media.example.com", addresses[0].hostName)
    }

    @Test
    fun nxdomainAndEmptyAnswersFail() {
        val nx = hex("1234" + "8183" + "0001" + "0000" + "0000" + "0000" + "0178" + "00" + "0001" + "0001")
        assertFailsWith<UnknownHostException> { TunnelDns.parseAnswer(nx, "x") }
        val empty = hex("1234" + "8180" + "0001" + "0000" + "0000" + "0000" + "0178" + "00" + "0001" + "0001")
        assertFailsWith<UnknownHostException> { TunnelDns.parseAnswer(empty, "x") }
    }

    @Test
    fun truncatedAnswerIsRejectedNotCrashed() {
        val cut = hex("1234" + "8180" + "0001" + "0001" + "0000" + "0000" + "0178" + "00" + "0001" + "0001" + "c00c0001")
        assertFailsWith<UnknownHostException> { TunnelDns.parseAnswer(cut, "x") }
    }

    @Test
    fun ipLiteralsSkipDns() {
        val stack = NetStack(Ipv4.parseOrNull("10.0.0.2")!!, 1420)
        try {
            val dns = TunnelDns(stack, listOf(Ipv4.parseOrNull("10.0.0.1")!!))
            assertEquals("203.0.113.9", dns.lookup("203.0.113.9").single().hostAddress)
        } finally {
            stack.close()
        }
    }
}
