package com.jomurgel.pocketcasts.tunnel.harness

import com.jomurgel.pocketcasts.tunnel.Ipv4
import com.jomurgel.pocketcasts.tunnel.Tunnel
import com.jomurgel.pocketcasts.tunnel.TunnelBusyException
import com.jomurgel.pocketcasts.tunnel.TunnelSession
import com.jomurgel.pocketcasts.tunnel.TunnelDownloadException
import com.jomurgel.pocketcasts.tunnel.TunnelDownloader
import com.jomurgel.pocketcasts.tunnel.WgConfigParser
import com.jomurgel.pocketcasts.tunnel.WgCrypto
import com.jomurgel.pocketcasts.tunnel.WgPacketCipher
import com.jomurgel.pocketcasts.tunnel.WgTunnel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/**
 * Command-line checks against a real WireGuard peer. The CI workflow makes a
 * throwaway peer and config for each run; nothing here holds a key.
 *
 *   ping --conf FILE --target IP --seconds N
 *       Handshakes, then sends one ICMP echo a second and expects every reply.
 *       With N over 180 it also checks that the session rekeyed.
 *
 *   fetch --conf FILE --url URL --out FILE [--sha256 HEX]
 *       Downloads through the tunnel, checks the hash, prints the speed.
 *
 *   probe --conf FILE [--url URL]
 *       Prints what the probe page says about where we appear to be.
 *
 *   cancel --conf FILE --url URL --out FILE --after BYTES
 *       Starts a download, cancels it after BYTES, and checks it stopped
 *       promptly and left the file short.
 *
 *   route --conf FILE|none --setting on|off --url URL --out FILE [--sha256 HEX] [--expect-fail TEXT]
 *       Runs the app's per-show routing (TunnelDownloader) for one episode.
 *       With the setting on it must download through the tunnel, or, with
 *       --expect-fail, fail with a message containing TEXT and write nothing.
 *       With it off it must leave the download alone. "none" means no config.
 *
 *   resume --conf FILE --url URL --out FILE --break-at BYTES [--sha256 HEX]
 *       Downloads through the tunnel and kills the WireGuard session once
 *       BYTES have arrived. The download has to carry on from where it broke
 *       in a new session, not start over, and the hash has to match.
 *
 *   overlap --conf FILE --url URL --small URL --out FILE --guard on|off [--sha256 HEX]
 *       Starts a download and, 5 MB in, asks for SMALL in a second session,
 *       the way "Test tunnel" would. With the guard on, the second request
 *       must be refused at once and the download must finish untouched. With
 *       it off, the second session opens anyway (same key), and this prints
 *       what happened to both. That run is a report, not a pass or fail.
 *
 *   crypto [--seconds N]
 *       Measures how fast this machine encrypts and decrypts full-size tunnel
 *       packets with a throwaway key, the way the tunnel does it, and the
 *       older one-shot way (a new cipher per packet) for comparison.
 */
fun main(args: Array<String>) {
    val opts = args.drop(1).chunked(2).associate { it[0].removePrefix("--") to it.getOrElse(1) { "" } }
    val code = when (args.firstOrNull()) {
        "ping" -> ping(opts)
        "fetch" -> fetch(opts)
        "probe" -> probe(opts)
        "cancel" -> cancel(opts)
        "route" -> route(opts)
        "crypto" -> crypto(opts)
        "resume" -> resume(opts)
        "overlap" -> overlap(opts)
        else -> {
            System.err.println("usage: ping|fetch|probe|cancel|route|crypto (see Harness.kt)")
            2
        }
    }
    exitProcess(code)
}

