package com.jomurgel.pocketcasts.tunnel

import java.net.UnknownHostException
import java.util.Base64
import java.util.Collections
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Throws broken input at everything that reads data from the network or from an upload: the
 * config parser, the IP and TCP code, the DNS reader, the WireGuard handshake, and the small
 * readers for the ad check and resumed downloads. Each one has to turn bad input away the way
 * it's meant to (dropping it, or its own exception), never crash with something else.
 *
 * The inputs come from a seeded random source, so a failure can be repeated. FUZZ_ROUNDS
 * makes the run longer (CI sets it; the default keeps a local test run quick).
 */
class FuzzTest {
    private val rounds = System.getenv("FUZZ_ROUNDS")?.toIntOrNull() ?: 2_000

    /** Small, typical changes: flip bits, change bytes, cut short, grow, repeat a piece. */
    private fun mutate(random: Random, input: ByteArray, keepFirst: Int = 0): ByteArray {
        var b = input.copyOf()
        repeat(1 + random.nextInt(4)) {
            if (b.size <= keepFirst) return b
            val i = keepFirst + random.nextInt(b.size - keepFirst)
            when (random.nextInt(7)) {
                0 -> b[i] = (b[i].toInt() xor (1 shl random.nextInt(8))).toByte()
                1 -> b[i] = random.nextInt(256).toByte()
                2 -> b[i] = listOf(0, 1, 0x7f, 0x80, 0xff)[random.nextInt(5)].toByte()
                3 -> b = b.copyOf(i)
                4 -> b = b + ByteArray(1 + random.nextInt(64)).also(random::nextBytes)
                5 -> {
                    val n = minOf(1 + random.nextInt(8), b.size - i)
                    b = b.copyOfRange(0, i + n) + b.copyOfRange(i, b.size)
                }
                else -> {
                    val n = minOf(1 + random.nextInt(8), b.size - i)
                    val j = keepFirst + random.nextInt(b.size - keepFirst)
                    for (k in 0 until minOf(n, b.size - j)) b[j + k] = b[i + k]
                }
            }
        }
        return b
    }

    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)

    @Test
    fun configParserOnlyEverRejectsWithItsOwnError() {
        val random = Random(101)
        val key = WgCrypto.generatePrivateKey()
        val good = """
            [Interface]
            PrivateKey = ${b64(key)}
            Address = 100.64.12.34/32
            DNS = 10.255.255.1
            MTU = 1420

            [Peer]
            PublicKey = ${b64(WgCrypto.publicKey(WgCrypto.generatePrivateKey()))}
            PresharedKey = ${b64(WgCrypto.randomBytes(32))}
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = server.example.net:443
            PersistentKeepalive = 25
        """.trimIndent().toByteArray()
        val keyText = b64(key)
        var parsed = 0
        repeat(rounds * 5) {
            val text = String(mutate(random, good), Charsets.UTF_8)
            try {
                WgConfigParser.parse(text).wipe()
                parsed++
            } catch (e: WgConfigException) {
                // The error must never carry the key, even from a mangled file.
                if (e.message?.contains(keyText.take(12)) == true) fail("error message holds key text: ${e.message}")
            } catch (e: Throwable) {
                fail("config parser threw ${e::class.simpleName} for a mangled file", e)
            }
        }
        assertTrue(parsed > 0, "some small changes should still parse")
    }

    @Test
    fun ipLayerDropsAnythingBroken() {
        val random = Random(202)
        val stack = NetStack(client, 1420)
        stack.link = object : PacketLink {
            override fun send(packet: ByteArray) {}
            override fun close() {}
        }
        try {
            val udp = ipPacket(server, client, NetStack.PROTO_UDP, udpSegment(53, 40_000, ByteArray(40).also(random::nextBytes)))
            val tcp = ipPacket(server, client, NetStack.PROTO_TCP, ByteArray(20).also { writeShortBe(it, 0, 80); writeShortBe(it, 2, 40_001); it[12] = 0x50 })
            repeat(rounds * 10) {
                val packet = when (random.nextInt(3)) {
                    0 -> ByteArray(random.nextInt(80)).also(random::nextBytes)
                    1 -> mutate(random, udp)
                    else -> mutate(random, tcp)
                }
                try {
                    stack.deliver(packet)
                } catch (e: Throwable) {
                    fail("NetStack.deliver threw ${e::class.simpleName}", e)
                }
            }
        } finally {
            stack.close()
        }
    }

    @Test
    fun tcpSurvivesMangledSegmentsInTheMiddleOfADownload() {
        // One download per 2,000 rounds, each with its own seed, up to ten. A forged segment
        // can legitimately end a download early: one longer than the segment it copies puts
        // its extra bytes into the stream, and after that the two sides no longer agree.
        // A forged reset at exactly the next expected byte ends it too, as it should. (Inside
        // the tunnel only the VPN server could send either, and TLS would catch the damage.)
        // So a download may stop early, even before any data, and more seeds run until
        // enough went in. What may never happen is the stack throwing.
        val planned = (rounds / 2_000).coerceIn(1, 10)
        var total = 0L
        var seed = 0
        while (seed < planned || (total <= 500L * planned && seed < planned + 10)) {
            total += mangledDownload(303L + seed)
            seed++
        }
        assertTrue(total > 500L * planned, "enough mangled segments went in ($total over $seed downloads)")
    }

    /** One download with mangled segments mixed in. Returns how many went in. */
    private fun mangledDownload(seed: Long): Long {
        // A real download from the test server, with a stream of mangled copies of the
        // server's own segments mixed in. Their checksums are fixed up so they get past
        // the IP layer into TCP, the way a broken or hostile server's packets would.
        val random = Random(seed)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val bytes = 4L * 1024 * 1024
        val stack = NetStack(client, 1420)
        val tcpServer = TestTcpServer(server, 80, bytes, sack = true)
        val injected = java.util.concurrent.atomic.AtomicLong()
        fun safeDeliver(p: ByteArray) {
            try {
                stack.deliver(p)
            } catch (e: Throwable) {
                errors += e
            }
        }
        val toServer = SimulatedLink(seed * 7 + 1, deliverTo = { tcpServer.onPacket(it) })
        val toClient = SimulatedLink(seed * 7 + 2, deliverTo = { p ->
            safeDeliver(p)
            if (synchronized(random) { random.nextDouble() } < 0.5) {
                val bad = synchronized(random) { mangleTcp(random, p) }
                if (bad != null) {
                    injected.incrementAndGet()
                    safeDeliver(bad)
                }
            }
        })
        stack.link = toServer
        tcpServer.link = toClient
        var got = 0L
        var ended = "finished"
        try {
            val conn = stack.connectTcp(server, 80, 20_000)
            val request = "GET /file\r\n".toByteArray()
            conn.write(request, 0, request.size)
            val buf = ByteArray(32 * 1024)
            try {
                while (true) {
                    val n = conn.read(buf, 0, buf.size, 10_000)
                    if (n == -1) break
                    got += n
                }
            } catch (e: java.io.IOException) {
                // A forged reset or FIN that lands exactly in the window can end a connection;
                // inside the tunnel only the VPN server could send one. Ending is fine, crashing isn't.
                ended = e::class.simpleName ?: "IOException"
            }
            conn.close()
        } finally {
            tcpServer.stop()
            stack.close()
            toServer.close()
            toClient.close()
        }
        if (errors.isNotEmpty()) fail("TCP threw ${errors.first()::class.simpleName} on a mangled segment", errors.first())
        println("tcp fuzz seed $seed: ${injected.get()} mangled segments, $got of $bytes bytes, $ended")
        return injected.get()
    }

    /** A copy of [p] with its TCP header or options changed and checksums made valid again. */
    private fun mangleTcp(random: Random, p: ByteArray): ByteArray? {
        if (p.size < 40 || p[9].toInt() != NetStack.PROTO_TCP) return null
        val ihl = (p[0].toInt() and 0x0f) * 4
        // Keep the IP header and the ports, so it reaches the connection.
        var b = mutate(random, p, keepFirst = ihl + 4)
        if (b.size < ihl + 20) b = b.copyOf(ihl + 20)
        writeShortBe(b, 2, b.size)
        writeShortBe(b, 10, 0)
        writeShortBe(b, 10, NetStack.internetChecksum(b, 0, ihl))
        writeShortBe(b, ihl + 16, 0)
        writeShortBe(b, ihl + 16, NetStack.transportChecksum(server, client, NetStack.PROTO_TCP, b, ihl, b.size - ihl))
        return b
    }

    @Test
    fun dnsReaderOnlyEverSaysNotFound() {
        val random = Random(404)
        val query = TunnelDns.buildQuery(0x1234, "media.example.com")
        // A real-looking answer: the question echoed, then one A record by compression pointer.
        val answer = query.copyOf().also {
            writeShortBe(it, 2, 0x8180)
            writeShortBe(it, 6, 1)
        } + byteArrayOf(0xc0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 93.toByte(), 184.toByte(), 216.toByte(), 34)
        assertEquals(1, TunnelDns.parseAnswer(answer, "media.example.com").size)
        repeat(rounds * 10) {
            val msg = if (random.nextInt(4) == 0) ByteArray(random.nextInt(600)).also(random::nextBytes) else mutate(random, answer)
            try {
                TunnelDns.parseAnswer(msg, "media.example.com")
            } catch (_: UnknownHostException) {
            } catch (e: Throwable) {
                fail("DNS reader threw ${e::class.simpleName}", e)
            }
        }
    }

    @Test
    fun handshakeOnlyEverRejectsWithAProtocolError() {
        val random = Random(505)
        val ourPrivate = WgCrypto.generatePrivateKey()
        val ourPublic = WgCrypto.publicKey(ourPrivate)
        val responder = TestResponder(presharedKey = WgCrypto.randomBytes(32))
        val cookies = WgCookieState(responder.staticPublic).also { it.setOwnPublic(ourPublic) }
        fun attempt(): Triple<WgHandshake, ByteArray, ByteArray> {
            val hs = WgHandshake(ourPrivate, ourPublic, responder.staticPublic, responder.presharedKey, 7, cookies)
            val (response, rSend, _) = responder.respond(hs.initiation())
            return Triple(hs, response, rSend)
        }

        // Cookie replies first, against the latest initiation's mac1.
        val forCookie = WgHandshake(ourPrivate, ourPublic, responder.staticPublic, responder.presharedKey, 9, cookies)
        val (cookieReply, _) = responder.cookieReply(forCookie.initiation())
        assertTrue(cookies.consumeCookieReply(cookieReply, cookieReply.size), "the real cookie reply still works")

        var (hs, response, rSend) = attempt()
        repeat(rounds) {
            val bad = mutate(random, response)
            val outcome = try {
                hs.consumeResponse(bad, bad.size)
                null
            } catch (e: WgProtocolException) {
                e
            } catch (e: Throwable) {
                fail("consumeResponse threw ${e::class.simpleName}", e)
            }
            if (outcome == null) {
                // The only part an initiator doesn't check is mac2 (bytes 76 to 91), which only a
                // peer under load uses. Anything else that changed must have been refused.
                val sameOutsideMac2 = bad.size == response.size &&
                    (0 until 76).all { bad[it] == response[it] }
                if (!sameOutsideMac2) fail("a changed handshake response was accepted")
                attempt().let { hs = it.first; response = it.second; rSend = it.third }
            }
        }
        repeat(rounds) {
            val badCookie = mutate(random, cookieReply)
            val ok = try {
                cookies.consumeCookieReply(badCookie, badCookie.size)
            } catch (_: WgProtocolException) {
                false
            } catch (e: Throwable) {
                fail("consumeCookieReply threw ${e::class.simpleName}", e)
            }
            if (ok && !badCookie.contentEquals(cookieReply)) fail("a changed cookie reply was accepted")
        }
        // After all that, the real response still works.
        assertEquals(rSend.toList(), hs.consumeResponse(response, response.size).receiveKey.toList())
    }

    @Test
    fun smallReadersNeverThrow() {
        val random = Random(606)
        val ranges = listOf("bytes 100-199/200", "bytes 0-0/*", "bytes 5-4/10", "bytes */10", "items 1-2/3")
        val records = listOf(AdCheckRecord(AdResult.HAS_ADS, 70_000, 60_000).encode(), AdCheckRecord(AdResult.NOT_CHECKED, reason = "x").encode())
        val json = """{"response":{"episode":{"episode_id":42,"duration":3600000}}}"""
        repeat(rounds * 5) {
            val range = String(mutate(random, ranges[random.nextInt(ranges.size)].toByteArray()), Charsets.UTF_8)
            DownloadState.parseContentRange(range)?.let { (start, total) ->
                assertTrue(start >= 0 && (total == null || total >= 0), "range $range")
            }
            AdCheckRecord.decode(String(mutate(random, records[random.nextInt(records.size)].toByteArray()), Charsets.UTF_8))
            DownloadState.strongEtag(String(mutate(random, "\"abc-123\"".toByteArray()), Charsets.UTF_8))
            AdCheck.spreakerEpisodeId(String(mutate(random, "https://api.spreaker.com/v2/episodes/42/download.mp3".toByteArray()), Charsets.UTF_8))
                ?.let { id -> assertTrue(id.all(Char::isDigit), "episode id $id") }
            val body = String(mutate(random, json.toByteArray()), Charsets.UTF_8)
            try {
                AdCheck.parseListedDuration(body)?.let { assertTrue(it > 0) }
            } catch (_: kotlinx.serialization.SerializationException) {
                // Not JSON at all: the ad check catches this and marks "not checked".
            } catch (_: IllegalArgumentException) {
                // kotlinx.serialization's other way of saying the same.
            } catch (e: Throwable) {
                fail("parseListedDuration threw ${e::class.simpleName}", e)
            }
        }
    }

    private val client = Ipv4.parseOrNull("10.9.0.2")!!
    private val server = Ipv4.parseOrNull("10.9.0.1")!!

    private fun udpSegment(srcPort: Int, dstPort: Int, payload: ByteArray): ByteArray {
        val seg = ByteArray(8 + payload.size)
        writeShortBe(seg, 0, srcPort)
        writeShortBe(seg, 2, dstPort)
        writeShortBe(seg, 4, seg.size)
        System.arraycopy(payload, 0, seg, 8, payload.size)
        return seg
    }

    private fun ipPacket(src: Ipv4, dst: Ipv4, protocol: Int, segment: ByteArray): ByteArray {
        val p = ByteArray(20 + segment.size)
        p[0] = 0x45
        writeShortBe(p, 2, p.size)
        p[8] = 64
        p[9] = protocol.toByte()
        writeIntBe(p, 12, src.bits)
        writeIntBe(p, 16, dst.bits)
        writeShortBe(p, 10, NetStack.internetChecksum(p, 0, 20))
        System.arraycopy(segment, 0, p, 20, segment.size)
        val sumAt = if (protocol == NetStack.PROTO_TCP) 16 else 6
        writeShortBe(p, 20 + sumAt, NetStack.transportChecksum(src, dst, protocol, p, 20, segment.size))
        return p
    }

}
