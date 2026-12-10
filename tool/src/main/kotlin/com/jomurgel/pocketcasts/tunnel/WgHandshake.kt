package com.jomurgel.pocketcasts.tunnel

/**
 * The initiator side of WireGuard's Noise_IKpsk2 handshake, written from the
 * WireGuard whitepaper (section 5.4). One instance is one attempt: [initiation]
 * builds message 1, [consumeResponse] checks message 2 and derives the
 * transport keys.
 */
internal class WgHandshake(
    private val staticPrivate: ByteArray,
    private val staticPublic: ByteArray,
    private val peerPublic: ByteArray,
    private val presharedKey: ByteArray?,
    val localIndex: Int,
    private val cookies: WgCookieState,
) {
    private var chainKey = INITIAL_CHAIN_KEY.copyOf()
    private var hash = WgCrypto.hash(INITIAL_HASH, peerPublic)
    private var ephemeralPrivate: ByteArray? = null

    /** Builds the 148-byte handshake initiation. */
    fun initiation(timestamp: ByteArray = tai64n()): ByteArray {
        val msg = ByteArray(INITIATION_SIZE)
        msg[0] = TYPE_INITIATION
        writeIntLe(msg, 4, localIndex)

        val ePriv = WgCrypto.generatePrivateKey()
        ephemeralPrivate = ePriv
        val ePub = WgCrypto.publicKey(ePriv)
        System.arraycopy(ePub, 0, msg, 8, 32)
        chainKey = mixKey(chainKey, ePub)
        hash = WgCrypto.hash(hash, ePub)

        var dh = WgCrypto.dh(ePriv, peerPublic)
        var (ck, key) = WgCrypto.kdf(chainKey, dh, 2)
        dh.fill(0)
        chainKey = ck
        val encryptedStatic = WgCrypto.aeadSeal(key, 0, staticPublic, hash)
        key.fill(0)
        System.arraycopy(encryptedStatic, 0, msg, 40, 48)
        hash = WgCrypto.hash(hash, encryptedStatic)

        dh = WgCrypto.dh(staticPrivate, peerPublic)
        val out = WgCrypto.kdf(chainKey, dh, 2)
        dh.fill(0)
        ck = out[0]
        key = out[1]
        chainKey = ck
        val encryptedTimestamp = WgCrypto.aeadSeal(key, 0, timestamp, hash)
        key.fill(0)
        System.arraycopy(encryptedTimestamp, 0, msg, 88, 28)
        hash = WgCrypto.hash(hash, encryptedTimestamp)

        cookies.stampMacs(msg)
        return msg
    }

    /**
     * Checks a handshake response addressed to [localIndex]. Returns the new
     * keypair, or throws [WgProtocolException] if it doesn't authenticate.
     */
    fun consumeResponse(msg: ByteArray, length: Int): WgKeypair {
        if (length != RESPONSE_SIZE || msg[0] != TYPE_RESPONSE) throw WgProtocolException("not a handshake response")
        if (readIntLe(msg, 8) != localIndex) throw WgProtocolException("response for another handshake")
        if (!cookies.checkMac1(msg, RESPONSE_SIZE)) throw WgProtocolException("bad mac1 on response")
        val ePriv = ephemeralPrivate ?: throw WgProtocolException("no initiation sent")
        val remoteIndex = readIntLe(msg, 4)
        val rPub = msg.copyOfRange(12, 44)

        // Work on copies: a response that fails to authenticate mustn't spoil
        // this attempt for the real one that may still arrive.
        var ck = mixKey(chainKey.copyOf(), rPub)
        var h = WgCrypto.hash(hash, rPub)
        var dh = WgCrypto.dh(ePriv, rPub)
        ck = mixKey(ck, dh)
        dh.fill(0)
        dh = WgCrypto.dh(staticPrivate, rPub)
        ck = mixKey(ck, dh)
        dh.fill(0)

        val psk = presharedKey ?: ByteArray(32)
        val out = WgCrypto.kdf(ck, psk, 3)
        if (presharedKey == null) psk.fill(0)
        ck = out[0]
        h = WgCrypto.hash(h, out[1])
        val key = out[2]
        val encryptedNothing = msg.copyOfRange(44, 60)
        try {
            WgCrypto.aeadOpen(key, 0, encryptedNothing, h)
        } finally {
            key.fill(0)
            out[1].fill(0)
        }

        val transport = WgCrypto.kdf(ck, ByteArray(0), 2)
        ck.fill(0)
        wipe()
        return WgKeypair(
            sendKey = transport[0],
            receiveKey = transport[1],
            localIndex = localIndex,
            remoteIndex = remoteIndex,
            createdAtNanos = System.nanoTime(),
        )
    }

    fun wipe() {
        ephemeralPrivate?.fill(0)
        ephemeralPrivate = null
        chainKey.fill(0)
        hash.fill(0)
    }

    private fun mixKey(chain: ByteArray, input: ByteArray): ByteArray {
        val next = WgCrypto.kdf(chain, input, 1)[0]
        chain.fill(0)
        return next
    }

    companion object {
        const val TYPE_INITIATION: Byte = 1
        const val TYPE_RESPONSE: Byte = 2
        const val TYPE_COOKIE: Byte = 3
        const val TYPE_DATA: Byte = 4
        const val INITIATION_SIZE = 148
        const val RESPONSE_SIZE = 92
        const val COOKIE_SIZE = 64

        private val CONSTRUCTION = "Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s".toByteArray(Charsets.US_ASCII)
        private val IDENTIFIER = "WireGuard v1 zx2c4 Jason@zx2c4.com".toByteArray(Charsets.US_ASCII)
        internal val LABEL_MAC1 = "mac1----".toByteArray(Charsets.US_ASCII)
        internal val LABEL_COOKIE = "cookie--".toByteArray(Charsets.US_ASCII)

        private val INITIAL_CHAIN_KEY: ByteArray = WgCrypto.hash(CONSTRUCTION)
        private val INITIAL_HASH: ByteArray = WgCrypto.hash(INITIAL_CHAIN_KEY, IDENTIFIER)

        /** TAI64N: big-endian seconds since 1970 plus 2^62, then big-endian nanoseconds. */
        fun tai64n(nowMillis: Long = System.currentTimeMillis()): ByteArray {
            val out = ByteArray(12)
            val seconds = (nowMillis / 1000) + (1L shl 62)
            writeIntBe(out, 0, (seconds ushr 32).toInt())
            writeIntBe(out, 4, seconds.toInt())
            writeIntBe(out, 8, ((nowMillis % 1000) * 1_000_000).toInt())
            return out
        }
    }
}