private fun crypto(opts: Map<String, String>): Int {
    val seconds = opts["seconds"]?.toDouble() ?: 3.0
    val key = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
    val packet = ByteArray(1420) { it.toByte() } // a full-size packet at our MTU
    val sealer = WgPacketCipher(key, encrypt = true)
    val opener = WgPacketCipher(key, encrypt = false)
    val sealed = ByteArray(packet.size + 16)
    sealer.seal(0, packet, 0, packet.size, 0, sealed, 0)

    // Runs [op] for the time given (after a warm-up for the JIT) and returns Mbit/s of packet data.
    fun rate(op: (Long) -> Unit): Double {
        var counter = 1L
        val warmUntil = System.nanoTime() + 1_000_000_000L
        while (System.nanoTime() < warmUntil) op(counter++)
        val start = System.nanoTime()
        val end = start + (seconds * 1e9).toLong()
        var n = 0L
        while (System.nanoTime() < end) {
            repeat(64) { op(counter++) }
            n += 64
        }
        return n * packet.size * 8 / ((System.nanoTime() - start) / 1e9) / 1e6
    }

    val out = ByteArray(sealed.size)
    val seal = rate { c -> sealer.seal(c, packet, 0, packet.size, 0, out, 0) }
    val open = rate { _ -> opener.open(0, sealed, 0, sealed.size) }
    val oneShotSeal = rate { c -> WgCrypto.aeadSeal(key, c, packet.copyOf(), ByteArray(0)) }
    val oneShotOpen = rate { _ -> WgCrypto.aeadOpen(key, 0, sealed, 0, sealed.size, ByteArray(0)) }
    key.fill(0)
    sealer.wipe()
    opener.wipe()
    println(
        "RESULT packet_bytes=${packet.size} seal_mbit_s=%.0f open_mbit_s=%.0f one_shot_seal_mbit_s=%.0f one_shot_open_mbit_s=%.0f"
            .format(seal, open, oneShotSeal, oneShotOpen),
    )
    return 0
}

private fun ping(opts: Map<String, String>): Int {
    val config = WgConfigParser.parse(File(opts.getValue("conf")).readText())
    val target = Ipv4.parseOrNull(opts.getValue("target")) ?: error("bad target")
    val seconds = opts["seconds"]?.toInt() ?: 10
    val replies = ConcurrentHashMap<Int, Long>()
    val sent = AtomicInteger()
    val source = config.address
    val tunnel = WgTunnel(
        config,
        onPacket = { packet ->
            val echo = Icmp.parseEchoReply(packet)
            if (echo != null) replies.putIfAbsent(echo, System.nanoTime())
        },
        log = { println("[wg] $it") },
    )
    config.wipe()
    val started = System.nanoTime()
    tunnel.start()
    println("first handshake after ${(System.nanoTime() - started) / 1_000_000} ms")

    var missed = 0
    var longestGapSeconds = 0
    var gap = 0
    for (seq in 0 until seconds) {
        val due = started + seq * 1_000_000_000L
        val wait = (due - System.nanoTime()) / 1_000_000
        if (wait > 0) Thread.sleep(wait)
        tunnel.send(Icmp.echoRequest(source, target, seq))
        sent.incrementAndGet()
        Thread.sleep(0)
        // Give each echo up to 3 s before counting it as lost.
        if (seq >= 3) {
            val checked = seq - 3
            if (replies.containsKey(checked)) {
                gap = 0
            } else {
                missed++
                gap++
                longestGapSeconds = maxOf(longestGapSeconds, gap)
                println("no reply to echo $checked")
            }
        }
        if (seq % 30 == 0) println("t=${seq}s sent=${sent.get()} replies=${replies.size} handshakes=${tunnel.handshakes}")
    }
    Thread.sleep(3_000)
    for (checked in maxOf(0, seconds - 3) until seconds) if (!replies.containsKey(checked)) missed++
    val handshakes = tunnel.handshakes
    tunnel.close()

    println("RESULT sent=${sent.get()} replies=${replies.size} missed=$missed longest_gap_s=$longestGapSeconds handshakes=$handshakes")
    var ok = true
    // One lost echo in a long run can be the network; a run of them means the session broke.
    if (missed > maxOf(1, seconds / 100) || longestGapSeconds > 2) {
        println("FAIL: too many echoes lost")
        ok = false
    }
    val expectedHandshakes = 1 + (seconds - 5) / 120
    if (handshakes < expectedHandshakes) {
        println("FAIL: expected at least $expectedHandshakes handshakes (rekey every 120 s), saw $handshakes")
        ok = false
    }
    return if (ok) 0 else 1
}

