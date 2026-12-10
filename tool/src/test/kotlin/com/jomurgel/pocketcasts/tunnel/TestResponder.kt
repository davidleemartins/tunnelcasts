package com.jomurgel.pocketcasts.tunnel

/**
 * The responder half of the handshake, for tests only. Written separately
 * from WgHandshake from the same whitepaper section, so a mistake in one
 * shows up as a mismatch with the other. The CI job against a real WireGuard
 * peer is the check that both agree with the real thing.
 */
internal class TestResponder(
    val staticPrivate: ByteArray = WgCrypto.generatePrivateKey(),
    val presharedKey: ByteArray? = null,
) {
    val staticPublic: ByteArray = WgCrypto.publicKey(staticPrivate)
    var initiatorPublic: ByteArray? = null
        private set
    var lastTimestamp: ByteArray? = null
        private set
    val localIndex = WgCrypto.randomInt()

    private val construction = "Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s".toByteArray()
    private val identifier = "WireGuard v1 zx2c4 Jason@zx2c4.com".toByteArray()

    /** Returns the response and our (send, receive) transport keys. */
    fun respond(init: ByteArray, cookie: ByteArray? = null): Triple<ByteArray, ByteArray, ByteArray> {
        require(init.size == 148 && init[0].toInt() == 1)
        val mac1Key = WgCrypto.hash("mac1----".toByteArray(), staticPublic)
        check(WgCrypto.mac(mac1Key, init, 116).contentEquals(init.copyOfRange(116, 132))) { "bad mac1" }
        if (cookie != null) {
            check(WgCrypto.mac(cookie, init, 132).contentEquals(init.copyOfRange(132, 148))) { "bad mac2" }
        }
        val senderIndex = readIntLe(init, 4)

        var c = WgCrypto.hash(construction)
        var h = WgCrypto.hash(WgCrypto.hash(c, identifier), staticPublic)
        val ePubI = init.copyOfRange(8, 40)
        c = WgCrypto.kdf(c, ePubI, 1)[0]
        h = WgCrypto.hash(h, ePubI)
        var out = WgCrypto.kdf(c, WgCrypto.dh(staticPrivate, ePubI), 2)
        c = out[0]
        val encStatic = init.copyOfRange(40, 88)
        val sPubI = WgCrypto.aeadOpen(out[1], 0, encStatic, h)
        h = WgCrypto.hash(h, encStatic)
        out = WgCrypto.kdf(c, WgCrypto.dh(staticPrivate, sPubI), 2)
        c = out[0]
        val encTime = init.copyOfRange(88, 116)
        lastTimestamp = WgCrypto.aeadOpen(out[1], 0, encTime, h)
        h = WgCrypto.hash(h, encTime)
        initiatorPublic = sPubI

        val ePrivR = WgCrypto.generatePrivateKey()
        val ePubR = WgCrypto.publicKey(ePrivR)
        val resp = ByteArray(92)
        resp[0] = 2
        writeIntLe(resp, 4, localIndex)
        writeIntLe(resp, 8, senderIndex)
        System.arraycopy(ePubR, 0, resp, 12, 32)
        c = WgCrypto.kdf(c, ePubR, 1)[0]
        h = WgCrypto.hash(h, ePubR)
        c = WgCrypto.kdf(c, WgCrypto.dh(ePrivR, ePubI), 1)[0]
        c = WgCrypto.kdf(c, WgCrypto.dh(ePrivR, sPubI), 1)[0]
        out = WgCrypto.kdf(c, presharedKey ?: ByteArray(32), 3)
        c = out[0]
        h = WgCrypto.hash(h, out[1])
        val empty = WgCrypto.aeadSeal(out[2], 0, ByteArray(0), h)
        System.arraycopy(empty, 0, resp, 44, 16)
        val theirMac1Key = WgCrypto.hash("mac1----".toByteArray(), sPubI)
        System.arraycopy(WgCrypto.mac(theirMac1Key, resp, 60), 0, resp, 60, 16)
        val t = WgCrypto.kdf(c, ByteArray(0), 2)
        // Responder sends with the second key and receives with the first.
        return Triple(resp, t[1], t[0])
    }

    /** A cookie reply to [init], as a peer under load would send. Returns (message, cookie). */
    fun cookieReply(init: ByteArray): Pair<ByteArray, ByteArray> {
        val cookie = WgCrypto.randomBytes(16)
        val msg = ByteArray(64)
        msg[0] = 3
        writeIntLe(msg, 4, readIntLe(init, 4))
        val nonce = WgCrypto.randomBytes(24)
        System.arraycopy(nonce, 0, msg, 8, 24)
        val key = WgCrypto.hash("cookie--".toByteArray(), staticPublic)
        val sealed = WgCrypto.xaead(true, key, nonce, cookie, init.copyOfRange(116, 132))
        System.arraycopy(sealed, 0, msg, 32, 32)
        return msg to cookie
    }
}
