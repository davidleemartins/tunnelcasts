package com.jomurgel.pocketcasts.tunnel

import java.io.IOException
import java.io.InterruptedIOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * One WireGuard session with one peer, as the initiator, over a normal UDP
 * socket. Carries whole IPv4 packets: [send] encrypts one out, and decrypted
 * packets from the peer go to [onPacket] on the receive thread.
 *
 * Timers follow the whitepaper (section 6): a new handshake every
 * [REKEY_AFTER_TIME] while sending, keys refused after [REJECT_AFTER_TIME],
 * retries every [REKEY_TIMEOUT] for up to [REKEY_ATTEMPT_TIME], and a
 * keepalive when we've received but had nothing to send for
 * [KEEPALIVE_TIMEOUT].
 */
internal class WgTunnel(
    config: WgConfig,
    private val onPacket: (ByteArray) -> Unit,
    private val log: (String) -> Unit = {},
    private val resolver: (String) -> InetAddress = { InetAddress.getByName(it) },
) : PacketLink {
    private val config = config.copy()
    private val staticPublic = WgCrypto.publicKey(this.config.privateKey)
    private val cookies = WgCookieState(this.config.peerPublicKey).also { it.setOwnPublic(staticPublic) }
    private val lock = Object()

    private var socket: DatagramSocket? = null
    private var receiver: Thread? = null

    // Guarded by lock.
    private var current: WgKeypair? = null
    private var previous: WgKeypair? = null
    private var pending: WgHandshake? = null
    private var attemptsStartedAt = 0L
    private var lastInitiationAt = 0L
    private var lastSentAt = 0L
    private var lastReceivedAt = 0L
    private var firstUnansweredSendAt = 0L
    private var failure: IOException? = null

    @Volatile
    private var closed = false

    /** What the OS actually gave us for the UDP receive buffer, once started. */
    @Volatile
    var receiveBufferBytes = 0
        private set

    /** Completed handshakes so far, for tests and logs. */
    @Volatile
    var handshakes = 0
        private set

    /** Resolves the endpoint, opens the socket and waits for the first handshake. */
    fun start(timeoutMillis: Long = 20_000) {
        val endpoint = try {
            InetSocketAddress(resolver(config.endpointHost), config.endpointPort)
        } catch (e: IOException) {
            throw IOException("Couldn't look up the tunnel server's address.", e)
        }
        val udp = DatagramSocket()
        // Downloads arrive in bursts; a roomy buffer keeps the kernel from
        // dropping packets while we decrypt. The OS may give us less.
        udp.receiveBufferSize = UDP_BUFFER
        udp.sendBufferSize = UDP_BUFFER / 4
        udp.connect(endpoint)
        receiveBufferBytes = udp.receiveBufferSize
        udp.soTimeout = TICK_MILLIS
        socket = udp
        receiver = Thread(::receiveLoop, "wg-receive").apply {
            isDaemon = true
            start()
        }
        synchronized(lock) {
            attemptsStartedAt = System.nanoTime()
            sendInitiationLocked()
        }
        awaitKeypair(timeoutMillis)
    }

    /**
     * Encrypts one IPv4 packet and sends it to the peer. Never blocks for a
     * handshake: if the keys have expired, the packet waits in a short queue
     * until the next handshake finishes, and the oldest are dropped if it
     * fills (TCP sends them again).
     */
    override fun send(packet: ByteArray) = send(packet, 0, packet.size)

    fun send(packet: ByteArray, offset: Int, length: Int) {
        val keypair = synchronized(lock) {
            if (closed) throw IOException("tunnel closed")
            failure?.let { throw it }
            val kp = current
            if (kp != null && kp.ageNanos() < REJECT_AFTER_TIME) {
                kp
            } else {
                if (staged.size >= MAX_STAGED) staged.removeFirst()
                staged.addLast(packet.copyOfRange(offset, offset + length))
                if (pending == null) {
                    attemptsStartedAt = System.nanoTime()
                    sendInitiationLocked()
                }
                null
            }
        } ?: return
        sendWith(keypair, packet, offset, length)
    }

    private val staged = ArrayDeque<ByteArray>()

    private fun sendWith(keypair: WgKeypair, packet: ByteArray, offset: Int, length: Int) {
        // Pad to 16 bytes (whitepaper 5.4.6) and encrypt straight into the
        // message, with no copies in between.
        val padding = ((length + 15) and 15.inv()) - length
        val msg = ByteArray(16 + length + padding + WgCrypto.TAG_LEN)
        msg[0] = WgHandshake.TYPE_DATA
        writeIntLe(msg, 4, keypair.remoteIndex)
        val counter = synchronized(keypair.sealer) {
            val c = keypair.nextSendCounter()
            keypair.sealer.seal(c, packet, offset, length, padding, msg, 16)
            c
        }
        writeLongLe(msg, 8, counter)
        val udp = socket ?: throw IOException("tunnel closed")
        udp.send(DatagramPacket(msg, msg.size))
        val now = System.nanoTime()
        synchronized(lock) {
            lastSentAt = now
            if (length > 0 && firstUnansweredSendAt == 0L) firstUnansweredSendAt = now
            if (pending == null &&
                (keypair.ageNanos(now) > REKEY_AFTER_TIME || counter >= REKEY_AFTER_MESSAGES)
            ) {
                log("rekey: keys are ${keypair.ageNanos(now) / 1_000_000_000}s old")
                attemptsStartedAt = now
                sendInitiationLocked()
            }
        }
    }

    /** Waits until there's a keypair young enough to send with. */
    private fun awaitKeypair(timeoutMillis: Long): WgKeypair {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        synchronized(lock) {
            while (true) {
                if (closed) throw IOException("tunnel closed")
                failure?.let { throw it }
                val kp = current
                if (kp != null && kp.ageNanos() < REJECT_AFTER_TIME) return kp
                if (kp != null && pending == null) {
                    attemptsStartedAt = System.nanoTime()
                    sendInitiationLocked()
                }
                val remaining = (deadline - System.nanoTime()) / 1_000_000
                if (remaining <= 0) throw SocketTimeoutException("The tunnel server didn't answer the handshake.")
                try {
                    lock.wait(remaining)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("interrupted")
                }
            }
        }
    }

    private fun sendInitiationLocked() {
        pending?.wipe()
        val handshake = WgHandshake(
            config.privateKey, staticPublic, config.peerPublicKey, config.presharedKey,
            localIndex = WgCrypto.randomInt(), cookies = cookies,
        )
        pending = handshake
        lastInitiationAt = System.nanoTime()
        val msg = handshake.initiation()
        try {
            socket?.send(DatagramPacket(msg, msg.size))
        } catch (e: IOException) {
            // A send can fail while the network changes; the retry timer tries again.
            log("handshake initiation not sent: ${e.className()}")
        }
    }

    private fun receiveLoop() {
        val buffer = ByteArray(MAX_DATAGRAM)
        val packet = DatagramPacket(buffer, buffer.size)
        while (!closed) {
            try {
                packet.setLength(buffer.size)
                socket?.receive(packet) ?: break
                handle(buffer, packet.length)
            } catch (e: SocketTimeoutException) {
                // tick
            } catch (e: IOException) {
                if (closed) break
                log("receive error: ${e.className()}")
            } catch (e: RuntimeException) {
                if (closed) break
                log("dropped a bad packet: ${e.className()}")
            }
            try {
                onTick()
            } catch (e: IOException) {
                if (!closed) log("timer send failed: ${e.className()}")
            }
        }
    }

    private fun handle(buf: ByteArray, length: Int) {
        if (length < 4) return
        when (buf[0]) {
            WgHandshake.TYPE_RESPONSE -> onResponse(buf, length)
            WgHandshake.TYPE_COOKIE -> onCookie(buf, length)
            WgHandshake.TYPE_DATA -> onData(buf, length)
            else -> Unit // we're never a responder, so initiations are ignored
        }
    }

    private fun onResponse(buf: ByteArray, length: Int) {
        synchronized(lock) {
            val handshake = pending ?: return
            if (length != WgHandshake.RESPONSE_SIZE || readIntLe(buf, 8) != handshake.localIndex) return
            val keypair = try {
                handshake.consumeResponse(buf, length)
            } catch (e: WgProtocolException) {
                log("handshake response rejected")
                return
            }
            pending = null
            previous?.wipe()
            previous = current
            current = keypair
            handshakes++
            val now = System.nanoTime()
            lastReceivedAt = now
            firstUnansweredSendAt = 0L
            log("handshake complete (#$handshakes)")
            lock.notifyAll()
        }
        // The initiator confirms new keys by using them: send what waited for
        // them, or else a keepalive, straight away.
        val (keypair, waiting) = synchronized(lock) {
            val list = ArrayList(staged)
            staged.clear()
            current to list
        }
        keypair ?: return
        if (waiting.isEmpty()) sendWith(keypair, EMPTY, 0, 0) else waiting.forEach { sendWith(keypair, it, 0, it.size) }
    }

    private fun onCookie(buf: ByteArray, length: Int) {
        synchronized(lock) {
            val handshake = pending ?: return
            if (readIntLe(buf, 4) != handshake.localIndex) return
            if (cookies.consumeCookieReply(buf, length)) {
                log("peer is under load; got a cookie")
            }
        }
    }

    private fun onData(buf: ByteArray, length: Int) {
        if (length < 32) return
        val index = readIntLe(buf, 4)
        val counter = readLongLe(buf, 8)
        val keypair = synchronized(lock) {
            when (index) {
                current?.localIndex -> current
                previous?.localIndex -> previous
                else -> null
            }
        } ?: return
        if (keypair.ageNanos() >= REJECT_AFTER_TIME) return
        val plain = try {
            synchronized(keypair.opener) { keypair.opener.open(counter, buf, 16, length - 16) }
        } catch (e: WgProtocolException) {
            return
        }
        if (!keypair.replay.accept(counter)) return
        val now = System.nanoTime()
        synchronized(lock) {
            lastReceivedAt = now
            firstUnansweredSendAt = 0L
        }
        if (plain.isEmpty()) return // keepalive
        if (plain.size < 20 || (plain[0].toInt() ushr 4) != 4) return
        val totalLength = readShortBe(plain, 2)
        if (totalLength < 20 || totalLength > plain.size) return
        val source = Ipv4.fromBytes(plain, 12)
        if (!config.allows(source)) return
        // The padding stays on the end: the stack reads the IP header's length.
        onPacket(plain)
    }

    private fun onTick() {
        val now = System.nanoTime()
        var keepaliveWith: WgKeypair? = null
        synchronized(lock) {
            val handshake = pending
            if (handshake != null && now - lastInitiationAt > REKEY_TIMEOUT + jitter()) {
                if (now - attemptsStartedAt > REKEY_ATTEMPT_TIME) {
                    handshake.wipe()
                    pending = null
                    val usable = current?.let { it.ageNanos(now) < REJECT_AFTER_TIME } == true
                    if (!usable) {
                        failure = SocketTimeoutException("The tunnel server stopped answering handshakes.")
                        lock.notifyAll()
                    }
                    log("gave up on handshake after ${REKEY_ATTEMPT_TIME / 1_000_000_000}s")
                } else {
                    log("handshake retry")
                    sendInitiationLocked()
                }
            }
            val kp = current
            if (kp != null && pending == null) {
                // Keys about to expire while data still arrives: start the next handshake now.
                if (kp.ageNanos(now) > REJECT_AFTER_TIME - KEEPALIVE_TIMEOUT - REKEY_TIMEOUT &&
                    now - lastReceivedAt < KEEPALIVE_TIMEOUT
                ) {
                    log("rekey: receiving on keys close to expiry")
                    attemptsStartedAt = now
                    sendInitiationLocked()
                } else if (firstUnansweredSendAt != 0L &&
                    now - firstUnansweredSendAt > KEEPALIVE_TIMEOUT + REKEY_TIMEOUT
                ) {
                    log("rekey: no reply to what we sent")
                    firstUnansweredSendAt = 0L
                    attemptsStartedAt = now
                    sendInitiationLocked()
                }
            }
            if (kp != null && kp.ageNanos(now) < REJECT_AFTER_TIME &&
                lastReceivedAt > lastSentAt && now - lastSentAt >= KEEPALIVE_TIMEOUT
            ) {
                keepaliveWith = kp
            }
        }
        keepaliveWith?.let { sendWith(it, EMPTY, 0, 0) }
    }

    private fun jitter(): Long = (WgCrypto.randomInt() and 0x7fffffff) % 333_000_000L

    override fun close() {
        if (closed) return
        closed = true
        synchronized(lock) {
            pending?.wipe()
            pending = null
            current?.wipe()
            previous?.wipe()
            current = null
            previous = null
            staged.forEach { it.fill(0) }
            staged.clear()
            lock.notifyAll()
        }
        socket?.close()
        receiver?.let { if (it !== Thread.currentThread()) it.join(2_000) }
        cookies.wipe()
        config.wipe()
    }

    companion object {
        const val REKEY_AFTER_MESSAGES = 1L shl 60
        const val REKEY_AFTER_TIME = 120_000_000_000L
        const val REJECT_AFTER_TIME = 180_000_000_000L
        const val REKEY_ATTEMPT_TIME = 90_000_000_000L
        const val REKEY_TIMEOUT = 5_000_000_000L
        const val KEEPALIVE_TIMEOUT = 10_000_000_000L
        private const val TICK_MILLIS = 100
        private const val MAX_STAGED = 256
        private const val UDP_BUFFER = 4 * 1024 * 1024
        private const val MAX_DATAGRAM = 65_535
        private val EMPTY = ByteArray(0)
    }
}

/** The exception's simple class name, for logs that mustn't carry messages. */
internal fun Throwable.className(): String = this::class.simpleName ?: "Throwable"