private fun loadConfig(opts: Map<String, String>) = WgConfigParser.parse(File(opts.getValue("conf")).readText())

private val logLine: (String) -> Unit = { println("[wg] $it") }

private fun fetch(opts: Map<String, String>): Int {
    val config = loadConfig(opts)
    val out = File(opts.getValue("out"))
    val started = System.nanoTime()
    var lastReport = 0L
    var chain = emptyList<String>()
    val bytes = runBlocking {
        Tunnel.fetch(config, opts.getValue("url"), out, logLine, onAddresses = { chain = it }) { done, total ->
            if (done - lastReport >= 10L * 1024 * 1024) {
                lastReport = done
                println("  ${done / (1024 * 1024)} MiB of ${total?.let { it / (1024 * 1024) } ?: "?"} MiB")
            }
        }
    }
    val seconds = (System.nanoTime() - started) / 1e9
    val mbps = bytes * 8 / seconds / 1e6
    val hash = sha256(out)
    // The redirect chain the ad check reads, final address first. Test addresses only.
    println("ADDRESSES ${chain.joinToString(" <- ")}")
    println("RESULT bytes=$bytes seconds=${"%.2f".format(seconds)} throughput_mbit_s=${"%.1f".format(mbps)} sha256=$hash")
    val expected = opts["sha256"]
    if (expected != null && !expected.equals(hash, ignoreCase = true)) {
        println("FAIL: hash mismatch")
        return 1
    }
    return 0
}

private fun route(opts: Map<String, String>): Int {
    val conf = opts.getValue("conf")
    val out = File(opts.getValue("out"))
    out.delete()
    var recorded: String? = null
    val downloader = TunnelDownloader(
        isTunneled = { opts.getValue("setting") == "on" },
        loadConfig = { if (conf == "none") null else WgConfigParser.parse(File(conf).readText()) },
        recordFailure = { _, message -> recorded = message },
        userAgent = "wg-harness",
    )
    val expectFail = opts["expect-fail"]
    val started = System.nanoTime()
    val outcome = runBlocking {
        try {
            if (downloader.downloadIfTunneled("episode", "show", opts.getValue("url"), out)) "tunnel" else "direct"
        } catch (e: TunnelDownloadException) {
            "failed: ${e.message}"
        }
    }
    val seconds = (System.nanoTime() - started) / 1e9
    println("RESULT route=$outcome seconds=${"%.2f".format(seconds)}")
    when {
        opts["setting"] == "off" -> {
            if (outcome != "direct" || out.exists()) return fail("expected the download to be left alone")
        }
        expectFail != null -> {
            if (!outcome.startsWith("failed: ") || !outcome.contains(expectFail)) return fail("expected a failure about \"$expectFail\"")
            if (recorded != outcome.removePrefix("failed: ")) return fail("the episode's message wasn't recorded")
            if (out.exists() && out.length() > 0) return fail("a failed download left data behind")
        }
        else -> {
            if (outcome != "tunnel") return fail("expected a download through the tunnel")
            val expected = opts["sha256"]
            if (expected != null && !expected.equals(sha256(out), ignoreCase = true)) return fail("hash mismatch")
        }
    }
    println("OK")
    return 0
}

private fun probe(opts: Map<String, String>): Int {
    val config = loadConfig(opts)
    val body = runBlocking { Tunnel.probe(config, opts["url"] ?: Tunnel.PROBE_URL, logLine) }
    println("RESULT probe body follows")
    println(body)
    return 0
}

