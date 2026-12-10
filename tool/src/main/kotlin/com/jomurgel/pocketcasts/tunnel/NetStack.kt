package com.jomurgel.pocketcasts.tunnel

import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A tiny IPv4 host: just enough to be a TCP client and send DNS queries over
 * UDP, all inside the tunnel. Packets from the link arrive on [deliver].
 */
internal class NetStack(
    val address: Ipv4,
    mtu: Int,
    private val log: (String) -> Unit = {},
) : Closeable {
    lateinit var link: PacketLink

    /** Largest TCP payload that fits the tunnel's MTU without fragmenting. */
    val mss = mtu - 40

    /**
     * Most unread bytes each TCP connection will accept. Kept within what the
     * UDP socket can buffer, so a full window arriving at once isn't dropped
     * by the OS before we decrypt it.
     */
    @Volatile
    var receiveWindow = TcpConnection.RECEIVE_BUFFER

    private val tcp = ConcurrentHashMap<Int, TcpConnection>()
    private val udp = ConcurrentHashMap<Int, LinkedBlockingQueue<UdpDatagram>>()
    private val ipId = AtomicInteger(WgCrypto.randomInt())
    private val timer: Thread

    @Volatile
    private var closed = false

    init {
        timer = Thread({
            while (!closed) {
                try {
                    Thread.sleep(TIMER_MILLIS)
                } catch (e: InterruptedException) {
                    break
                }
                val now = System.nanoTime()
                for (c in tcp.values) {
                    try {
                        c.onTimer(now)
                    } catch (e: IOException) {
                        c.fail(e)
                    }
                    if (c.isFinished(now)) tcp.remove(c.localPort, c)
                }
            }
        }, "tunnel-tcp-timer").apply {
            isDaemon = true
            start()
        }
    }

    /** Opens a TCP connection to [remote]:[port] through the tunnel. */
    fun connectTcp(remote: Ipv4, port: Int, timeoutMillis: Int): TcpConnection {
        if (closed) throw IOException("tunnel closed")
        val local = freePort { tcp.containsKey(it) }
        val conn = TcpConnection(this, local, remote, port, mss, receiveWindow)
        tcp[local] = conn
        try {
            conn.connect(timeoutMillis)
        } catch (e: IOException) {
            tcp.remove(local, conn)
            throw e
        }
        return conn
    }

    /** Sends one UDP datagram and waits for an answer from [remote]:[port] to the same local port. */
    fun udpExchange(remote: Ipv4, port: Int, payload: ByteArray, timeoutMillis: Long, accept: (ByteArray) -> Boolean): ByteArray {
        if (closed) throw IOException("tunnel closed")
        val queue = LinkedBlockingQueue<UdpDatagram>()
        val local = freePort { udp.putIfAbsent(it, queue) != null }
        try {
            sendUdp(local, remote, port, payload)
            val deadline = System.nanoTime() + timeoutMillis * 1_000_000
            while (true) {
                val left = deadline - System.nanoTime()
                if (left <= 0) throw SocketTimeoutException("no answer")
                val d = queue.poll(left, TimeUnit.NANOSECONDS) ?: throw SocketTimeoutException("no answer")
                if (d === CLOSED_MARKER) throw IOException("tunnel closed")
                if (d.source == remote && d.sourcePort == port && accept(d.payload)) return d.payload
            }
        } finally {
            udp.remove(local, queue)
        }
    }

    private fun freePort(taken: (Int) -> Boolean): Int {
        repeat(1000) {
            val p = EPHEMERAL_FIRST + ((WgCrypto.randomInt() and 0x7fffffff) % EPHEMERAL_COUNT)
            if (!taken(p)) return p
        }
        throw IOException("no free local port")
    }

    private fun sendUdp(localPort: Int, remote: Ipv4, remotePort: Int, payload: ByteArray) {
        val seg = ByteArray(8 + payload.size)
        writeShortBe(seg, 0, localPort)
        writeShortBe(seg, 2, remotePort)
        writeShortBe(seg, 4, seg.size)
        System.arraycopy(payload, 0, seg, 8, payload.size)
        val sum = transportChecksum(address, remote, PROTO_UDP, seg, 0, seg.size)
        writeShortBe(seg, 6, if (sum == 0) 0xffff else sum)
        sendIp(PROTO_UDP, remote, seg)
    }

    /** Wraps a transport segment in an IPv4 header and hands it to the link. */
    fun sendIp(protocol: Int, destination: Ipv4, segment: ByteArray, segOff: Int = 0, segLen: Int = segment.size) {
        if (closed) throw IOException("tunnel closed")
        val packet = ByteArray(20 + segLen)
        packet[0] = 0x45
        writeShortBe(packet, 2, packet.size)
        writeShortBe(packet, 4, ipId.incrementAndGet() and 0xffff)
        writeShortBe(packet, 6, 0x4000) // don't fragment
        packet[8] = 64
        packet[9] = protocol.toByte()
        writeIntBe(packet, 12, address.bits)
        writeIntBe(packet, 16, destination.bits)
        writeShortBe(packet, 10, internetChecksum(packet, 0, 20))
        System.arraycopy(segment, segOff, packet, 20, segLen)
        link.send(packet)
    }

    /** Called with each decrypted packet from the link. Anything unexpected is dropped. */
    fun deliver(packet: ByteArray) {
        if (closed || packet.size < 20) return
        if ((packet[0].toInt() ushr 4) != 4) return
        val ihl = (packet[0].toInt() and 0x0f) * 4
        val total = readShortBe(packet, 2)
        if (ihl < 20 || total < ihl || total > packet.size) return
        if (internetChecksum(packet, 0, ihl) != 0) return
        val fragment = readShortBe(packet, 6)
        if (fragment and 0x3fff != 0) return // fragments: we never ask for them
        if (readIntBe(packet, 16) != address.bits) return
        val source = Ipv4(readIntBe(packet, 12))
        val protocol = packet[9].toInt() and 0xff
        val len = total - ihl
        when (protocol) {
            PROTO_TCP -> {
                if (len < 20 || transportChecksum(source, address, PROTO_TCP, packet, ihl, len) != 0) return
                val dstPort = readShortBe(packet, ihl + 2)
                val conn = tcp[dstPort] ?: return
                if (conn.remote != source || conn.remotePort != readShortBe(packet, ihl)) return
                conn.onSegment(packet, ihl, len)
            }
            PROTO_UDP -> {
                if (len < 8) return
                val udpLen = readShortBe(packet, ihl + 4)
                if (udpLen < 8 || udpLen > len) return
                val sum = readShortBe(packet, ihl + 6)
                if (sum != 0 && transportChecksum(source, address, PROTO_UDP, packet, ihl, udpLen) != 0) return
                val queue = udp[readShortBe(packet, ihl + 2)] ?: return
                queue.offer(UdpDatagram(source, readShortBe(packet, ihl), packet.copyOfRange(ihl + 8, ihl + udpLen)))
            }
        }
    }

    fun removeConnection(conn: TcpConnection) {
        tcp.remove(conn.localPort, conn)
    }

    override fun close() {
        if (closed) return
        // Reset open connections first, while we can still send, so servers
        // stop sending into a tunnel that's going away.
        for (c in tcp.values) c.reset(IOException("tunnel closed"))
        closed = true
        timer.interrupt()
        tcp.clear()
        for (q in udp.values) q.offer(CLOSED_MARKER)
        udp.clear()
        if (this::link.isInitialized) link.close()
    }

    private class UdpDatagram(val source: Ipv4, val sourcePort: Int, val payload: ByteArray)

    companion object {
        const val PROTO_TCP = 6
        const val PROTO_UDP = 17
        private const val TIMER_MILLIS = 10L
        private const val EPHEMERAL_FIRST = 40_000
        private const val EPHEMERAL_COUNT = 20_000
        private val CLOSED_MARKER = UdpDatagram(Ipv4(0), 0, ByteArray(0))

        fun internetChecksum(b: ByteArray, off: Int, len: Int, initial: Long = 0): Int {
            var sum = initial
            var i = 0
            while (i + 1 < len) {
                sum += ((b[off + i].toInt() and 0xff) shl 8) or (b[off + i + 1].toInt() and 0xff)
                i += 2
            }
            if (i < len) sum += (b[off + i].toInt() and 0xff) shl 8
            while (sum ushr 16 != 0L) sum = (sum and 0xffff) + (sum ushr 16)
            return (sum.inv() and 0xffff).toInt()
        }

        /** TCP/UDP checksum with the IPv4 pseudo-header. Returns 0 when checking a valid segment. */
        fun transportChecksum(src: Ipv4, dst: Ipv4, protocol: Int, b: ByteArray, off: Int, len: Int): Int {
            var pseudo = 0L
            pseudo += (src.bits ushr 16) and 0xffff
            pseudo += src.bits and 0xffff
            pseudo += (dst.bits ushr 16) and 0xffff
            pseudo += dst.bits and 0xffff
            pseudo += protocol
            pseudo += len
            return internetChecksum(b, off, len, pseudo)
        }
    }
}
