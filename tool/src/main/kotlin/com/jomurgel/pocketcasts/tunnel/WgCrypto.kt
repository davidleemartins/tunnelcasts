package com.jomurgel.pocketcasts.tunnel

import java.security.SecureRandom
import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.digests.Blake2sDigest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.rfc7748.X25519

/**
 * The primitives WireGuard is built from, as the whitepaper names them:
 * DH (X25519), AEAD (ChaCha20-Poly1305), XAEAD (XChaCha20-Poly1305), HASH
 * (BLAKE2s-256), MAC (keyed BLAKE2s-128), HMAC (HMAC-BLAKE2s) and HKDF.
 * Everything comes from Bouncy Castle's lightweight API except HChaCha20,
 * which Bouncy Castle doesn't expose and which is a few lines of ChaCha.
 */
internal object WgCrypto {
    const val KEY_LEN = 32
    const val HASH_LEN = 32
    const val TAG_LEN = 16

    private val random = SecureRandom()

    fun hash(vararg parts: ByteArray): ByteArray {
        val digest = Blake2sDigest(256)
        for (part in parts) digest.update(part, 0, part.size)
        return ByteArray(HASH_LEN).also { digest.doFinal(it, 0) }
    }

    /** Keyed BLAKE2s with a 16-byte output, used for mac1 and mac2. */
    fun mac(key: ByteArray, data: ByteArray, length: Int = data.size): ByteArray {
        val digest = Blake2sDigest(key, 16, null, null)
        digest.update(data, 0, length)
        return ByteArray(16).also { digest.doFinal(it, 0) }
    }

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = HMac(Blake2sDigest(256))
        mac.init(KeyParameter(key))
        for (part in parts) mac.update(part, 0, part.size)
        return ByteArray(HASH_LEN).also { mac.doFinal(it, 0) }
    }

    /** HKDF as WireGuard uses it, returning [count] 32-byte outputs (1 to 3). */
    fun kdf(key: ByteArray, input: ByteArray, count: Int): Array<ByteArray> {
        require(count in 1..3)
        val prk = hmac(key, input)
        val out = ArrayList<ByteArray>(count)
        var previous = ByteArray(0)
        for (i in 1..count) {
            previous = hmac(prk, previous, byteArrayOf(i.toByte()))
            out.add(previous)
        }
        prk.fill(0)
        return out.toTypedArray()
    }

    fun generatePrivateKey(): ByteArray =
        ByteArray(KEY_LEN).also { X25519.generatePrivateKey(random, it) }

    fun publicKey(privateKey: ByteArray): ByteArray =
        ByteArray(KEY_LEN).also { X25519.generatePublicKey(privateKey, 0, it, 0) }

    /** X25519. Throws if the result is all zeros (a low-order public key). */
    fun dh(privateKey: ByteArray, publicKey: ByteArray): ByteArray {
        val out = ByteArray(KEY_LEN)
        if (!X25519.calculateAgreement(privateKey, 0, publicKey, 0, out, 0)) {
            throw WgProtocolException("key agreement produced zero")
        }
        return out
    }

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

    fun randomInt(): Int = random.nextInt()

    /** ChaCha20-Poly1305 with WireGuard's nonce: 32 zero bits then a 64-bit little-endian counter. */
    fun aeadSeal(key: ByteArray, counter: Long, plaintext: ByteArray, aad: ByteArray): ByteArray =
        chachaPoly(true, key, counterNonce(counter), plaintext, 0, plaintext.size, aad)

    fun aeadOpen(key: ByteArray, counter: Long, ciphertext: ByteArray, aad: ByteArray): ByteArray =
        aeadOpen(key, counter, ciphertext, 0, ciphertext.size, aad)

    fun aeadOpen(
        key: ByteArray,
        counter: Long,
        ciphertext: ByteArray,
        offset: Int,
        length: Int,
        aad: ByteArray,
    ): ByteArray = chachaPoly(false, key, counterNonce(counter), ciphertext, offset, length, aad)

    /** Plain ChaCha20-Poly1305 with a caller-supplied 12-byte nonce. */
    fun chachaPoly(
        encrypt: Boolean,
        key: ByteArray,
        nonce: ByteArray,
        input: ByteArray,
        offset: Int,
        length: Int,
        aad: ByteArray,
    ): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(encrypt, AEADParameters(KeyParameter(key), TAG_LEN * 8, nonce, aad))
        val out = ByteArray(cipher.getOutputSize(length))
        try {
            var written = cipher.processBytes(input, offset, length, out, 0)
            written += cipher.doFinal(out, written)
            return if (written == out.size) out else out.copyOf(written)
        } catch (e: InvalidCipherTextException) {
            throw WgProtocolException("authentication failed")
        }
    }

    /** XChaCha20-Poly1305: HChaCha20 derives a subkey from the first 16 nonce bytes. */
    fun xaead(encrypt: Boolean, key: ByteArray, nonce24: ByteArray, input: ByteArray, aad: ByteArray): ByteArray {
        require(nonce24.size == 24)
        val subkey = hchacha20(key, nonce24.copyOfRange(0, 16))
        val nonce = ByteArray(12)
        System.arraycopy(nonce24, 16, nonce, 4, 8)
        try {
            return chachaPoly(encrypt, subkey, nonce, input, 0, input.size, aad)
        } finally {
            subkey.fill(0)
        }
    }

    /** HChaCha20 (draft-irtf-cfrg-xchacha section 2.2). */
    fun hchacha20(key: ByteArray, nonce16: ByteArray): ByteArray {
        require(key.size == 32 && nonce16.size == 16)
        val s = IntArray(16)
        s[0] = 0x61707865
        s[1] = 0x3320646e
        s[2] = 0x79622d32
        s[3] = 0x6b206574
        for (i in 0 until 8) s[4 + i] = readIntLe(key, i * 4)
        for (i in 0 until 4) s[12 + i] = readIntLe(nonce16, i * 4)
        repeat(10) {
            quarterRound(s, 0, 4, 8, 12)
            quarterRound(s, 1, 5, 9, 13)
            quarterRound(s, 2, 6, 10, 14)
            quarterRound(s, 3, 7, 11, 15)
            quarterRound(s, 0, 5, 10, 15)
            quarterRound(s, 1, 6, 11, 12)
            quarterRound(s, 2, 7, 8, 13)
            quarterRound(s, 3, 4, 9, 14)
        }
        val out = ByteArray(32)
        for (i in 0 until 4) writeIntLe(out, i * 4, s[i])
        for (i in 0 until 4) writeIntLe(out, 16 + i * 4, s[12 + i])
        s.fill(0)
        return out
    }

    private fun quarterRound(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]; s[d] = Integer.rotateLeft(s[d] xor s[a], 16)
        s[c] += s[d]; s[b] = Integer.rotateLeft(s[b] xor s[c], 12)
        s[a] += s[b]; s[d] = Integer.rotateLeft(s[d] xor s[a], 8)
        s[c] += s[d]; s[b] = Integer.rotateLeft(s[b] xor s[c], 7)
    }

    private fun counterNonce(counter: Long): ByteArray {
        val nonce = ByteArray(12)
        writeLongLe(nonce, 4, counter)
        return nonce
    }
}

