package com.jomurgel.pocketcasts.tunnel

import java.util.TreeMap
import java.util.concurrent.TimeUnit

/**
 * A deliberately simple TCP server for tests: it accepts one connection,
 * reads a request line, sends [total] bytes of a known pattern and closes.
 * Go-back-N with a fixed timeout plus fast retransmit, which is crude but
 * independent of TcpConnection, so it tests our side rather than agreeing
 * with it. With [sack] it also reads SACK blocks and skips what they cover
 * when it goes back to resend.
 */
internal class TestTcpServer(
    private val address: Ipv4,
    private val port: Int,
    private val total: Long,
    private val windowShift: Int = 7,
    private val mss: Int = 1380,
    private val sack: Boolean = false,
    /** Return true to drop a packet on its way to the client. */
    private val dropToClient: (dataOffset: Long, retransmit: Boolean) -> Boolean = { _, _ -> false },
) {
    lateinit var link: PacketLink
    private val lock = Object()
    private val iss = WgCrypto.randomInt()
    private var client: Ipv4? = null
    private var clientPort = 0
    private var clientShift = 0
    private var clientMss = 536
    private var rcvNxt = 0
    private var established = false
    private var requestDone = false
    private var sndUna = 0L // offsets into the data stream
    private var sndNxt = 0L
    private var clientWindow = 0L
    private var dupAcks = 0
    private var lastProgress = 0L
    private var finAcked = false
    private var finSentAt = 0L
    @Volatile var resetReceived = false
        private set
    @Volatile var finished = false
        private set
    var retransmits = 0
        private set
    var sackOn = false
        private set
    /** Every SACK block the client sent, as [start, end) offsets into the data. */
    val sackBlocksSeen = ArrayList<Pair<Long, Long>>()
    var bytesSent = 0L
        private set
    /** D-SACK blocks: data the client says arrived twice. */
    var duplicatesReported = 0
        private set
    private val sacked = TreeMap<Long, Long>()
    private var highest = 0L
    @Volatile private var stopped = false

    private val sender = Thread({
        while (!stopped) {
            synchronized(lock) { pump(System.nanoTime()) }
            Thread.sleep(2)
        }
    }, "test-tcp-server").apply {
        isDaemon = true
        start()
    }

    fun stop() {
        stopped = true
    }

    /** Packets from the client arrive here. */
    fun onPacket(p: ByteArray) {
        synchronized(lock) { handle(p) }
    }

    private fun handle(p: ByteArray) {
        val ihl = (p[0].toInt() and 0x0f) * 4
        val ipTotal = readShortBe(p, 2)
        if (ipTotal > p.size || NetStack.internetChecksum(p, 0, ihl) != 0) return
        val src = Ipv4(readIntBe(p, 12))
        if (p[9].toInt() != NetStack.PROTO_TCP) return
        val len = ipTotal - ihl
        if (NetStack.transportChecksum(src, address, NetStack.PROTO_TCP, p, ihl, len) != 0) return
        if (readShortBe(p, ihl + 2) != port) return
        val seq = readIntBe(p, ihl + 4)
        val ack = readIntBe(p, ihl + 8)
        val doff = ((p[ihl + 12].toInt() ushr 4) and 0xf) * 4
        val flags = p[ihl + 13].toInt() and 0xff
        val window = readShortBe(p, ihl + 14).toLong()
        val payload = len - doff

        if (flags and TcpConnection.RST != 0) {
            resetReceived = true
            stopped = true
            return
        }
        if (flags and TcpConnection.SYN != 0) {
            client = src
            clientPort = readShortBe(p, ihl)
            rcvNxt = seq + 1
            var i = ihl + 20
            while (i < ihl + doff) {
                val kind = p[i].toInt() and 0xff
                if (kind == 0) break
                if (kind == 1) { i++; continue }
                val l = p[i + 1].toInt() and 0xff
                if (kind == 2) clientMss = readShortBe(p, i + 2)
                if (kind == 3) clientShift = p[i + 2].toInt() and 0xff
                if (kind == 4 && sack) sackOn = true
                i += l
            }
            clientWindow = window
            sendSynAck()
            return
        }
        if (flags and TcpConnection.ACK == 0) return
        if (!established) {
            if (ack != iss + 1) return
            established = true
        }
        clientWindow = window shl clientShift
        val ackOffset = offsetOf(ack)
        readSack(p, ihl, doff, ackOffset) // read even when SACK is off, so a test can see we never send it
        if (ackOffset > sndUna && ackOffset <= sndNxt + 1) {
            sndUna = minOf(ackOffset, total)
            while (sacked.isNotEmpty() && sacked.firstKey() < sndUna) {
                val end = sacked.pollFirstEntry()!!.value
                if (end > sndUna) sacked[sndUna] = maxOf(end, sacked[sndUna] ?: 0L)
            }
            if (ackOffset == total + 1) finAcked = true
            dupAcks = 0
            lastProgress = System.nanoTime()
        } else if (ackOffset == sndUna && payload == 0 && sndNxt > sndUna) {
            dupAcks++
            if (dupAcks == 3) {
                retransmits++
                sendData(sndUna, retransmit = true)
            }
        }
        if (payload > 0) {
            if (seq == rcvNxt) {
                rcvNxt += payload
                if (p[ihl + doff + payload - 1].toInt() == '\n'.code) requestDone = true
            }
            sendFlags(TcpConnection.ACK, (iss + 1 + sndNxt).toInt())
        }
        if (flags and TcpConnection.FIN != 0) {
            rcvNxt += 1
            sendFlags(TcpConnection.ACK, (iss + 1 + sndNxt).toInt())
        }
        if (finAcked) {
            finished = true
            stopped = true
        }
    }

    private fun pump(now: Long) {
        if (!established || !requestDone || finAcked) return
        if (sndNxt > sndUna && now - lastProgress > RTO) {
            retransmits++
            sndNxt = sndUna // go back N
            lastProgress = now
        }
        val limit = minOf(clientWindow, 256L * 1024)
        while (sndNxt < total && sndNxt - sndUna < limit) {
            val covered = sacked.floorEntry(sndNxt)
            if (covered != null && covered.value > sndNxt) {
                sndNxt = minOf(covered.value, total) // the client has this already
                continue
            }
            val n = sendData(sndNxt, retransmit = sndNxt < highest)
            if (sndNxt == sndUna) lastProgress = now
            sndNxt += n
            if (sndNxt > highest) highest = sndNxt
        }
        if (sndNxt == total && (finSentAt == 0L || now - finSentAt > RTO)) {
            sendFlags(TcpConnection.ACK or TcpConnection.FIN, (iss + 1 + total).toInt())
            finSentAt = now
        }
    }

    private fun offsetOf(seq: Int): Long =
        (seq - (iss + 1)).toLong().let { if (it < 0) it + (1L shl 32) else it }

    private fun readSack(p: ByteArray, ihl: Int, doff: Int, ackOffset: Long) {
        var i = ihl + 20
        while (i < ihl + doff) {
            val kind = p[i].toInt() and 0xff
            if (kind == 0) break
            if (kind == 1) { i++; continue }
            val l = p[i + 1].toInt() and 0xff
            if (l < 2) break
            if (kind == 5) {
                var b = i + 2
                while (b + 8 <= i + l) {
                    val start = offsetOf(readIntBe(p, b))
                    val end = offsetOf(readIntBe(p, b + 4))
                    sackBlocksSeen.add(start to end)
                    if (b == i + 2 && end <= ackOffset) duplicatesReported++
                    if (sackOn && end > start && start >= sndUna) {
                        val prev = sacked[start]
                        if (prev == null || prev < end) sacked[start] = end
                    }
                    b += 8
                }
            }
            i += l
        }
    }

    private fun sendData(offset: Long, retransmit: Boolean = false): Int {
        val n = minOf(minOf(mss, clientMss).toLong(), total - offset).toInt()
        if (n <= 0) return 0
        bytesSent += n
        if (dropToClient(offset, retransmit)) return n
        val seg = ByteArray(20 + n)
        for (i in 0 until n) seg[20 + i] = patternByte(offset + i)
        header(seg, (iss + 1 + offset).toInt(), TcpConnection.ACK or TcpConnection.PSH)
        send(seg)
        return n
    }

    private fun sendSynAck() {
        val len = if (sackOn) 32 else 28
        val seg = ByteArray(len)
        header(seg, iss, TcpConnection.SYN or TcpConnection.ACK, len)
        writeShortBe(seg, 14, 65_535)
        seg[20] = 2; seg[21] = 4; writeShortBe(seg, 22, mss)
        seg[24] = 1; seg[25] = 3; seg[26] = 3; seg[27] = windowShift.toByte()
        if (sackOn) { seg[28] = 1; seg[29] = 1; seg[30] = 4; seg[31] = 2 }
        send(seg)
    }

    private fun sendFlags(flags: Int, seq: Int) {
        val seg = ByteArray(20)
        header(seg, seq, flags)
        send(seg)
    }

    private fun header(seg: ByteArray, seq: Int, flags: Int, headerLen: Int = 20) {
        writeShortBe(seg, 0, port)
        writeShortBe(seg, 2, clientPort)
        writeIntBe(seg, 4, seq)
        writeIntBe(seg, 8, rcvNxt)
        seg[12] = ((headerLen / 4) shl 4).toByte()
        seg[13] = flags.toByte()
        writeShortBe(seg, 14, 65_535)
    }

    private fun send(seg: ByteArray) {
        val dst = client ?: return
        writeShortBe(seg, 16, NetStack.transportChecksum(address, dst, NetStack.PROTO_TCP, seg, 0, seg.size))
        val packet = ByteArray(20 + seg.size)
        packet[0] = 0x45
        writeShortBe(packet, 2, packet.size)
        packet[8] = 64
        packet[9] = NetStack.PROTO_TCP.toByte()
        writeIntBe(packet, 12, address.bits)
        writeIntBe(packet, 16, dst.bits)
        writeShortBe(packet, 10, NetStack.internetChecksum(packet, 0, 20))
        System.arraycopy(seg, 0, packet, 20, seg.size)
        link.send(packet)
    }

    companion object {
        private val RTO = TimeUnit.MILLISECONDS.toNanos(150)

        fun patternByte(offset: Long): Byte = ((offset * 2_654_435_761L) ushr 13).toByte()
    }
}