/**
 * mac1 and mac2 for messages we send, and the cookie a busy peer hands us
 * (whitepaper section 5.4.7). The cookie is good for two minutes.
 */
internal class WgCookieState(private val peerPublic: ByteArray) {
    private val mac1Key = WgCrypto.hash(WgHandshake.LABEL_MAC1, peerPublic)
    private val cookieKey = WgCrypto.hash(WgHandshake.LABEL_COOKIE, peerPublic)
    private var cookie: ByteArray? = null
    private var cookieAtNanos = 0L
    private var lastMac1: ByteArray? = null

    /** Our own mac1 key, for checking mac1 on what the peer sends us. */
    private var ourMac1Key: ByteArray? = null

    fun setOwnPublic(ownPublic: ByteArray) {
        ourMac1Key = WgCrypto.hash(WgHandshake.LABEL_MAC1, ownPublic)
    }

    @Synchronized
    fun stampMacs(msg: ByteArray) {
        val macOffset = msg.size - 32
        val mac1 = WgCrypto.mac(mac1Key, msg, macOffset)
        System.arraycopy(mac1, 0, msg, macOffset, 16)
        lastMac1 = mac1
        val current = cookie
        if (current != null && System.nanoTime() - cookieAtNanos < COOKIE_LIFETIME_NANOS) {
            val mac2 = WgCrypto.mac(current, msg, macOffset + 16)
            System.arraycopy(mac2, 0, msg, macOffset + 16, 16)
        } else {
            msg.fill(0, macOffset + 16, macOffset + 32)
        }
    }