internal class WgProtocolException(message: String) : java.io.IOException(message)

internal fun readIntLe(b: ByteArray, off: Int): Int =
    (b[off].toInt() and 0xff) or
        ((b[off + 1].toInt() and 0xff) shl 8) or
        ((b[off + 2].toInt() and 0xff) shl 16) or
        ((b[off + 3].toInt() and 0xff) shl 24)

internal fun writeIntLe(b: ByteArray, off: Int, v: Int) {
    b[off] = v.toByte()
    b[off + 1] = (v ushr 8).toByte()
    b[off + 2] = (v ushr 16).toByte()
    b[off + 3] = (v ushr 24).toByte()
}

internal fun readLongLe(b: ByteArray, off: Int): Long =
    (readIntLe(b, off).toLong() and 0xffffffffL) or (readIntLe(b, off + 4).toLong() shl 32)

internal fun writeLongLe(b: ByteArray, off: Int, v: Long) {
    writeIntLe(b, off, v.toInt())
    writeIntLe(b, off + 4, (v ushr 32).toInt())
}

internal fun readShortBe(b: ByteArray, off: Int): Int =
    ((b[off].toInt() and 0xff) shl 8) or (b[off + 1].toInt() and 0xff)

internal fun writeShortBe(b: ByteArray, off: Int, v: Int) {
    b[off] = (v ushr 8).toByte()
    b[off + 1] = v.toByte()
}