private fun cancel(opts: Map<String, String>): Int {
    val config = loadConfig(opts)
    val out = File(opts.getValue("out"))
    val after = opts.getValue("after").toLong()
    var cancelledAt = 0L
    var finalBytes = 0L
    var outcome = "none"
    val elapsedMs = runBlocking {
        val reached = kotlinx.coroutines.CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            try {
                Tunnel.fetch(config, opts.getValue("url"), out, logLine) { done, _ ->
                    finalBytes = done
                    if (done >= after) reached.complete(Unit)
                }
                outcome = "finished"
            } catch (e: CancellationException) {
                outcome = "cancelled"
                throw e
            }
        }
        reached.await()
        cancelledAt = finalBytes
        val t0 = System.nanoTime()
        job.cancelAndJoin()
        (System.nanoTime() - t0) / 1_000_000
    }
    val onDisk = out.length()
    println("RESULT outcome=$outcome cancelled_at=$cancelledAt on_disk=$onDisk stop_ms=$elapsedMs")
    if (outcome != "cancelled") return fail("download wasn't cancelled")
    if (elapsedMs > 3_000) return fail("cancel took too long")
    if (onDisk > cancelledAt + 8L * 1024 * 1024) return fail("download kept going after cancel")
    return 0
}

private fun resume(opts: Map<String, String>): Int {
    val config = loadConfig(opts)
    val out = File(opts.getValue("out"))
    val breakAt = opts.getValue("break-at").toLong()
    var current: TunnelSession? = null
    var sessions = 0
    var broken = false
    var firstAfterBreak: Long? = null
    val lines = mutableListOf<String>()
    val started = System.nanoTime()
    val bytes = runBlocking {
        Tunnel.fetchResuming(
            opts.getValue("url"), out, { lines += it; logLine(it) }, "wg-harness", {},
            { done, _ ->
                if (broken && firstAfterBreak == null) firstAfterBreak = done
                if (!broken && done >= breakAt) {
                    broken = true
                    current?.close() // as if the network dropped
                }
            },
            pauseMs = 500,
        ) { block ->
            Tunnel.withSession(config, logLine) { s ->
                current = s
                sessions++
                block(s.client)
            }
        }
    }
    val seconds = (System.nanoTime() - started) / 1e9
    val hash = sha256(out)
    val continued = firstAfterBreak?.let { it > breakAt / 2 } == true
    println("RESULT bytes=$bytes seconds=${"%.2f".format(seconds)} sessions=$sessions first_after_break=${firstAfterBreak ?: "none"} continued=$continued sha256=$hash")
    if (!broken) return fail("the session was never broken")
    if (sessions != 2) return fail("expected exactly one resume, saw ${sessions - 1}")
    if (!continued) return fail("the download started over instead of carrying on")
    val expected = opts["sha256"]
    if (expected != null && !expected.equals(hash, ignoreCase = true)) return fail("hash mismatch")
    return 0
}

private fun overlap(opts: Map<String, String>): Int {
    val config = loadConfig(opts)
    val out = File(opts.getValue("out"))
    val guard = opts.getValue("guard") == "on"
    var second = "not tried"
    var downloadOutcome = "none"
    val resumes = AtomicInteger()
    val started = System.nanoTime()
    runBlocking {
        val reached = kotlinx.coroutines.CompletableDeferred<Unit>()
        val download = launch(Dispatchers.Default) {
            downloadOutcome = try {
                Tunnel.fetch(config, opts.getValue("url"), out, { line ->
                    if (line.startsWith("download broke")) resumes.incrementAndGet()
                    logLine(line)
                }) { done, _ -> if (done >= 5_000_000) reached.complete(Unit) }
                "finished"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "failed (${e::class.simpleName})"
            }
        }
        reached.await()
        val t0 = System.nanoTime()
        second = try {
            val body = if (guard) {
                Tunnel.probe(config, opts.getValue("small"), logLine)
            } else {
                // Straight to a second session, around the guard, as the app did before it.
                Tunnel.withSession(config, logLine) { s ->
                    s.client.newCall(okhttp3.Request.Builder().url(opts.getValue("small")).build()).execute().use { it.body.string() }
                }
            }
            "answered ${body.length} bytes"
        } catch (e: TunnelBusyException) {
            "refused (download running)"
        } catch (e: Exception) {
            "failed (${e::class.simpleName})"
        } + " after ${(System.nanoTime() - t0) / 1_000_000} ms"
        download.join()
    }
    val seconds = (System.nanoTime() - started) / 1e9
    val hash = if (out.exists()) sha256(out) else "none"
    val hashOk = opts["sha256"]?.equals(hash, ignoreCase = true) ?: true
    println("RESULT guard=${if (guard) "on" else "off"} second=\"$second\" download=$downloadOutcome resumes=${resumes.get()} seconds=${"%.2f".format(seconds)} hash_ok=$hashOk")
    if (!guard) return 0
    if (!second.startsWith("refused")) return fail("the second session wasn't refused")
    if (downloadOutcome != "finished" || resumes.get() != 0 || !hashOk) return fail("the download didn't finish cleanly")
    return 0
}

