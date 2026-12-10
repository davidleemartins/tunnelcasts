package com.jomurgel.pocketcasts.tunnel

import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Downloads through our TCP over a simulated link that misbehaves on
 * purpose, and checks every byte arrives in order.
 */
class TcpOverLossyLinkTest {
    private val clientIp = Ipv4.parseOrNull("10.9.0.2")!!
    private val serverIp = Ipv4.parseOrNull("10.9.0.1")!!

    private fun download(
        seed: Long,
        bytes: Long,
        loss: Double = 0.0,
        duplicate: Double = 0.0,
        corrupt: Double = 0.0,
        jitterMillis: Long = 0,
        readTimeoutMillis: Int = 30_000,
        receiveWindow: Int = TcpConnection.RECEIVE_BUFFER,
        slowReader: Boolean = false,
        sack: Boolean = false,
        dropToClient: (Long, Boolean) -> Boolean = { _, _ -> false },
    ): Pair<Long, TestTcpServer> {
        val stack = NetStack(clientIp, 1420)
        stack.receiveWindow = receiveWindow
        val server = TestTcpServer(serverIp, 80, bytes, sack = sack, dropToClient = dropToClient)
        val toServer = SimulatedLink(seed, loss, duplicate, corrupt, 2, jitterMillis) { server.onPacket(it) }
        val toClient = SimulatedLink(seed * 31 + 7, loss, duplicate, corrupt, 2, jitterMillis) { stack.deliver(it) }
        stack.link = toServer
        server.link = toClient
        try {
            val conn = stack.connectTcp(serverIp, 80, 20_000)
            val request = "GET /file\r\n".toByteArray()
            conn.write(request, 0, request.size)
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(32 * 1024)
            var got = 0L
            while (true) {
                val n = conn.read(buf, 0, buf.size, readTimeoutMillis)
                if (n == -1) break
                md.update(buf, 0, n)
                got += n
                if (slowReader && got % (256 * 1024) < n) Thread.sleep(20)
            }
            conn.close()
            assertEquals(bytes, got, "byte count")
            assertEquals(expectedHash(bytes), md.digest().toHex(), "content")
            return got to server
        } finally {
            server.stop()
            stack.close()
            toClient.close()
        }
    }

    private fun expectedHash(bytes: Long): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        var off = 0L
        while (off < bytes) {
            val n = minOf(buf.size.toLong(), bytes - off).toInt()
            for (i in 0 until n) buf[i] = TestTcpServer.patternByte(off + i)
            md.update(buf, 0, n)
            off += n
        }
        return md.digest().toHex()
    }

    @Test
    fun cleanLink() {
        download(seed = 1, bytes = 8L * 1024 * 1024)
    }

    @Test
    fun lossyLink() {
        val (_, server) = download(seed = 2, bytes = 3L * 1024 * 1024, loss = 0.05)
        assertTrue(server.retransmits > 0, "the test should have forced retransmits")
    }

    @Test
    fun sackTellsTheServerExactlyWhatArrived() {
        // Lose one segment once. Our ACKs should then carry a SACK block
        // that starts right after the hole.
        val segment = 1380L
        val hole = 20 * segment
        val (_, server) = download(seed = 13, bytes = 1L * 1024 * 1024, sack = true, dropToClient = { offset, again ->
            offset == hole && !again
        })
        assertTrue(server.sackOn, "SACK should be agreed in the handshake")
        assertTrue(server.sackBlocksSeen.any { it.first == hole + segment }, "a SACK block should start after the hole: ${server.sackBlocksSeen.take(5)}")
        assertTrue(server.sackBlocksSeen.all { it.first > hole && it.second > it.first }, "no block should cover the hole")
    }

    @Test
    fun duplicatesAreReportedWithDsack() {
        val (_, server) = download(seed = 15, bytes = 1L * 1024 * 1024, duplicate = 0.2, sack = true)
        assertTrue(server.duplicatesReported > 0, "duplicate segments should come back as D-SACK blocks")
    }

    @Test
    fun sackIsOffWhenTheServerDoesNotOfferIt() {
        val segment = 1380L
        val (_, server) = download(seed = 14, bytes = 512L * 1024, dropToClient = { offset, again ->
            offset == 10 * segment && !again
        })
        assertTrue(!server.sackOn)
        assertTrue(server.sackBlocksSeen.isEmpty())
    }

    @Test
    fun lossyLinkWithSack() {
        val (_, server) = download(seed = 2, bytes = 3L * 1024 * 1024, loss = 0.05, sack = true)
        assertTrue(server.retransmits > 0, "the test should have forced retransmits")
        assertTrue(server.sackBlocksSeen.isNotEmpty(), "losses should have produced SACK blocks")
    }

    @Test
    fun everythingAtOnceWithSack() {
        for (seed in 20L..22L) {
            download(seed, bytes = 1L * 1024 * 1024, loss = 0.03, duplicate = 0.05, corrupt = 0.02, jitterMillis = 10, sack = true)
        }
    }

    @Test
    fun reorderingLink() {
        download(seed = 3, bytes = 3L * 1024 * 1024, jitterMillis = 15)
    }

    @Test
    fun duplicatingLink() {
        download(seed = 4, bytes = 3L * 1024 * 1024, duplicate = 0.2)
    }

    @Test
    fun corruptingLinkIsCaughtByChecksums() {
        download(seed = 5, bytes = 2L * 1024 * 1024, corrupt = 0.05)
    }

    @Test
    fun everythingAtOnce() {
        for (seed in 10L..12L) {
            download(seed, bytes = 1L * 1024 * 1024, loss = 0.03, duplicate = 0.05, corrupt = 0.02, jitterMillis = 10)
        }
    }

    @Test
    fun slowReaderFillsTheWindowAndRecovers() {
        // A 64 KiB window and a reader that keeps pausing: the server must
        // stop at a zero window and carry on once we read again.
        download(seed = 6, bytes = 4L * 1024 * 1024, receiveWindow = 64 * 1024, slowReader = true)
    }

    @Test
    fun closingWithUnreadDataResetsTheServer() {
        val stack = NetStack(clientIp, 1420)
        val server = TestTcpServer(serverIp, 80, 50L * 1024 * 1024)
        val toServer = SimulatedLink(7, deliverTo = { server.onPacket(it) })
        val toClient = SimulatedLink(8, deliverTo = { stack.deliver(it) })
        stack.link = toServer
        server.link = toClient
        try {
            val conn = stack.connectTcp(serverIp, 80, 20_000)
            val request = "GET /big\r\n".toByteArray()
            conn.write(request, 0, request.size)
            val buf = ByteArray(64 * 1024)
            var got = 0
            while (got < 1024 * 1024) got += conn.read(buf, 0, buf.size, 10_000)
            conn.close()
            val deadline = System.currentTimeMillis() + 5_000
            while (!server.resetReceived && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertTrue(server.resetReceived, "server should see a reset when we close mid-download")
        } finally {
            server.stop()
            stack.close()
            toClient.close()
        }
    }

    @Test
    fun connectToNobodyTimesOut() {
        val stack = NetStack(clientIp, 1420)
        stack.link = SimulatedLink(9, loss = 1.0, deliverTo = {})
        try {
            val started = System.currentTimeMillis()
            kotlin.test.assertFailsWith<java.net.SocketTimeoutException> { stack.connectTcp(serverIp, 80, 1_500) }
            assertTrue(System.currentTimeMillis() - started < 4_000)
        } finally {
            stack.close()
        }
    }
}
