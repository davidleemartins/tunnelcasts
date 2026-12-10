package com.jomurgel.pocketcasts.tunnel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WgHandshakeTest {
    private val ourPrivate = WgCrypto.generatePrivateKey()
    private val ourPublic = WgCrypto.publicKey(ourPrivate)

    private fun initiator(responder: TestResponder, psk: ByteArray? = responder.presharedKey): WgHandshake {
        val cookies = WgCookieState(responder.staticPublic).also { it.setOwnPublic(ourPublic) }
        return WgHandshake(ourPrivate, ourPublic, responder.staticPublic, psk, 0x1234, cookies)
    }

    @Test
    fun handshakeAgreesOnTransportKeys() {
        val responder = TestResponder()
        val hs = initiator(responder)
        val init = hs.initiation()
        assertEquals(148, init.size)
        val (resp, rSend, rRecv) = responder.respond(init)
        assertEquals(ourPublic.toList(), responder.initiatorPublic!!.toList())
        val kp = hs.consumeResponse(resp, resp.size)
        assertEquals(rRecv.toList(), kp.sendKey.toList())
        assertEquals(rSend.toList(), kp.receiveKey.toList())
        assertEquals(responder.localIndex, kp.remoteIndex)
    }

    @Test
    fun handshakeWithPresharedKey() {
        val psk = WgCrypto.randomBytes(32)
        val responder = TestResponder(presharedKey = psk)
        val hs = initiator(responder)
        val (resp, rSend, _) = responder.respond(hs.initiation())
        assertEquals(rSend.toList(), hs.consumeResponse(resp, resp.size).receiveKey.toList())
    }

    @Test
    fun wrongPresharedKeyFails() {
        val responder = TestResponder(presharedKey = WgCrypto.randomBytes(32))
        val hs = initiator(responder, psk = WgCrypto.randomBytes(32))
        val (resp, _, _) = responder.respond(hs.initiation())
        assertFailsWith<WgProtocolException> { hs.consumeResponse(resp, resp.size) }
    }

    @Test
    fun forgedResponseDoesNotSpoilTheRealOne() {
        val responder = TestResponder()
        val hs = initiator(responder)
        val (resp, rSend, _) = responder.respond(hs.initiation())
        val forged = resp.copyOf()
        forged[50] = (forged[50].toInt() xor 0x55).toByte()
        // Fix up mac1 so the forgery gets as far as the AEAD check.
        val mac1Key = WgCrypto.hash("mac1----".toByteArray(), ourPublic)
        System.arraycopy(WgCrypto.mac(mac1Key, forged, 60), 0, forged, 60, 16)
        assertFailsWith<WgProtocolException> { hs.consumeResponse(forged, forged.size) }
        assertEquals(rSend.toList(), hs.consumeResponse(resp, resp.size).receiveKey.toList())
    }

    @Test
    fun responseWithBadMac1IsRejected() {
        val responder = TestResponder()
        val hs = initiator(responder)
        val (resp, _, _) = responder.respond(hs.initiation())
        resp[70] = (resp[70].toInt() xor 1).toByte()
        assertFailsWith<WgProtocolException> { hs.consumeResponse(resp, resp.size) }
    }

    @Test
    fun timestampIsTai64nAndIncreases() {
        val a = WgHandshake.tai64n(1_700_000_000_123)
        val b = WgHandshake.tai64n(1_700_000_001_000)
        assertEquals(0x40, a[0].toInt() and 0xff)
        assertTrue(a.toHex() < b.toHex())
        val responder = TestResponder()
        responder.respond(initiator(responder).initiation(a))
        assertEquals(a.toHex(), responder.lastTimestamp!!.toHex())
    }

    @Test
    fun cookieReplySetsMac2() {
        val responder = TestResponder()
        val cookies = WgCookieState(responder.staticPublic).also { it.setOwnPublic(ourPublic) }
        val first = WgHandshake(ourPrivate, ourPublic, responder.staticPublic, null, 1, cookies).initiation()
        assertTrue(first.copyOfRange(132, 148).all { it.toInt() == 0 }, "no cookie yet, so mac2 is zero")
        val (reply, cookie) = responder.cookieReply(first)
        assertTrue(cookies.consumeCookieReply(reply, reply.size))
        val second = WgHandshake(ourPrivate, ourPublic, responder.staticPublic, null, 2, cookies).initiation()
        responder.respond(second, cookie) // checks mac2
        assertFalse(second.copyOfRange(132, 148).all { it.toInt() == 0 })
    }

    @Test
    fun tamperedCookieReplyIsIgnored() {
        val responder = TestResponder()
        val cookies = WgCookieState(responder.staticPublic).also { it.setOwnPublic(ourPublic) }
        val first = WgHandshake(ourPrivate, ourPublic, responder.staticPublic, null, 1, cookies).initiation()
        val (reply, _) = responder.cookieReply(first)
        reply[40] = (reply[40].toInt() xor 1).toByte()
        assertFalse(cookies.consumeCookieReply(reply, reply.size))
    }

    @Test
    fun replayWindow() {
        val w = WgReplayWindow()
        assertTrue(w.accept(0))
        assertFalse(w.accept(0))
        assertTrue(w.accept(5))
        assertTrue(w.accept(3))
        assertFalse(w.accept(3))
        assertTrue(w.accept(3000))
        assertFalse(w.accept(5), "too far behind")
        assertTrue(w.accept(3000 - 2047))
        assertFalse(w.accept(3000 - 2048))
        assertTrue(w.accept(10_000))
        assertTrue(w.accept(9_999))
        assertFalse(w.accept(-1))
    }

    @Test
    fun replayWindowSlidesWithoutForgettingRecentCounters() {
        val w = WgReplayWindow()
        for (c in 0L until 5000L step 2) assertTrue(w.accept(c))
        for (c in 4000L until 5000L step 2) assertFalse(w.accept(c), "replayed $c")
        for (c in 4001L until 5000L step 2) assertTrue(w.accept(c), "fresh $c")
    }
}
