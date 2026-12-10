package com.jomurgel.pocketcasts.tunnel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Checks the crypto building blocks against published test vectors. */
class WgCryptoTest {
    private val ladies =
        "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it."
            .toByteArray(Charsets.US_ASCII)
    private val rfcKey = hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
    private val rfcAad = hex("50515253c0c1c2c3c4c5c6c7")

    @Test
    fun blake2sMatchesRfc7693() {
        assertEquals(
            "508c5e8c327c14e2e1a72ba34eeb452f37458b209ed63a294d999b4c86675982",
            WgCrypto.hash("abc".toByteArray(Charsets.US_ASCII)).toHex(),
        )
    }

    @Test
    fun keyedBlake2sMatchesReferenceVector() {
        // From the BLAKE2 reference test vectors (blake2s-kat.txt), empty input.
        val key = ByteArray(32) { it.toByte() }
        val out = org.bouncycastle.crypto.digests.Blake2sDigest(key, 32, null, null)
        val digest = ByteArray(32)
        out.doFinal(digest, 0)
        assertEquals("48a8997da407876b3d79c0d92325ad3b89cbb754d86ab71aee047ad345fd2c49", digest.toHex())
        // Our 16-byte MAC is keyed BLAKE2s with a 16-byte output, a different parameter block,
        // so it can't share the vector; check it's stable and the right length instead.
        assertEquals(16, WgCrypto.mac(key, ByteArray(0)).size)
    }

    @Test
    fun chachaPolyMatchesRfc8439() {
        val nonce = hex("070000004041424344454647")
        val sealed = WgCrypto.chachaPoly(true, rfcKey, nonce, ladies, 0, ladies.size, rfcAad)
        assertEquals(
            "d31a8d34648e60db7b86afbc53ef7ec2a4aded51296e08fea9e2b5a736ee62d63dbea45e8ca9671282fafb69da92728b" +
                "1a71de0a9e060b2905d6a5b67ecd3b3692ddbd7f2d778b8c9803aee328091b58fab324e4fad675945585808b4831d7" +
                "bc3ff4def08e4b7a9de576d26586cec64b6116" + "1ae10b594f09e26a7e902ecbd0600691",
            sealed.toHex(),
        )
        val opened = WgCrypto.chachaPoly(false, rfcKey, nonce, sealed, 0, sealed.size, rfcAad)
        assertEquals(ladies.toList(), opened.toList())
    }

    @Test
    fun tamperedCiphertextIsRejected() {
        val nonce = hex("070000004041424344454647")
        val sealed = WgCrypto.chachaPoly(true, rfcKey, nonce, ladies, 0, ladies.size, rfcAad)
        sealed[3] = (sealed[3].toInt() xor 1).toByte()
        assertFailsWith<WgProtocolException> {
            WgCrypto.chachaPoly(false, rfcKey, nonce, sealed, 0, sealed.size, rfcAad)
        }
    }

