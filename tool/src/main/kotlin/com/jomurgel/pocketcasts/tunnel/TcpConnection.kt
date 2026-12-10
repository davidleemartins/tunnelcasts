package com.jomurgel.pocketcasts.tunnel

import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The client side of one TCP connection (RFC 9293), sized for what this app
 * does: send a request, then receive a large download. It has the three-way
 * handshake, in-order delivery with reassembly of out-of-order segments,
 * delayed and duplicate ACKs, a receive window with window scaling,
 * retransmission on a backed-off timer (RFC 6298) plus fast retransmit,
 * selective acknowledgements as the receiver (RFC 2018, with D-SACK from
 * RFC 2883), and FIN/RST handling. No urgent data or timestamps.
 *
 * SACK matters because this side is almost always the receiver: when a
 * packet is lost, our ACKs tell the server exactly which later data already
 * arrived, so it resends just the hole instead of guessing. D-SACK reports
 * data that arrived twice, which tells the server a resend wasn't needed
 * (the packet was only late), so it can take back the slowdown.
 *
 * Sequence numbers are Ints compared with wrap-around arithmetic; positions
 * in the received stream are tracked as Longs so a multi-gigabyte download
 * can't wrap them.
 */
internal class TcpConnection(
    private val stack: NetStack,
    val localPort: Int,
    val remote: Ipv4,
    val remotePort: Int,
    private val ourMss: Int,
    private val receiveCapacity: Int = RECEIVE_BUFFER,
) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    private enum class State { SYN_SENT, ESTABLISHED, FIN_WAIT, CLOSE_WAIT, CLOSED }

    private var state = State.SYN_SENT
    private var error: IOException? = null
    private var closedAt = 0L

    // Send side.
    private val iss = WgCrypto.randomInt()
    private var sndUna = iss
    private var sndNxt = iss
    private var sndWnd = 0L
    private var sndShift = 0
    private var peerMss = 536
    private val sendBuf = ByteQueue()
    private var finQueued = false
    private var finSent = false
    private var dupAcks = 0

    // Retransmission (RFC 6298).
    private var srtt = 0L
    private var rttvar = 0L
    private var rto = INITIAL_RTO
    private var rtoDeadline = 0L
    private var retries = 0
    private var timingSeq = 0
    private var timingSince = 0L
    private var timing = false

    // Receive side.
    private var rcvNxt = 0
    private var rcvPos = 0L
    private var rcvShift = WINDOW_SHIFT
    private val recvBuf = ByteQueue()
    private val outOfOrder = TreeMap<Long, ByteArray>()
    private var outOfOrderBytes = 0
    private var sackPermitted = false
    private var lastOutOfOrderPos = -1L // where the newest out-of-order data landed, for SACK
    private var dsack = false // a duplicate to report in the next ACK (RFC 2883)
    private var dsackStart = 0
    private var dsackEnd = 0
    private var finPos = -1L
    private var finReceived = false
    private var unackedSegments = 0
    private var ackDeadline = 0L
    private var advertised = 0L

    // Application side.
    private var appClosed = false
    private var outputShutdown = false

    // ---- Application calls ----

    fun connect(timeoutMillis: Int) {
        lock.withLock {
            sendSyn()
            sndNxt = iss + 1
            rtoDeadline = System.nanoTime() + rto
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.toLong())
            while (state == State.SYN_SENT && error == null) {
                val left = deadline - System.nanoTime()
                if (left <= 0) {
                    abortLocked(SocketTimeoutException("connect timed out"), sendReset = false)
                    break
                }
                changed.awaitNanos(left)
            }
            error?.let { throw it }
        }
    }

    /** Reads into [dst]; -1 at end of stream. Waits at most [timeoutMillis] (0 = forever). */
    fun read(dst: ByteArray, off: Int, len: Int, timeoutMillis: Int): Int {
        if (len == 0) return 0
        lock.withLock {
            val deadline = if (timeoutMillis > 0) System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.toLong()) else 0L
            while (recvBuf.size == 0) {
                if (appClosed) throw SocketException("Socket closed")
                if (finReceived) return -1
                error?.let { throw it }
                if (deadline != 0L) {
                    val left = deadline - System.nanoTime()
                    if (left <= 0) throw SocketTimeoutException("Read timed out")
                    changed.awaitNanos(left)
                } else {
                    changed.await()
                }
            }
            val n = recvBuf.read(dst, off, len)
            // Tell the server once a useful amount of room has opened up again.
            val window = receiveWindow()
            if (state == State.ESTABLISHED || state == State.FIN_WAIT) {
                if (window - advertised >= maxOf(2L * ourMss, receiveCapacity / 4L)) sendAck()
            }
            return n
        }
    }

    fun available(): Int = lock.withLock { recvBuf.size }

    fun write(src: ByteArray, off: Int, len: Int) {
        var written = 0
        lock.withLock {
            while (written < len) {
                if (appClosed) throw SocketException("Socket closed")
                if (outputShutdown || finQueued) throw SocketException("Socket output is shutdown")
                error?.let { throw it }
                val room = SEND_BUFFER - sendBuf.size
                if (room <= 0) {
                    changed.await()
                    continue
                }
                val n = minOf(room, len - written)
                sendBuf.append(src, off + written, n)
                written += n
                transmitLocked(System.nanoTime())
            }
        }
    }

    /** Sends FIN once queued data is out; reading still works. */
    fun shutdownOutput() {
        lock.withLock {
            if (finQueued || state == State.CLOSED) return
            outputShutdown = true
            finQueued = true
            transmitLocked(System.nanoTime())
        }
    }

    /**
     * Closes from the app's side. If data we never read is still arriving we
     * reset, like the kernel does, so a cancelled download stops at once.
     */
    fun close() {
        lock.withLock {
            if (appClosed) return
            appClosed = true
            appClosedNanos = System.nanoTime()
            outputShutdown = true
            if (state == State.CLOSED) return
            if (recvBuf.size > 0) {
                abortLocked(SocketException("Socket closed"), sendReset = true)
                return
            }
            if (state == State.SYN_SENT) {
                abortLocked(SocketException("Socket closed"), sendReset = false)
                return
            }
            finQueued = true
            transmitLocked(System.nanoTime())
            changed.signalAll()
        }
    }

    fun reset(e: IOException) {
        lock.withLock { if (state != State.CLOSED) abortLocked(e, sendReset = true) }
    }

    fun fail(e: IOException) {
        lock.withLock { if (state != State.CLOSED) abortLocked(e, sendReset = false) }
    }

    fun isFinished(now: Long): Boolean = lock.withLock {
        state == State.CLOSED && now - closedAt > LINGER_NANOS
    }

    // ---- Packets from the stack ----

    fun onSegment(p: ByteArray, off: Int, len: Int) {
        lock.withLock { handleSegment(p, off, len) }
    }

    private fun handleSegment(p: ByteArray, off: Int, len: Int) {
        val seq = readIntBe(p, off + 4)
        val ack = readIntBe(p, off + 8)
        val dataOffset = ((p[off + 12].toInt() ushr 4) and 0x0f) * 4
        if (dataOffset < 20 || dataOffset > len) return
        val flags = p[off + 13].toInt() and 0xff
        val window = readShortBe(p, off + 14).toLong()
        val payloadOff = off + dataOffset
        val payloadLen = len - dataOffset
        val now = System.nanoTime()

        if (state == State.CLOSED) {
            if (flags and RST == 0) sendRawReset(seq, payloadLen, flags, ack)
            return
        }

        if (state == State.SYN_SENT) {
            if (flags and ACK != 0 && ack != iss + 1) {
                if (flags and RST == 0) sendRawReset(seq, payloadLen, flags, ack)
                return
            }
            if (flags and RST != 0) {
                if (flags and ACK != 0) abortLocked(ConnectException("Connection refused"), sendReset = false)
                return
            }
            if (flags and SYN == 0 || flags and ACK == 0) return
            parseSynOptions(p, off + 20, dataOffset - 20)
            rcvNxt = seq + 1
            rcvPos = 0
            sndUna = ack
            sndWnd = window // the window in a SYN is never scaled
            retries = 0
            rto = INITIAL_RTO
            if (timing) sampleRtt(now)
            rtoDeadline = 0
            state = State.ESTABLISHED
            sendAck()
            changed.signalAll()
            return
        }

        // Is the segment in our receive window? (RFC 9293 3.10.7.4)
        val rel = seq - rcvNxt
        val acceptable = if (payloadLen == 0) {
            rel >= -MAX_WINDOW && rel <= receiveWindow() + 1
        } else {
            rel + payloadLen > 0 && rel <= receiveWindow()
        }
        if (flags and RST != 0) {
            // Only a reset at exactly the next expected byte is believed;
            // one elsewhere in the window gets a challenge ACK (RFC 5961).
            if (rel == 0) {
                abortLocked(SocketException("Connection reset"), sendReset = false)
            } else if (acceptable) {
                sendAck()
            }
            return
        }
        if (!acceptable) {
            if (payloadLen > 0 && rel < 0 && rel + payloadLen <= 0) noteDuplicate(seq, seq + payloadLen)
            sendAck()
            return
        }
        if (flags and SYN != 0) {
            sendAck() // a SYN inside an open connection: challenge ACK
            return
        }
        if (flags and ACK == 0) return

        processAck(ack, window, payloadLen, flags, now)

        if (payloadLen > 0) receiveData(p, payloadOff, payloadLen, rel)
        if (flags and FIN != 0) {
            val pos = rcvPos + rel + payloadLen
            if (finPos < 0) finPos = pos
            if (finReceived) sendAck() // our ACK of their FIN was lost; say it again
        }
        acceptFinIfReached()

        if (state == State.CLOSED) return
        transmitLocked(now)
    }

    private fun processAck(ack: Int, window: Long, payloadLen: Int, flags: Int, now: Long) {
        val acked = ack - sndUna
        val inFlight = sndNxt - sndUna
        if (acked > inFlight) {
            sendAck() // acks something we never sent
            return
        }
        val scaledWindow = window shl sndShift
        if (acked > 0) {
            var bytes = acked
            if (finSent && ack == sndNxt) bytes -= 1 // our FIN takes a sequence number
            sendBuf.discard(bytes)
            sndUna = ack
            dupAcks = 0
            retries = 0
            if (timing && ack - timingSeq > 0) sampleRtt(now)
            rto = rtoFromEstimate()
            rtoDeadline = if (sndNxt != sndUna) now + rto else 0L
            changed.signalAll()
            if (finSent && sndUna == sndNxt && state == State.FIN_WAIT && finReceived) closeLocked()
        } else if (acked == 0 && payloadLen == 0 && inFlight > 0 && scaledWindow == sndWnd && flags and FIN == 0) {
            dupAcks++
            if (dupAcks == 3) {
                retransmitFirst(now)
            }
        }
        sndWnd = scaledWindow
    }

    private fun receiveData(p: ByteArray, off: Int, len: Int, rel: Int) {
        if (appClosed) {
            // Data for a socket the app closed: nobody will read it.
            abortLocked(SocketException("Socket closed"), sendReset = true)
            return
        }
        var start = off
        var length = len
        var position = rcvPos + rel
        if (position < rcvPos) {
            val skip = (rcvPos - position).toInt()
            noteDuplicate(rcvNxt - skip, rcvNxt)
            start += skip
            length -= skip
            position = rcvPos
        }
        val limit = rcvPos + receiveWindow()
        if (position + length > limit) length = (limit - position).toInt()
        if (length <= 0) {
            sendAck()
            return
        }
        if (position == rcvPos) {
            recvBuf.append(p, start, length)
            rcvPos += length
            rcvNxt += length
            drainOutOfOrder()
            changed.signalAll()
            if (outOfOrder.isNotEmpty()) {
                sendAck() // still a hole: tell the sender at once
            } else {
                unackedSegments++
                if (unackedSegments >= 2) sendAck() else if (ackDeadline == 0L) ackDeadline = System.nanoTime() + DELAYED_ACK_NANOS
            }
        } else {
            if (alreadyHeld(position, length)) {
                val seq = rcvNxt + (position - rcvPos).toInt()
                noteDuplicate(seq, seq + length)
            } else if (outOfOrderBytes + length <= receiveCapacity) {
                outOfOrder[position] = p.copyOfRange(start, start + length)
                outOfOrderBytes += length
                lastOutOfOrderPos = position
            }
            sendAck() // duplicate ACK so the sender retransmits the hole quickly
        }
    }

    private fun noteDuplicate(start: Int, end: Int) {
        dsack = true
        dsackStart = start
        dsackEnd = end
    }

    /** True if out-of-order data we hold already covers these bytes, so a repeat isn't stored twice. */
    private fun alreadyHeld(position: Long, length: Int): Boolean {
        val held = outOfOrder.floorEntry(position) ?: return false
        return held.key + held.value.size >= position + length
    }

    private fun drainOutOfOrder() {
        while (outOfOrder.isNotEmpty()) {
            val (pos, data) = outOfOrder.firstEntry()!!.let { it.key to it.value }
            if (pos > rcvPos) return
            outOfOrder.remove(pos)
            outOfOrderBytes -= data.size
            val skip = (rcvPos - pos).toInt()
            if (skip < data.size) {
                recvBuf.append(data, skip, data.size - skip)
                rcvPos += data.size - skip
                rcvNxt += data.size - skip
            }
        }
    }

    private fun acceptFinIfReached() {
        if (finReceived || finPos < 0 || rcvPos != finPos) return
        finReceived = true
        rcvNxt += 1
        sendAck()
        changed.signalAll()
        when (state) {
            State.ESTABLISHED -> state = State.CLOSE_WAIT
            State.FIN_WAIT -> if (finSent && sndUna == sndNxt) closeLocked()
            else -> Unit
        }
    }

    // ---- Timers ----

    fun onTimer(now: Long) {
        lock.withLock {
            if (state == State.CLOSED) return
            if (ackDeadline != 0L && now >= ackDeadline) sendAck()
            if (rtoDeadline != 0L && now >= rtoDeadline) onRetransmitTimeout(now)
            if (appClosed && state != State.SYN_SENT && now - appClosedNanos > CLOSE_TIMEOUT_NANOS) {
                abortLocked(SocketException("Socket closed"), sendReset = true)
            }
        }
    }

    private var appClosedNanos = 0L

    private fun onRetransmitTimeout(now: Long) {
        if (state != State.SYN_SENT && sndNxt == sndUna && sendBuf.size == 0) {
            rtoDeadline = 0
            return
        }
        retries++
        timing = false // Karn: never time a retransmitted segment
        if (state == State.SYN_SENT) {
            if (retries > MAX_SYN_RETRIES) {
                abortLocked(SocketTimeoutException("connect timed out"), sendReset = false)
                return
            }
            sendSyn()
        } else {
            if (retries > MAX_RETRIES) {
                abortLocked(SocketTimeoutException("The server stopped responding."), sendReset = true)
                return
            }
            if (sndNxt == sndUna && sendBuf.size > 0 && sndWnd == 0L) {
                sendSegment(sndUna, 1, now) // zero-window probe
                sndNxt = sndUna + 1
            } else {
                retransmitFirst(now)
            }
        }
        rto = minOf(rto * 2, MAX_RTO)
        rtoDeadline = now + rto
    }

    private fun retransmitFirst(now: Long) {
        val inFlight = sndNxt - sndUna
        if (inFlight <= 0) return
        val finInFlight = finSent && sndNxt - sndUna == sendBuf.size + 1
        val dataInFlight = if (finInFlight) inFlight - 1 else inFlight
        val n = minOf(dataInFlight, sendMss())
        if (n > 0) {
            sendSegment(sndUna, n, now, fin = finInFlight && n == dataInFlight)
        } else if (finInFlight) {
            sendSegment(sndUna, 0, now, fin = true)
        }
    }

    // ---- Sending ----

    private fun transmitLocked(now: Long) {
        if (state != State.ESTABLISHED && state != State.CLOSE_WAIT && state != State.FIN_WAIT) return
        while (true) {
            val inFlight = (sndNxt - sndUna).toLong()
            val unsent = sendBuf.size - (sndNxt - sndUna)
            val canSend = minOf(sndWnd, MAX_IN_FLIGHT) - inFlight
            if (unsent <= 0) break
            if (canSend <= 0) {
                // Window shut with data waiting: keep a timer so we probe it.
                if (inFlight == 0L && rtoDeadline == 0L) rtoDeadline = now + rto
                break
            }
            val n = minOf(unsent.toLong(), canSend, sendMss().toLong()).toInt()
            val lastOfData = n == unsent
            val withFin = lastOfData && finQueued && !finSent
            sendSegment(sndNxt, n, now, fin = withFin)
            sndNxt += n
            if (withFin) markFinSent()
            if (rtoDeadline == 0L) rtoDeadline = now + rto
        }
        if (finQueued && !finSent && sendBuf.size == (sndNxt - sndUna)) {
            sendSegment(sndNxt, 0, now, fin = true)
            markFinSent()
            if (rtoDeadline == 0L) rtoDeadline = now + rto
        }
    }

    private fun markFinSent() {
        finSent = true
        sndNxt += 1
        if (state == State.ESTABLISHED) state = State.FIN_WAIT
        if (state == State.CLOSE_WAIT) state = State.FIN_WAIT
    }

    private fun sendMss() = minOf(peerMss, ourMss)

    private fun sendSegment(seq: Int, length: Int, now: Long, fin: Boolean = false) {
        val seg = ByteArray(20 + length)
        val skip = seq - sndUna
        if (length > 0) sendBuf.peek(skip, seg, 20, length)
        var flags = ACK or (if (length > 0) PSH else 0)
        if (fin) flags = flags or FIN
        fillHeader(seg, seq, rcvNxt, flags, 20)
        writeShortBe(seg, 14, windowField())
        emit(seg)
        if (!timing && length > 0) {
            timing = true
            timingSeq = seq + length
            timingSince = now
        }
        ackSent()
    }

    private fun sendSyn() {
        val seg = ByteArray(32)
        fillHeader(seg, iss, 0, SYN, 32)
        writeShortBe(seg, 14, minOf(receiveCapacity, 65_535))
        // Options: MSS, window scale padded with a NOP, and SACK-permitted
        // padded with two NOPs.
        seg[20] = 2; seg[21] = 4; writeShortBe(seg, 22, ourMss)
        seg[24] = 1; seg[25] = 3; seg[26] = 3; seg[27] = WINDOW_SHIFT.toByte()
        seg[28] = 1; seg[29] = 1; seg[30] = 4; seg[31] = 2
        emit(seg)
        if (retries == 0) {
            timing = true
            timingSeq = iss + 1
            timingSince = System.nanoTime()
        }
    }

    private fun sendAck() {
        if (state == State.CLOSED || state == State.SYN_SENT) return
        val blocks = sackBlocks()
        val headerLen = if (blocks.isEmpty()) 20 else 20 + 4 + 8 * (blocks.size / 2)
        val seg = ByteArray(headerLen)
        fillHeader(seg, sndNxt, rcvNxt, ACK, headerLen)
        writeShortBe(seg, 14, windowField())
        if (blocks.isNotEmpty()) {
            seg[20] = 1; seg[21] = 1; seg[22] = 5; seg[23] = (2 + 8 * (blocks.size / 2)).toByte()
            for (i in blocks.indices) writeIntBe(seg, 24 + 4 * i, blocks[i])
        }
        emit(seg)
        ackSent()
    }

    /**
     * The SACK blocks for our next ACK, as left/right edge sequence numbers:
     * a D-SACK block for duplicate data first if there is one (RFC 2883),
     * then the block holding the newest out-of-order data (RFC 2018), then
     * the others nearest the hole first, at most [MAX_SACK_BLOCKS] in all.
     */
    private fun sackBlocks(): IntArray {
        val duplicate = dsack
        dsack = false
        if (!sackPermitted || (outOfOrder.isEmpty() && !duplicate)) return NO_SACK
        // Merge what we hold into contiguous ranges of stream positions.
        val ranges = ArrayList<LongArray>()
        for ((pos, data) in outOfOrder) {
            val end = pos + data.size
            val last = ranges.lastOrNull()
            if (last != null && pos <= last[1]) {
                if (end > last[1]) last[1] = end
            } else {
                ranges.add(longArrayOf(pos, end))
            }
        }
        val newest = ranges.indexOfFirst { lastOutOfOrderPos >= it[0] && lastOutOfOrderPos < it[1] }
        val ordered = ArrayList<LongArray>(MAX_SACK_BLOCKS)
        if (duplicate) {
            ordered.add(longArrayOf(rcvPos + (dsackStart - rcvNxt), rcvPos + (dsackEnd - rcvNxt)))
        }
        if (newest >= 0) ordered.add(ranges[newest])
        for (i in ranges.indices) {
            if (ordered.size == MAX_SACK_BLOCKS) break
            if (i != newest) ordered.add(ranges[i])
        }
        // A D-SACK block inside a later block is fine (RFC 2883 4.1.2), but a
        // second copy of the same range adds nothing.
        if (duplicate && ordered.size > 1 && ordered[0][0] == ordered[1][0] && ordered[0][1] == ordered[1][1]) {
            ordered.removeAt(1)
        }
        val out = IntArray(ordered.size * 2)
        for (i in ordered.indices) {
            out[2 * i] = rcvNxt + (ordered[i][0] - rcvPos).toInt()
            out[2 * i + 1] = rcvNxt + (ordered[i][1] - rcvPos).toInt()
        }
        return out
    }

    private fun ackSent() {
        unackedSegments = 0
        ackDeadline = 0
    }

    private fun sendReset() {
        val seg = ByteArray(20)
        fillHeader(seg, sndNxt, rcvNxt, RST or ACK, 20)
        emitQuietly(seg)
    }

    /** A reset for a segment that doesn't belong to this connection's current state (RFC 9293 3.10.7.1). */
    private fun sendRawReset(seq: Int, payloadLen: Int, flags: Int, ack: Int) {
        val seg = ByteArray(20)
        if (flags and ACK != 0) {
            fillHeader(seg, ack, 0, RST, 20)
        } else {
            val consumed = payloadLen + (if (flags and SYN != 0) 1 else 0) + (if (flags and FIN != 0) 1 else 0)
            fillHeader(seg, 0, seq + consumed, RST or ACK, 20)
        }
        emitQuietly(seg)
    }

    private fun fillHeader(seg: ByteArray, seq: Int, ack: Int, flags: Int, headerLen: Int) {
        writeShortBe(seg, 0, localPort)
        writeShortBe(seg, 2, remotePort)
        writeIntBe(seg, 4, seq)
        writeIntBe(seg, 8, ack)
        seg[12] = ((headerLen / 4) shl 4).toByte()
        seg[13] = flags.toByte()
    }

    private fun emit(seg: ByteArray) {
        val sum = NetStack.transportChecksum(stack.address, remote, NetStack.PROTO_TCP, seg, 0, seg.size)
        writeShortBe(seg, 16, sum)
        try {
            stack.sendIp(NetStack.PROTO_TCP, remote, seg)
        } catch (e: IOException) {
            if (state != State.CLOSED) abortLocked(e, sendReset = false)
        }
    }

    private fun emitQuietly(seg: ByteArray) {
        val sum = NetStack.transportChecksum(stack.address, remote, NetStack.PROTO_TCP, seg, 0, seg.size)
        writeShortBe(seg, 16, sum)
        try {
            stack.sendIp(NetStack.PROTO_TCP, remote, seg)
        } catch (e: IOException) {
            // best effort
        }
    }

    // ---- Windows, options, RTT ----

    private fun receiveWindow(): Long = (receiveCapacity - recvBuf.size).toLong().coerceAtLeast(0)

    private fun windowField(): Int {
        val w = minOf(receiveWindow() ushr rcvShift, 65_535L)
        advertised = w shl rcvShift
        return w.toInt()
    }

    private fun parseSynOptions(p: ByteArray, off: Int, len: Int) {
        var i = 0
        var peerScales = false
        var peerSacks = false
        while (i < len) {
            val kind = p[off + i].toInt() and 0xff
            if (kind == 0) break
            if (kind == 1) {
                i++
                continue
            }
            if (i + 1 >= len) break
            val optLen = p[off + i + 1].toInt() and 0xff
            if (optLen < 2 || i + optLen > len) break
            when (kind) {
                2 -> if (optLen == 4) peerMss = readShortBe(p, off + i + 2).coerceIn(64, 65_535)
                3 -> if (optLen == 3) {
                    sndShift = minOf(p[off + i + 2].toInt() and 0xff, 14)
                    peerScales = true
                }
                4 -> if (optLen == 2) peerSacks = true
            }
            i += optLen
        }
        // Scaling only counts if both ends offered it (RFC 7323).
        if (!peerScales) {
            sndShift = 0
            rcvShift = 0
        }
        // We always offer SACK, so it's on whenever the server offers it too.
        sackPermitted = peerSacks
    }

    private fun sampleRtt(now: Long) {
        timing = false
        val r = now - timingSince
        if (srtt == 0L) {
            srtt = r
            rttvar = r / 2
        } else {
            rttvar = (3 * rttvar + kotlin.math.abs(srtt - r)) / 4
            srtt = (7 * srtt + r) / 8
        }
    }

    private fun rtoFromEstimate(): Long =
        if (srtt == 0L) INITIAL_RTO else (srtt + maxOf(CLOCK_GRANULARITY, 4 * rttvar)).coerceIn(MIN_RTO, MAX_RTO)

    // ---- Teardown ----

    private fun abortLocked(e: IOException, sendReset: Boolean) {
        if (state == State.CLOSED) return
        if (sendReset && state != State.SYN_SENT) sendReset()
        if (error == null) error = e
        closeLocked()
    }

    private fun closeLocked() {
        state = State.CLOSED
        closedAt = System.nanoTime()
        rtoDeadline = 0
        ackDeadline = 0
        outOfOrder.clear()
        outOfOrderBytes = 0
        lastOutOfOrderPos = -1
        dsack = false
        if (appClosed) recvBuf.clear()
        sendBuf.clear()
        changed.signalAll()
    }

    companion object {
        const val FIN = 0x01
        const val SYN = 0x02
        const val RST = 0x04
        const val PSH = 0x08
        const val ACK = 0x10

        /** Bytes we'll hold unread. 2 MiB covers a fast link with a long round trip. */
        const val RECEIVE_BUFFER = 2 * 1024 * 1024
        const val WINDOW_SHIFT = 6
        private const val MAX_WINDOW = 1 shl 30
        private const val SEND_BUFFER = 256 * 1024
        private const val MAX_IN_FLIGHT = 256L * 1024
        private val INITIAL_RTO = TimeUnit.SECONDS.toNanos(1)
        private val MIN_RTO = TimeUnit.MILLISECONDS.toNanos(200)
        private val MAX_RTO = TimeUnit.SECONDS.toNanos(60)
        private val CLOCK_GRANULARITY = TimeUnit.MILLISECONDS.toNanos(10)
        private val DELAYED_ACK_NANOS = TimeUnit.MILLISECONDS.toNanos(40)
        private val LINGER_NANOS = TimeUnit.SECONDS.toNanos(2)
        private val CLOSE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30)
        private const val MAX_SYN_RETRIES = 5
        private const val MAX_RETRIES = 12

        /** Four blocks fit in the 40 option bytes when timestamps aren't used (RFC 2018). */
        private const val MAX_SACK_BLOCKS = 4
        private val NO_SACK = IntArray(0)
    }
}
