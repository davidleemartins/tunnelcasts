package com.jomurgel.pocketcasts.tunnel

import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProbeFailureTest {
    @Test
    fun anHttpErrorSaysTheTunnelWorked() {
        val limited = describeProbeFailure(TunnelHttpException(429))
        assertTrue(limited.startsWith("The tunnel works"), limited)
        assertTrue(limited.contains("429"), limited)
        val refused = describeProbeFailure(TunnelHttpException(403))
        assertTrue(refused.startsWith("The tunnel works"), refused)
        assertTrue(refused.contains("403"), refused)
    }

    @Test
    fun eachKindGetsItsOwnWords() {
        val cases = listOf(
            WgProtocolException("authentication failed"),
            UnknownHostException("ipinfo.io"),
            SocketTimeoutException("Read timed out"),
            SSLHandshakeException("bad cert"),
            SocketException("Connection reset"),
            IOException("something"),
            IllegalStateException("boom"),
        )
        val messages = cases.map(::describeProbeFailure)
        assertEquals(messages.size, messages.toSet().size, "two kinds share a message: $messages")
        // A subclass is matched before its parent.
        assertTrue(messages[3].contains("secure connection"), messages[3])
        assertTrue(messages[4].contains("broke"), messages[4])
    }

    @Test
    fun neverEchoesTheExceptionsOwnMessage() {
        // Messages can carry details from the network or the config.
        val secret = "100.64.12.34 server.example.net PrivateKey"
        for (e in listOf(WgProtocolException(secret), UnknownHostException(secret), SocketTimeoutException(secret),
            SSLHandshakeException(secret), SocketException(secret), IOException(secret), RuntimeException(secret))) {
            assertFalse(describeProbeFailure(e).contains(secret))
            assertFalse(describeProbeFailure(e).contains("100.64"))
        }
    }

    @Test
    fun aBadHandshakeAtStartIsNamedInWords() {
        val e = TunnelUnavailableException(WgProtocolException("not a handshake response"))
        assertTrue(e.message!!.contains("didn't check out"), e.message)
        assertFalse(e.message!!.contains("WgProtocolException"))
    }
}

class LocationFallbackTest {
    private fun run(block: suspend () -> String) = kotlinx.coroutines.runBlocking { block() }

    @Test
    fun theFirstSiteAnswersAndTheSecondIsNeverAsked() {
        val asked = mutableListOf<String>()
        val body = run { firstLocationAnswer(listOf("a", "b")) { asked += it; "answer from $it" } }
        assertEquals("answer from a", body)
        assertEquals(listOf("a"), asked)
    }

    @Test
    fun aRefusalMovesOnToTheNextSite() {
        val asked = mutableListOf<String>()
        val body = run {
            firstLocationAnswer(listOf("a", "b")) { asked += it; if (it == "a") throw TunnelHttpException(429) else "answer from $it" }
        }
        assertEquals("answer from b", body)
        assertEquals(listOf("a", "b"), asked)
    }

    @Test
    fun whenEverySiteRefusesTheLastRefusalIsThrown() {
        val e = kotlin.test.assertFailsWith<TunnelHttpException> {
            run { firstLocationAnswer(listOf("a", "b")) { throw TunnelHttpException(if (it == "a") 429 else 403) } }
        }
        assertEquals(403, e.code)
    }

    @Test
    fun aTunnelProblemIsNotRetriedOnAnotherSite() {
        val asked = mutableListOf<String>()
        kotlin.test.assertFailsWith<SocketTimeoutException> {
            run { firstLocationAnswer(listOf("a", "b")) { asked += it; throw SocketTimeoutException() } }
        }
        assertEquals(listOf("a"), asked)
    }

    @Test
    fun theAppAsksIpinfoFirstThenOneOtherSite() {
        assertEquals(listOf(Tunnel.PROBE_URL, Tunnel.FALLBACK_PROBE_URL), Tunnel.PROBE_URLS)
        assertTrue(Tunnel.PROBE_URLS.all { it.startsWith("https://") })
    }

    @Test
    fun downloadFailuresUseWordsNotClassNames() {
        val m = TunnelDownloader.describe(WgProtocolException("authentication failed"))
        assertTrue(m.contains("didn't check out"), m)
        assertFalse(m.contains("WgProtocolException"), m)
    }
}