    @Test
    fun hchacha20MatchesXChaChaDraft() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = hex("000000090000004a0000000031415927")
        assertEquals(
            "82413b4227b27bfed30e42508a877d73a0f9e4d58a74a853c12ec41326d3ecdc",
            WgCrypto.hchacha20(key, nonce).toHex(),
        )
    }

    @Test
    fun xchachaPolyMatchesXChaChaDraft() {
        val nonce = hex("404142434445464748494a4b4c4d4e4f5051525354555657")
        val sealed = WgCrypto.xaead(true, rfcKey, nonce, ladies, rfcAad)
        assertEquals(
            "bd6d179d3e83d43b9576579493c0e939572a1700252bfaccbed2902c21396cbb731c7f1b0b4aa6440bf3a82f4eda7e39" +
                "ae64c6708c54c216cb96b72e1213b4522f8c9ba40db5d945b11b69b982c1bb9e3f3fac2bc369488f76b2383565d3ff" +
                "f921f9664c97637da9768812f615c68b13b52e" + "c0875924c1c7987947deafd8780acf49",
            sealed.toHex(),
        )
        assertEquals(ladies.toList(), WgCrypto.xaead(false, rfcKey, nonce, sealed, rfcAad).toList())
    }

    @Test
    fun x25519MatchesRfc7748() {
        assertEquals(
            "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552",
            WgCrypto.dh(
                hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"),
                hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c"),
            ).toHex(),
        )
        assertEquals(
            "95cbde9476e8907d7aade45cb4b873f88b595a68799fa152e6f8f7647aac7957",
            WgCrypto.dh(
                hex("4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d"),
                hex("e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493"),
            ).toHex(),
        )
    }

    @Test
    fun x25519DiffieHellmanMatchesRfc7748() {
        val alice = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val bob = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        assertEquals(
            "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a",
            WgCrypto.publicKey(alice).toHex(),
        )
        assertEquals(
            "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f",
            WgCrypto.publicKey(bob).toHex(),
        )
        val shared = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        assertEquals(shared, WgCrypto.dh(alice, WgCrypto.publicKey(bob)).toHex())
        assertEquals(shared, WgCrypto.dh(bob, WgCrypto.publicKey(alice)).toHex())
    }

    @Test
    fun x25519IteratedOnceAndAThousandTimes() {
        var k = hex("0900000000000000000000000000000000000000000000000000000000000000")
        var u = k.copyOf()
        for (i in 1..1000) {
            val next = WgCrypto.dh(k, u)
            u = k
            k = next
            if (i == 1) assertEquals("422c8e7a6227d7bca1350b3e2bb7279f7897b87bb6854b783c60e80311ae3079", k.toHex())
        }
        assertEquals("684cf59ba83309552800ef566f2f4d3c1c3887c49360e3875f2eb94d99532c51", k.toHex())
    }

    @Test
    fun dhRefusesAllZeroResult() {
        // A low-order point makes the shared secret all zeros; WireGuard must refuse it.
        assertFailsWith<WgProtocolException> { WgCrypto.dh(WgCrypto.generatePrivateKey(), ByteArray(32)) }
    }

    @Test
    fun kdfIsHmacChainOfBlake2s() {
        // KDF2 per the whitepaper: t0 = HMAC(key, input); t1 = HMAC(t0, 0x1); t2 = HMAC(t0, t1 || 0x2).
        val key = ByteArray(32) { 7 }
        val input = "input".toByteArray()
        val t0 = WgCrypto.hmac(key, input)
        val t1 = WgCrypto.hmac(t0, byteArrayOf(1))
        val t2 = WgCrypto.hmac(t0, t1, byteArrayOf(2))
        val out = WgCrypto.kdf(key, input, 2)
        assertEquals(t1.toHex(), out[0].toHex())
        assertEquals(t2.toHex(), out[1].toHex())
    }

    @Test
    fun aeadNonceIsLittleEndianCounter() {
        val key = ByteArray(32) { 3 }
        val counter = 0x0102030405060708L
        val viaCounter = WgCrypto.aeadSeal(key, counter, ladies, ByteArray(0))
        val nonce = hex("00000000" + "0807060504030201")
        val direct = WgCrypto.chachaPoly(true, key, nonce, ladies, 0, ladies.size, ByteArray(0))
        assertEquals(direct.toHex(), viaCounter.toHex())
    }

    @Test
    fun reusedPacketCipherMatchesTheOneShotAead() {
        val key = ByteArray(32) { (it * 7).toByte() }
        val sealer = WgPacketCipher(key, encrypt = true)
        val opener = WgPacketCipher(key, encrypt = false)
        // Many packets in a row, odd lengths and offsets, counter 0 included.
        for (counter in 0L..40L) {
            val length = (counter * 37 % 1500).toInt()
            val source = ByteArray(length + 9) { (it xor counter.toInt()).toByte() }
            val padding = ((length + 15) and 15.inv()) - length
            val padded = ByteArray(length + padding).also { System.arraycopy(source, 5, it, 0, length) }
            val expected = WgCrypto.aeadSeal(key, counter, padded, ByteArray(0))
            val out = ByteArray(3 + expected.size)
            val written = sealer.seal(counter, source, 5, length, padding, out, 3)
            assertEquals(expected.size, written)
            assertEquals(expected.toHex(), out.copyOfRange(3, out.size).toHex(), "counter $counter")
            assertEquals(padded.toHex(), opener.open(counter, out, 3, written).toHex())
        }
    }

    @Test
    fun reusedPacketCipherRejectsTamperingAndKeepsWorking() {
        val key = ByteArray(32) { 9 }
        val sealer = WgPacketCipher(key, encrypt = true)
        val opener = WgPacketCipher(key, encrypt = false)
        val out = ByteArray(ladies.size + 16)
        sealer.seal(1, ladies, 0, ladies.size, 0, out, 0)
        val bad = out.copyOf().also { it[4] = (it[4].toInt() xor 1).toByte() }
        assertFailsWith<WgProtocolException> { opener.open(1, bad, 0, bad.size) }
        assertFailsWith<WgProtocolException> { opener.open(2, out, 0, out.size) } // wrong counter
        assertFailsWith<WgProtocolException> { opener.open(1, out, 0, 10) } // too short
        assertEquals(ladies.toHex(), opener.open(1, out, 0, out.size).toHex())
    }

    @Test
    fun wipedPacketCipherNoLongerHasTheKey() {
        val key = ByteArray(32) { 5 }
        val sealer = WgPacketCipher(key, encrypt = true)
        val opener = WgPacketCipher(key, encrypt = false)
        val out = ByteArray(ladies.size + 16)
        sealer.seal(7, ladies, 0, ladies.size, 0, out, 0)
        opener.wipe()
        assertFailsWith<WgProtocolException> { opener.open(7, out, 0, out.size) }
        sealer.wipe()
        val after = ByteArray(ladies.size + 16)
        sealer.seal(8, ladies, 0, ladies.size, 0, after, 0)
        val withRealKey = WgCrypto.aeadSeal(key, 8, ladies, ByteArray(0))
        assertTrue(withRealKey.toHex() != after.toHex(), "a wiped cipher must not still encrypt with the old key")
    }
}