internal fun readIntBe(b: ByteArray, off: Int): Int =
    ((b[off].toInt() and 0xff) shl 24) or
        ((b[off + 1].toInt() and 0xff) shl 16) or
        ((b[off + 2].toInt() and 0xff) shl 8) or
        (b[off + 3].toInt() and 0xff)

internal fun writeIntBe(b: ByteArray, off: Int, v: Int) {
    b[off] = (v ushr 24).toByte()
    b[off + 1] = (v ushr 16).toByte()
    b[off + 2] = (v ushr 8).toByte()
    b[off + 3] = v.toByte()
}

/**
 * One direction of a session's transport encryption, set up once and reused
 * for every packet so the hot path doesn't build a new cipher and copy the
 * key each time. Callers lock around [seal] and [open]; one instance isn't
 * safe for two threads at once. [wipe] overwrites the key inside it.
 */
internal class WgPacketCipher(key: ByteArray, private val encrypt: Boolean) {
    private val cipher = ChaCha20Poly1305()
    private val nonce = ByteArray(12)

    init {
        // WireGuard nonces always start with four zero bytes, so this one is
        // never used for a packet and can't trip Bouncy Castle's nonce-reuse check.
        nonce.fill(0xff.toByte(), 0, 4)
        cipher.init(encrypt, AEADParameters(KeyParameter(key), WgCrypto.TAG_LEN * 8, nonce))
        nonce.fill(0, 0, 4)
    }

    /**
     * Encrypts [length] bytes of [input] followed by [padding] zero bytes into
     * [out] at [outOffset], tag included. Returns the bytes written.
     */
    fun seal(counter: Long, input: ByteArray, offset: Int, length: Int, padding: Int, out: ByteArray, outOffset: Int): Int {
        check(encrypt)
        start(counter)
        var written = cipher.processBytes(input, offset, length, out, outOffset)
        if (padding > 0) written += cipher.processBytes(ZEROS, 0, padding, out, outOffset + written)
        written += cipher.doFinal(out, outOffset + written)
        return written
    }

    /** Decrypts and checks a packet; the plaintext comes back in a new array. */
    fun open(counter: Long, input: ByteArray, offset: Int, length: Int): ByteArray {
        check(!encrypt)
        if (length < WgCrypto.TAG_LEN) throw WgProtocolException("authentication failed")
        start(counter)
        val out = ByteArray(length - WgCrypto.TAG_LEN)
        try {
            var written = cipher.processBytes(input, offset, length, out, 0)
            written += cipher.doFinal(out, written)
            return if (written == out.size) out else out.copyOf(written)
        } catch (e: InvalidCipherTextException) {
            out.fill(0)
            throw WgProtocolException("authentication failed")
        }
    }

    fun wipe() {
        // Re-keying with zeros overwrites the key Bouncy Castle keeps inside.
        nonce.fill(0x55.toByte())
        cipher.init(encrypt, AEADParameters(KeyParameter(ByteArray(WgCrypto.KEY_LEN)), WgCrypto.TAG_LEN * 8, nonce))
    }

    private fun start(counter: Long) {
        writeLongLe(nonce, 4, counter)
        // A null key keeps the one set up in init; only the nonce changes.
        cipher.init(encrypt, AEADParameters(null, WgCrypto.TAG_LEN * 8, nonce))
    }

    companion object {
        private val ZEROS = ByteArray(16)
    }
}
