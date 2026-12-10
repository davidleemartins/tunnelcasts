package com.jomurgel.pocketcasts.tunnel

import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

/**
 * Looks names up with the config's DNS servers, over UDP inside the tunnel,
 * so the normal connection never sees which hosts a tunneled download asks
 * for. IPv4 (A records) only, since the tunnel only carries IPv4.
 */
internal class TunnelDns(
    private val stack: NetStack,
    private val servers: List<Ipv4>,
) : okhttp3.Dns {
    private val cache = ConcurrentHashMap<String, List<InetAddress>>()

    override fun lookup(hostname: String): List<InetAddress> {
        Ipv4.parseOrNull(hostname)?.let { return listOf(InetAddress.getByAddress(hostname, it.toBytes())) }
        val name = hostname.trimEnd('.').lowercase()
        cache[name]?.let { return it }
        if (name.isEmpty() || name.length > 253) throw UnknownHostException(hostname)
        var lastError: IOException? = null
        for (attempt in 0 until ATTEMPTS) {
            val server = servers[attempt % servers.size]
            val id = WgCrypto.randomInt() and 0xffff
            val query = buildQuery(id, name)
            val answer = try {
                stack.udpExchange(server, 53, query, TIMEOUT_MILLIS) { readShortBe(it, 0) == id }
            } catch (e: SocketTimeoutException) {
                lastError = e
                continue
            }
            val addresses = parseAnswer(answer, hostname)
            cache[name] = addresses
            return addresses
        }
        throw UnknownHostException("No answer from the tunnel's DNS for $hostname").also { it.initCause(lastError) }
    }

    companion object {
        private const val ATTEMPTS = 4
        private const val TIMEOUT_MILLIS = 2_500L

        fun buildQuery(id: Int, name: String): ByteArray {
            val labels = name.split('.')
            val out = java.io.ByteArrayOutputStream()
            out.write(id ushr 8); out.write(id and 0xff)
            out.write(0x01); out.write(0x00) // recursion desired
            out.write(0); out.write(1) // one question
            repeat(6) { out.write(0) }
            for (label in labels) {
                val bytes = label.toByteArray(Charsets.US_ASCII)
                if (bytes.isEmpty() || bytes.size > 63) throw UnknownHostException(name)
                out.write(bytes.size)
                out.write(bytes)
            }
            out.write(0)
            out.write(0); out.write(1) // type A
            out.write(0); out.write(1) // class IN
            return out.toByteArray()
        }

        /** The A records in a response. Throws UnknownHostException if there are none. */
        fun parseAnswer(msg: ByteArray, hostname: String): List<InetAddress> {
            if (msg.size < 12) throw UnknownHostException(hostname)
            val flags = readShortBe(msg, 2)
            if (flags and 0x8000 == 0) throw UnknownHostException(hostname)
            val rcode = flags and 0x0f
            if (rcode != 0) throw UnknownHostException("$hostname (DNS error $rcode)")
            val questions = readShortBe(msg, 4)
            val answers = readShortBe(msg, 6)
            var pos = 12
            repeat(questions) { pos = skipName(msg, pos) + 4 }
            val out = ArrayList<InetAddress>()
            repeat(answers) {
                pos = skipName(msg, pos)
                if (pos + 10 > msg.size) throw UnknownHostException(hostname)
                val type = readShortBe(msg, pos)
                val cls = readShortBe(msg, pos + 2)
                val rdLength = readShortBe(msg, pos + 8)
                pos += 10
                if (pos + rdLength > msg.size) throw UnknownHostException(hostname)
                if (type == 1 && cls == 1 && rdLength == 4) {
                    out += InetAddress.getByAddress(hostname, msg.copyOfRange(pos, pos + 4))
                }
                pos += rdLength
            }
            if (out.isEmpty()) throw UnknownHostException("$hostname has no IPv4 address")
            return out
        }

        private fun skipName(msg: ByteArray, start: Int): Int {
            var pos = start
            while (true) {
                if (pos >= msg.size) throw UnknownHostException("bad DNS name")
                val len = msg[pos].toInt() and 0xff
                when {
                    len == 0 -> return pos + 1
                    len and 0xc0 == 0xc0 -> return pos + 2
                    len and 0xc0 != 0 -> throw UnknownHostException("bad DNS name")
                    else -> pos += 1 + len
                }
            }
        }
    }
}