private fun fail(why: String): Int {
    println("FAIL: $why")
    return 1
}

private fun sha256(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n == -1) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

/** Just enough ICMP to ping through the tunnel. */
internal object Icmp {
    private const val ID = 0x7c43

    fun echoRequest(src: Ipv4, dst: Ipv4, seq: Int): ByteArray {
        val payload = ByteArray(56) { (it + seq).toByte() }
        val icmp = ByteArray(8 + payload.size)
        icmp[0] = 8
        icmp[4] = (ID ushr 8).toByte(); icmp[5] = ID.toByte()
        icmp[6] = (seq ushr 8).toByte(); icmp[7] = seq.toByte()
        System.arraycopy(payload, 0, icmp, 8, payload.size)
        val c = checksum(icmp, 0, icmp.size)
        icmp[2] = (c ushr 8).toByte(); icmp[3] = c.toByte()
        val ip = ByteArray(20 + icmp.size)
        ip[0] = 0x45
        ip[2] = (ip.size ushr 8).toByte(); ip[3] = ip.size.toByte()
        ip[4] = (seq ushr 8).toByte(); ip[5] = seq.toByte()
        ip[8] = 64
        ip[9] = 1
        System.arraycopy(src.toBytes(), 0, ip, 12, 4)
        System.arraycopy(dst.toBytes(), 0, ip, 16, 4)
        val h = checksum(ip, 0, 20)
        ip[10] = (h ushr 8).toByte(); ip[11] = h.toByte()
        System.arraycopy(icmp, 0, ip, 20, icmp.size)
        return ip
    }

    /** The sequence number of an echo reply to us, or null for anything else. */
    fun parseEchoReply(p: ByteArray): Int? {
        if (p.size < 28 || p[9].toInt() != 1) return null
        val ihl = (p[0].toInt() and 0x0f) * 4
        // The tunnel may hand over WireGuard's zero padding; the IP length says where the packet ends.
        val total = ((p[2].toInt() and 0xff) shl 8) or (p[3].toInt() and 0xff)
        if (total > p.size || total < ihl + 8 || p[ihl].toInt() != 0) return null
        if (checksum(p, ihl, total - ihl) != 0) return null
        val id = ((p[ihl + 4].toInt() and 0xff) shl 8) or (p[ihl + 5].toInt() and 0xff)
        if (id != ID) return null
        return ((p[ihl + 6].toInt() and 0xff) shl 8) or (p[ihl + 7].toInt() and 0xff)
    }

    fun checksum(b: ByteArray, off: Int, len: Int): Int {
        var sum = 0L
        var i = 0
        while (i + 1 < len) {
            sum += ((b[off + i].toInt() and 0xff) shl 8) or (b[off + i + 1].toInt() and 0xff)
            i += 2
        }
        if (i < len) sum += (b[off + i].toInt() and 0xff) shl 8
        while (sum ushr 16 != 0L) sum = (sum and 0xffff) + (sum ushr 16)
        return (sum.inv() and 0xffff).toInt()
    }
}