    /** Checks mac1 on a message the peer sent us (it's keyed with our public key). */
    fun checkMac1(msg: ByteArray, length: Int): Boolean {
        val key = ourMac1Key ?: return false
        val macOffset = length - 32
        val expected = WgCrypto.mac(key, msg, macOffset)
        return constantTimeEquals(expected, msg, macOffset)
    }

    /** Takes a cookie reply. Returns false if it doesn't decrypt against our last mac1. */
    @Synchronized
    fun consumeCookieReply(msg: ByteArray, length: Int): Boolean {
        if (length != WgHandshake.COOKIE_SIZE) return false
        val aad = lastMac1 ?: return false
        val nonce = msg.copyOfRange(8, 32)
        val sealed = msg.copyOfRange(32, 64)
        return try {
            cookie?.fill(0)
            cookie = WgCrypto.xaead(false, cookieKey, nonce, sealed, aad)
            cookieAtNanos = System.nanoTime()
            true
        } catch (e: WgProtocolException) {
            false
        }
    }

    @Synchronized
    fun wipe() {
        cookie?.fill(0)
        cookie = null
        mac1Key.fill(0)
        cookieKey.fill(0)
    }

    private fun constantTimeEquals(expected: ByteArray, msg: ByteArray, off: Int): Boolean {
        var diff = 0
        for (i in expected.indices) diff = diff or (expected[i].toInt() xor msg[off + i].toInt())
        return diff == 0
    }

    companion object {
        const val COOKIE_LIFETIME_NANOS = 120_000_000_000L
    }
}

/** One set of transport keys. */
internal class WgKeypair(
    val sendKey: ByteArray,
    val receiveKey: ByteArray,
    val localIndex: Int,
    val remoteIndex: Int,
    val createdAtNanos: Long,
) {
    private val sendCounter = java.util.concurrent.atomic.AtomicLong(0)
    val replay = WgReplayWindow()

    /** Reused ciphers for each direction. Lock on the cipher while using it. */
    val sealer = WgPacketCipher(sendKey, encrypt = true)
    val opener = WgPacketCipher(receiveKey, encrypt = false)

    fun nextSendCounter(): Long = sendCounter.getAndIncrement()

    val sentCount: Long get() = sendCounter.get()

    fun ageNanos(now: Long = System.nanoTime()) = now - createdAtNanos

    fun wipe() {
        sendKey.fill(0)
        receiveKey.fill(0)
        synchronized(sealer) { sealer.wipe() }
        synchronized(opener) { opener.wipe() }
    }
}

/**
 * Sliding replay window over received counters (whitepaper section 5.4.6).
 * Accepts each counter at most once, and nothing more than [WINDOW] behind
 * the highest seen.
 */
internal class WgReplayWindow {
    private val bits = LongArray(WINDOW / 64)
    private var highest = -1L

    /** True if [counter] hasn't been seen and isn't too old; records it. */
    @Synchronized
    fun accept(counter: Long): Boolean {
        if (counter < 0 || counter >= REJECT_AFTER_MESSAGES) return false
        if (counter > highest) {
            val shift = counter - highest
            if (shift >= WINDOW) {
                bits.fill(0)
            } else {
                var c = highest + 1
                while (c < counter) {
                    clear(c)
                    c++
                }
            }
            highest = counter
            set(counter)
            return true
        }
        if (highest - counter >= WINDOW) return false
        if (isSet(counter)) return false
        set(counter)
        return true
    }

    private fun index(c: Long) = ((c % WINDOW).toInt())
    private fun set(c: Long) { val i = index(c); bits[i / 64] = bits[i / 64] or (1L shl (i % 64)) }
    private fun clear(c: Long) { val i = index(c); bits[i / 64] = bits[i / 64] and (1L shl (i % 64)).inv() }
    private fun isSet(c: Long): Boolean { val i = index(c); return bits[i / 64] and (1L shl (i % 64)) != 0L }

    companion object {
        const val WINDOW = 2048
        /** 2^64 - 2^13 - 1, which doesn't fit a signed Long; a Long counter never gets near it anyway. */
        const val REJECT_AFTER_MESSAGES = Long.MAX_VALUE - 8192
    }
}
